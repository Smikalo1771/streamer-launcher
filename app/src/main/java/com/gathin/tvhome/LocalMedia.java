package com.gathin.tvhome;

import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * "Môj disk" (2026-12-05): the films and episodes on the USB disks plugged into the Streamer, for Nuvio, served by
 * {@link TvReleasesAddon} on the same port.
 *
 * <ul>
 *   <li>Catalogs movie/local and series/local list what is on the disks, newest file first. Each file is matched to
 *   a title by its name (or its folder's, "Furiosa A Mad Max Saga (2024)/…"), through TMDB when a key is set (finds
 *   Czech titles too) and Cinemeta otherwise, so a pick opens the normal Nuvio page with poster and details.</li>
 *   <li>Streams: on any film or episode page, a file on the disk shows up as the source "💾 Môj disk", with the .srt
 *   subtitles lying next to it.</li>
 *   <li>/file/&lt;key&gt;/&lt;name&gt; plays the file itself over HTTP with byte ranges (seeking).</li>
 * </ul>
 * Files with no match keep their file name and get a "localfile:" id, answered by this add-on's meta and stream.
 * Needs All files access for the launcher (appops MANAGE_EXTERNAL_STORAGE allow, set by install.sh).
 */
final class LocalMedia {

    private static final String TAG = "LocalMedia";
    private static final long RESCAN_MS = 10 * 60_000L;
    private static final long MIN_VIDEO = 30L * 1024 * 1024;
    private static final String CINEMETA = "https://v3-cinemeta.strem.io";
    private static final Pattern VIDEO = Pattern.compile("(?i).*\\.(mkv|mp4|m4v|avi|ts|m2ts|mov|webm|wmv|mpg|mpeg)$");
    private static final Pattern EP = Pattern.compile("(?i)\\bS(\\d{1,2})[ ._-]*E(\\d{1,3})\\b|\\b(\\d{1,2})x(\\d{2})\\b");
    private static final Pattern YEAR = Pattern.compile("(?<!\\d)(19[3-9]\\d|20[0-4]\\d)(?!\\d)");
    private static final Pattern JUNK = Pattern.compile("(?i)(?<![a-z])(2160p|1080p|720p|576p|480p|4k|uhd|web[ -]?dl|webrip|"
            + "bluray|blu ray|brrip|bdrip|hdrip|dvdrip|hdtv|x26[45]|h ?26[45]|hevc|hdr10?\\+?|dv|ddp?5? ?1?|atmos|remux|"
            + "hybrid|cz|sk|cze|dabing|titulky|ceske|multi|proper|repack|extended|unrated|imax)(?![a-z])");
    private static final String[] SKIP_DIRS = {"android", "$recycle.bin", "system volume information", "lost.dir",
            "dcim", "pictures", "music", "podcasts", "ringtones", "alarms", "notifications", "audiobooks", ".thumbnails"};

    static final class Item {
        File file;
        String key, type, title, id, name, poster, background, description;
        int year, season, episode;
        long size, modified;
        final List<File> subs = new ArrayList<>();
    }

    private final TvReleasesAddon addon;
    private final File matchFile;
    private final int port;
    private JSONObject matches;                       // type|title|year -> {id, name, poster, ...} or {miss: time}
    private volatile List<Item> items = Collections.emptyList();
    private final Map<String, File> files = new ConcurrentHashMap<>();
    private volatile long scannedAt;
    private volatile boolean scanning, again;

    LocalMedia(TvReleasesAddon addon, File dir, int port) {
        this.addon = addon;
        this.port = port;
        matchFile = new File(dir, "localmedia_ids.json");
        try {
            matches = matchFile.isFile() ? new JSONObject(TvReleasesAddon.read(matchFile)) : new JSONObject();
        } catch (Exception e) {
            matches = new JSONObject();
        }
        rescanLater();
        watchDisks();
    }

    /** A disk plugged in (or pulled out): scan again a few seconds later, once it is mounted. */
    private void watchDisks() {
        android.content.IntentFilter f = new android.content.IntentFilter();
        f.addAction(android.content.Intent.ACTION_MEDIA_MOUNTED);
        f.addAction(android.content.Intent.ACTION_MEDIA_UNMOUNTED);
        f.addAction(android.content.Intent.ACTION_MEDIA_EJECT);
        f.addAction(android.content.Intent.ACTION_MEDIA_REMOVED);
        f.addDataScheme("file");
        android.content.BroadcastReceiver r = new android.content.BroadcastReceiver() {
            @Override
            public void onReceive(android.content.Context c, android.content.Intent i) {
                Log.i(TAG, "disk change: " + i.getAction() + " " + i.getData());
                new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(() -> {
                    if (scanning) again = true; else rescanLater();
                }, 5_000);
            }
        };
        try {
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                addon.context().registerReceiver(r, f, android.content.Context.RECEIVER_EXPORTED);
            } else {
                addon.context().registerReceiver(r, f);
            }
        } catch (Exception e) {
            Log.w(TAG, "disk watch: " + e);
        }
    }

    // ---------------------------------------------------------------- scan

    private void rescanLater() {
        if (scanning) return;
        scanning = true;
        Thread t = new Thread(() -> {
            try {
                scan();
            } catch (Throwable e) {
                Log.w(TAG, "scan: " + e);
            } finally {
                // Nothing found (no access yet, a disk still mounting): look again in a minute, not in ten.
                scannedAt = System.currentTimeMillis() - (items.isEmpty() ? RESCAN_MS - 60_000L : 0);
                scanning = false;
                if (again) {
                    again = false;
                    rescanLater();
                }
            }
        }, "local-scan");
        t.setDaemon(true);
        t.start();
    }

    private void fresh() {
        if (System.currentTimeMillis() - scannedAt > RESCAN_MS) rescanLater();
    }

    private void scan() throws Exception {
        List<Item> found = new ArrayList<>();
        // /storage itself can't be listed by apps; the disks' mount points come from /proc/mounts (/storage/54C8-B81A).
        java.util.Set<String> vols = new java.util.LinkedHashSet<>();
        for (String line : TvReleasesAddon.read(new File("/proc/mounts")).split("\n")) {
            String[] f = line.split(" ");
            if (f.length > 1 && f[1].matches("/storage/[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}")) vols.add(f[1]);
        }
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            android.os.storage.StorageManager sm = addon.context().getSystemService(android.os.storage.StorageManager.class);
            for (android.os.storage.StorageVolume sv : sm.getStorageVolumes()) {
                if (sv.isPrimary() || sv.getDirectory() == null) continue;
                vols.add(sv.getDirectory().getAbsolutePath());
            }
        }
        Log.i(TAG, "disks: " + vols);
        for (String v : vols) {
            File root = new File(v);
            if (root.isDirectory()) walk(root, root, 0, found);
        }
        Log.i(TAG, "found " + found.size() + " videos on the disks");
        for (Item it : found) {
            files.put(it.key, it.file);
            for (File s : it.subs) files.put(key(s), s);
            try {
                match(it);
            } catch (Exception e) {
                Log.w(TAG, "match " + it.file.getName() + ": " + e);
            }
        }
        found.sort((a, b) -> Long.compare(b.modified, a.modified));
        items = found;
        TvReleasesAddon.write(matchFile, matches.toString());
    }

    private void walk(File root, File dir, int depth, List<Item> out) {
        File[] list = dir.listFiles();
        if (list == null) {
            if (depth == 0) Log.w(TAG, "cannot read " + dir + " (All files access missing?)");
            return;
        }
        for (File f : list) {
            String lower = f.getName().toLowerCase(Locale.ROOT);
            if (f.isDirectory()) {
                if (depth < 5 && !lower.startsWith(".") && !(depth == 0 && isSkipped(lower))) walk(root, f, depth + 1, out);
            } else if (VIDEO.matcher(lower).matches() && f.length() >= MIN_VIDEO && !lower.contains("sample")) {
                out.add(parse(root, f, list));
            }
        }
    }

    private static boolean isSkipped(String name) {
        for (String s : SKIP_DIRS) if (s.equals(name)) return true;
        return false;
    }

    private static Item parse(File root, File f, File[] siblings) {
        Item it = new Item();
        it.file = f;
        it.key = key(f);
        it.size = f.length();
        it.modified = f.lastModified();
        String base = f.getName().replaceFirst("\\.[^.]+$", "");
        // Subtitles: "<same name>*.srt" next to the file, or any .srt when it is the only video in its folder.
        int videos = 0;
        for (File s : siblings) if (VIDEO.matcher(s.getName()).matches()) videos++;
        for (File s : siblings) {
            String sn = s.getName();
            if (!sn.toLowerCase(Locale.ROOT).endsWith(".srt")) continue;
            if (sn.startsWith(base) || videos == 1) it.subs.add(s);
        }
        Matcher ep = EP.matcher(base.replace('_', ' '));
        // The folder under the disk names the show or the film when the file's own name says little.
        File top = f.getParentFile();
        while (top != null && top.getParentFile() != null && !top.getParentFile().equals(root)) top = top.getParentFile();
        String folder = top != null && !top.equals(root) && !f.getParentFile().equals(root) ? top.getName() : "";
        if (ep.find()) {
            it.type = "series";
            it.season = Integer.parseInt(ep.group(1) != null ? ep.group(1) : ep.group(3));
            it.episode = Integer.parseInt(ep.group(2) != null ? ep.group(2) : ep.group(4));
            String before = base.replace('_', ' ').substring(0, ep.start()).trim();
            String src = clean(before).isEmpty() && !folder.isEmpty() ? folder : before;
            it.title = clean(src);
            it.year = year(src);
            if (it.year == 0 && !folder.isEmpty()) it.year = year(folder);
        } else {
            it.type = "movie";
            String src = year(base) == 0 && !folder.isEmpty() && year(folder) != 0 ? folder : base;
            it.title = clean(src);
            it.year = year(src);
            if (it.title.isEmpty()) it.title = clean(folder);
        }
        if (it.title.isEmpty()) it.title = base;
        return it;
    }

    static String clean(String s) {
        s = s.replaceAll("\\[[^]]*]", " ").replaceAll("\\((\\d{5,}|[^)]*(?:titulky|dabing)[^)]*)\\)", " ");
        s = s.replaceAll("[._]", " ").replaceAll("\\s+", " ").trim();
        // "godzilla-x-kong-the-new-empire-edfda14249 WEB": a dashed slug with a hash at its end.
        s = s.replaceAll("(?i)-[0-9a-f]{8,}(?=\\s|$)", "");
        String first = s.split(" ")[0];
        if (first.chars().filter(ch -> ch == '-').count() >= 2) s = s.replaceFirst(Pattern.quote(first), first.replace('-', ' '));
        Matcher w = Pattern.compile("(?i)\\s(web|tit|treZzoR)(\\s|$)").matcher(s);
        if (w.find()) s = s.substring(0, w.start());
        Matcher y = YEAR.matcher(s);
        int cut = s.length();
        while (y.find()) {
            if (y.start() > 0) {
                cut = y.start();
                break;
            }
        }
        Matcher j = JUNK.matcher(s);
        if (j.find() && j.start() > 0 && j.start() < cut) cut = j.start();
        s = s.substring(0, cut).replaceAll("[(\\[{,\\s-]+$", "").replaceAll("^[\\s-]+", "").trim();
        return s;
    }

    private static int year(String s) {
        Matcher y = YEAR.matcher(s.replaceAll("[._]", " "));
        int found = 0;
        while (y.find()) if (y.start() > 0) found = Integer.parseInt(y.group(1));
        return found;
    }

    static String key(File f) {
        return Long.toHexString((f.getAbsolutePath().hashCode() & 0xffffffffL) << 20 ^ (f.length() & 0xfffff));
    }

    static String fold(String s) {
        return Normalizer.normalize(s, Normalizer.Form.NFD).replaceAll("\\p{M}", "")
                .toLowerCase(Locale.ROOT).replace("&", "and").replaceAll("[^a-z0-9]", "");
    }

    // ---------------------------------------------------------------- match

    private void match(Item it) throws Exception {
        String k = it.type + "|" + fold(it.title) + "|" + it.year;
        JSONObject m = matches.optJSONObject(k);
        if (m == null || (m.has("miss") && System.currentTimeMillis() - m.optLong("miss") > 24 * 3600_000L)) {
            m = null;
            if (!addon.tmdbKey().isEmpty()) m = matchTmdb(it);
            if (m == null) m = matchCinemeta(it);
            if (m == null) Log.i(TAG, "no match for '" + it.title + "' (" + it.year + ") " + it.file.getName());
            m = m != null ? m : new JSONObject().put("miss", System.currentTimeMillis());
            matches.put(k, m);
        }
        if (m.has("id")) {
            it.id = m.getString("id");
            it.name = m.optString("name", it.title);
            it.poster = m.optString("poster", null);
            it.background = m.optString("background", null);
            it.description = m.optString("description", null);
        } else {
            it.id = "localfile:" + it.key;
            it.name = it.type.equals("series") ? it.title + " " + String.format(Locale.ROOT, "S%02dE%02d", it.season,
                    it.episode) : it.title;
        }
    }

    private JSONObject matchTmdb(Item it) throws Exception {
        boolean tv = it.type.equals("series");
        String q = URLEncoder.encode(it.title, "UTF-8");
        String yr = it.year == 0 ? "" : (tv ? "&first_air_date_year=" : "&year=") + it.year;
        JSONArray res = new JSONObject(addon.tmdb("/search/" + (tv ? "tv" : "movie") + "?query=" + q + yr
                + "&language=cs-CZ")).optJSONArray("results");
        if ((res == null || res.length() == 0) && it.year != 0) {
            res = new JSONObject(addon.tmdb("/search/" + (tv ? "tv" : "movie") + "?query=" + q + "&language=cs-CZ"))
                    .optJSONArray("results");
        }
        if (res == null) return null;
        for (int i = 0; i < res.length() && i < 5; i++) {
            JSONObject r = res.getJSONObject(i);
            String date = r.optString(tv ? "first_air_date" : "release_date");
            if (it.year != 0 && date.length() >= 4 && Math.abs(Integer.parseInt(date.substring(0, 4)) - it.year) > 1) continue;
            String imdb = new JSONObject(addon.tmdb("/" + (tv ? "tv" : "movie") + "/" + r.getInt("id") + "/external_ids"))
                    .optString("imdb_id");
            if (!imdb.startsWith("tt")) continue;
            JSONObject m = new JSONObject().put("id", imdb).put("name", r.optString(tv ? "name" : "title", it.title))
                    .put("description", r.optString("overview"));
            if (!r.optString("poster_path").isEmpty()) m.put("poster", "https://image.tmdb.org/t/p/w500" + r.optString("poster_path"));
            if (!r.optString("backdrop_path").isEmpty())
                m.put("background", "https://image.tmdb.org/t/p/w1280" + r.optString("backdrop_path"));
            return m;
        }
        return null;
    }

    private JSONObject matchCinemeta(Item it) throws Exception {
        JSONArray found = new JSONObject(TvReleasesAddon.get(CINEMETA + "/catalog/" + it.type + "/top/search="
                + URLEncoder.encode(it.title, "UTF-8").replace("+", "%20") + ".json")).optJSONArray("metas");
        String name = fold(it.title);
        for (int i = 0; found != null && i < found.length(); i++) {
            JSONObject c = found.getJSONObject(i);
            if (!TvReleasesAddon.similar(name, fold(c.optString("name")))) continue;
            Matcher y = Pattern.compile("(\\d{4})").matcher(c.optString("releaseInfo") + " " + c.optString("year"));
            if (it.year != 0 && y.find() && Math.abs(Integer.parseInt(y.group(1)) - it.year) > 1) continue;
            return new JSONObject().put("id", c.getString("id")).put("name", c.optString("name"))
                    .put("poster", c.optString("poster")).put("background", c.optString("background"))
                    .put("description", c.optString("description"));
        }
        return null;
    }

    // ---------------------------------------------------------------- add-on answers

    /** movie/local or series/local: one entry per film, one per show (its newest file decides the order). */
    String catalog(String type, int skip) throws Exception {
        fresh();
        Map<String, JSONObject> metas = new LinkedHashMap<>();
        for (Item it : items) {
            if (!it.type.equals(type) && !(it.id.startsWith("localfile:") && type.equals("movie"))) continue;
            if (it.id.startsWith("localfile:") && !type.equals("movie")) continue;
            if (metas.containsKey(it.id)) continue;
            JSONObject m = new JSONObject().put("id", it.id).put("type", it.id.startsWith("localfile:") ? "movie" : it.type)
                    .put("name", it.name).put("posterShape", "poster")
                    .put("description", "💾 Na disku: " + it.file.getName() + " · " + size(it.size)
                            + (it.description != null && !it.description.isEmpty() ? "\n\n" + it.description : ""));
            if (it.poster != null && !it.poster.isEmpty()) m.put("poster", it.poster);
            if (it.background != null && !it.background.isEmpty()) m.put("background", it.background);
            if (it.year != 0) m.put("releaseInfo", String.valueOf(it.year));
            metas.put(it.id, m);
        }
        JSONArray out = new JSONArray();
        int i = 0;
        for (JSONObject m : metas.values()) {
            if (i++ < skip) continue;
            if (out.length() >= 100) break;
            out.put(m);
        }
        return new JSONObject().put("metas", out).toString();
    }

    /** Details for a file with no match, so Nuvio can open its page. */
    String meta(String id) throws Exception {
        for (Item it : items) {
            if (!it.id.equals(id)) continue;
            JSONObject m = new JSONObject().put("id", id).put("type", "movie").put("name", it.name)
                    .put("description", "💾 " + it.file.getAbsolutePath() + "\n" + size(it.size))
                    .put("posterShape", "poster");
            if (it.year != 0) m.put("releaseInfo", String.valueOf(it.year));
            return new JSONObject().put("meta", m).toString();
        }
        return "{\"meta\":null}";
    }

    /** "tt123" (film), "tt123:1:2" (episode) or "localfile:…": the matching files as streams. */
    String streams(String type, String id) throws Exception {
        fresh();
        String[] p = id.split(":");
        boolean local = id.startsWith("localfile:");
        String base = local ? id : p[0];
        int season = !local && p.length >= 3 ? parse(p[1]) : -1, episode = !local && p.length >= 3 ? parse(p[2]) : -1;
        JSONArray out = new JSONArray();
        for (Item it : items) {
            if (!it.id.equals(base)) continue;
            if (!local && type.equals("series") && (it.season != season || it.episode != episode)) continue;
            if (!local && type.equals("movie") && !it.type.equals("movie")) continue;
            String q = quality(it.file.getName());
            JSONObject s = new JSONObject()
                    .put("name", "💾 Môj disk" + (q.isEmpty() ? "" : "\n" + q))
                    .put("title", it.file.getName() + "\n" + size(it.size))
                    .put("url", url(it.file))
                    .put("behaviorHints", new JSONObject().put("bingeGroup", "localdisk")
                            .put("filename", it.file.getName()).put("videoSize", it.size));
            if (!it.subs.isEmpty()) {
                JSONArray subs = new JSONArray();
                for (File sub : it.subs) {
                    String sn = sub.getName().toLowerCase(Locale.ROOT);
                    String lang = sn.contains(".en") || sn.contains("eng") ? "eng" : sn.contains(".sk") || sn.contains("slo") ? "slo" : "cze";
                    subs.put(new JSONObject().put("id", key(sub)).put("url", url(sub)).put("lang", lang));
                }
                s.put("subtitles", subs);
            }
            out.put(s);
        }
        return new JSONObject().put("streams", out).toString();
    }

    private String url(File f) throws Exception {
        return "http://127.0.0.1:" + port + "/file/" + key(f) + "/" + URLEncoder.encode(f.getName(), "UTF-8").replace("+", "%20");
    }

    private static int parse(String s) {
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException e) {
            return -2;
        }
    }

    private static String quality(String n) {
        String l = n.toLowerCase(Locale.ROOT);
        String q = l.contains("2160p") || l.contains("4k") || l.contains("uhd") ? "4K" : l.contains("1080p") ? "1080p"
                : l.contains("720p") ? "720p" : "";
        if (l.contains(".dv.") || l.contains(" dv ") || l.contains("dovi")) q += (q.isEmpty() ? "" : " ") + "DV";
        else if (l.contains("hdr")) q += (q.isEmpty() ? "" : " ") + "HDR";
        return q;
    }

    private static String size(long b) {
        return b >= 1L << 30 ? String.format(Locale.ROOT, "%.1f GB", b / (double) (1L << 30))
                : String.format(Locale.ROOT, "%d MB", b >> 20);
    }

    // ---------------------------------------------------------------- file

    /** GET or HEAD /file/<key>/<name>, with one byte range ("Range: bytes=a-" or "a-b") for seeking. */
    void serveFile(OutputStream out, String method, String path, String range) throws Exception {
        String[] parts = path.split("/");
        File f = parts.length > 2 ? files.get(parts[2]) : null;
        if (f == null || !f.isFile()) {
            out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            return;
        }
        long len = f.length(), start = 0, end = len - 1;
        boolean partial = false;
        if (range != null) {
            Matcher m = Pattern.compile("bytes=(\\d*)-(\\d*)").matcher(range);
            if (m.find()) {
                if (!m.group(1).isEmpty()) {
                    start = Long.parseLong(m.group(1));
                    if (!m.group(2).isEmpty()) end = Math.min(len - 1, Long.parseLong(m.group(2)));
                } else if (!m.group(2).isEmpty()) {
                    start = Math.max(0, len - Long.parseLong(m.group(2)));
                }
                partial = true;
            }
        }
        if (start >= len) {
            out.write(("HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */" + len
                    + "\r\nContent-Length: 0\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            return;
        }
        long count = end - start + 1;
        out.write(((partial ? "HTTP/1.1 206 Partial Content\r\n" : "HTTP/1.1 200 OK\r\n")
                + "Content-Type: " + mime(f.getName()) + "\r\n"
                + "Accept-Ranges: bytes\r\n"
                + (partial ? "Content-Range: bytes " + start + "-" + end + "/" + len + "\r\n" : "")
                + "Content-Length: " + count + "\r\n"
                + "Access-Control-Allow-Origin: *\r\n"
                + "Connection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
        if ("HEAD".equals(method)) return;
        try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
            raf.seek(start);
            byte[] buf = new byte[256 * 1024];
            while (count > 0) {
                int n = raf.read(buf, 0, (int) Math.min(buf.length, count));
                if (n <= 0) break;
                out.write(buf, 0, n);
                count -= n;
            }
        }
        out.flush();
    }

    private static String mime(String n) {
        String l = n.toLowerCase(Locale.ROOT);
        if (l.endsWith(".mkv")) return "video/x-matroska";
        if (l.endsWith(".mp4") || l.endsWith(".m4v")) return "video/mp4";
        if (l.endsWith(".avi")) return "video/x-msvideo";
        if (l.endsWith(".ts") || l.endsWith(".m2ts")) return "video/mp2t";
        if (l.endsWith(".mov")) return "video/quicktime";
        if (l.endsWith(".webm")) return "video/webm";
        if (l.endsWith(".srt")) return "application/x-subrip; charset=utf-8";
        return "application/octet-stream";
    }
}
