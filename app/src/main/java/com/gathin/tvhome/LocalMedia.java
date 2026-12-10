package com.gathin.tvhome;

import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.Closeable;
import java.io.File;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * "Môj disk" (2026-12-05): the films and episodes on the USB disks plugged into the Streamer and on FTP disks in the
 * home network (2026-12-06, the router's USB disk), for Nuvio, served by {@link TvReleasesAddon} on the same port.
 *
 * <ul>
 *   <li>Catalogs movie/local and series/local list what is on the disks, newest file first. Each file is matched to
 *   a title by its name (or its folder's, "Furiosa A Mad Max Saga (2024)/…"), through TMDB when a key is set (finds
 *   Czech titles too) and Cinemeta otherwise, so a pick opens the normal Nuvio page with poster and details.</li>
 *   <li>Streams: on any film or episode page, a file on a disk shows up as the source "💾 Môj disk" (or "Môj disk ·
 *   FTP"), with the .srt subtitles lying next to it.</li>
 *   <li>/file/&lt;key&gt;/&lt;name&gt; plays the file itself over HTTP with byte ranges (seeking). An FTP file is
 *   fetched from the FTP server with REST + RETR for each range, since the players can't open ftp:// themselves.</li>
 * </ul>
 * Files with no match keep their file name and get a "localfile:" id, answered by this add-on's meta and stream.
 * USB disks need All files access for the launcher (appops MANAGE_EXTERNAL_STORAGE allow, set by install.sh). FTP
 * disks are listed one per line in files/ftp_sources.txt as ftp://user:password@host/folder (written on the TV by
 * the user, never committed).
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
            + "hybrid|cz|sk|cze|dabing|titulky|ceske|multi|proper|repack|extended|unrated|imax|uhdrdv)(?![a-z])");
    private static final String[] SKIP_DIRS = {"android", "$recycle.bin", "system volume information", "lost.dir",
            "dcim", "pictures", "music", "podcasts", "ringtones", "alarms", "notifications", "audiobooks", ".thumbnails",
            // the router's disk: apps, photos, music, backups and the bin
            "apps", "pdf", "5_flac audio", "6_fuji_photo", "google tv zaloha", "nuvio", "movie_trash", "titulky",
            "ziddo", "dokumenty dom", "wd smartware pro free trial", "autorun"};

    /** A video or subtitle file, on a USB disk (path is a file path) or on an FTP disk (path on that server). */
    static final class Src {
        final String path, name;
        final long size, modified;
        final FtpSource ftp;

        Src(String path, long size, long modified, FtpSource ftp) {
            this.path = path;
            this.name = path.substring(path.lastIndexOf('/') + 1);
            this.size = size;
            this.modified = modified;
            this.ftp = ftp;
        }

        String parent() {
            int i = path.lastIndexOf('/');
            return i > 0 ? path.substring(0, i) : "/";
        }

        String key() {
            String id = (ftp != null ? ftp.host + ":" : "") + path;
            return Long.toHexString((id.hashCode() & 0xffffffffL) << 20 ^ (size & 0xfffff));
        }
    }

    static final class FtpSource {
        final String host, user, pass, root;
        final int port;

        FtpSource(String url) throws Exception {
            Matcher m = Pattern.compile("^ftp://(?:([^:@/]*)(?::([^@/]*))?@)?([^:/]+)(?::(\\d+))?(/.*)?$").matcher(url.trim());
            if (!m.find()) throw new Exception("bad FTP source");
            user = m.group(1) != null ? URLDecoder.decode(m.group(1), "UTF-8") : "anonymous";
            pass = m.group(2) != null ? URLDecoder.decode(m.group(2), "UTF-8") : "";
            host = m.group(3);
            port = m.group(4) != null ? Integer.parseInt(m.group(4)) : 21;
            String r = m.group(5) != null ? URLDecoder.decode(m.group(5), "UTF-8") : "/";
            root = r.length() > 1 && r.endsWith("/") ? r.substring(0, r.length() - 1) : r;
        }
    }

    static final class Item {
        Src file;
        String key, type, title, alt, id, name, poster, background, description;
        int year, season, episode;
        long size, modified;
        final List<Src> subs = new ArrayList<>();
    }

    private final TvReleasesAddon addon;
    private final File matchFile, ftpFile;
    private final int port;
    private JSONObject matches;                       // type|title|year -> {id, name, poster, ...} or {miss: time}
    private volatile List<Item> items = Collections.emptyList();
    private final Map<String, Src> files = new ConcurrentHashMap<>();
    private volatile long scannedAt;
    private volatile boolean scanning, again;

    LocalMedia(TvReleasesAddon addon, File dir, int port) {
        this.addon = addon;
        this.port = port;
        matchFile = new File(dir, "localmedia_ids.json");
        ftpFile = new File(dir, "ftp_sources.txt");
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
        // /storage itself can't be listed by apps; the disks' mount points come from /proc/mounts and StorageManager.
        Set<String> vols = new LinkedHashSet<>();
        try {
            for (String line : TvReleasesAddon.read(new File("/proc/mounts")).split("\n")) {
                String[] f = line.split(" ");
                if (f.length > 1 && f[1].matches("/storage/[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}")) vols.add(f[1]);
            }
        } catch (Exception e) {
            // StorageManager below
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
            if (root.isDirectory()) walk(v, root, 0, found);
        }
        int usb = found.size();
        for (FtpSource s : ftpSources()) {
            try (Ftp ftp = new Ftp(s)) {
                walkFtp(ftp, s, s.root, 0, found);
            } catch (Exception e) {
                Log.w(TAG, "FTP " + s.host + ": " + e.getMessage());
            }
        }
        Log.i(TAG, "found " + usb + " videos on the USB disks, " + (found.size() - usb) + " on FTP");
        for (Item it : found) {
            files.put(it.key, it.file);
            for (Src s : it.subs) files.put(s.key(), s);
            try {
                match(it);
            } catch (Exception e) {
                Log.w(TAG, "match " + it.file.name + ": " + e);
                if (it.id == null) {
                    it.id = "localfile:" + it.key;
                    it.name = it.title;
                }
            }
        }
        found.sort((a, b) -> Long.compare(b.modified, a.modified));
        items = found;
        TvReleasesAddon.write(matchFile, matches.toString());
    }

    private List<FtpSource> ftpSources() {
        List<FtpSource> out = new ArrayList<>();
        try {
            if (!ftpFile.isFile()) return out;
            for (String line : TvReleasesAddon.read(ftpFile).split("\n")) {
                if (line.trim().startsWith("ftp://")) out.add(new FtpSource(line));
            }
        } catch (Exception e) {
            Log.w(TAG, "ftp_sources.txt: " + e.getMessage());
        }
        return out;
    }

    private void walk(String root, File dir, int depth, List<Item> out) {
        File[] list = dir.listFiles();
        if (list == null) {
            if (depth == 0) Log.w(TAG, "cannot read " + dir + " (All files access missing?)");
            return;
        }
        List<Src> here = new ArrayList<>();
        for (File f : list) {
            String lower = f.getName().toLowerCase(Locale.ROOT);
            if (f.isDirectory()) {
                if (depth < 5 && !lower.startsWith(".") && !(depth == 0 && isSkipped(lower))) walk(root, f, depth + 1, out);
            } else {
                here.add(new Src(f.getAbsolutePath(), f.length(), f.lastModified(), null));
            }
        }
        collect(root, here, out);
    }

    private void walkFtp(Ftp ftp, FtpSource s, String dir, int depth, List<Item> out) throws Exception {
        List<Src> here = new ArrayList<>();
        List<String> dirs = new ArrayList<>();
        for (String line : ftp.list(dir)) {
            Matcher m = LIST.matcher(line);
            if (!m.find()) continue;
            String name = m.group(4);
            if (name.equals(".") || name.equals("..")) continue;
            String path = (dir.equals("/") ? "" : dir) + "/" + name;
            if (m.group(1).equals("d")) {
                String lower = name.toLowerCase(Locale.ROOT);
                if (depth < 5 && !lower.startsWith(".") && !isSkipped(lower)) dirs.add(path);
            } else if (m.group(1).equals("-")) {
                here.add(new Src(path, Long.parseLong(m.group(2)), listDate(m.group(3)), s));
            }
        }
        collect(s.root, here, out);
        for (String d : dirs) walkFtp(ftp, s, d, depth + 1, out);
    }

    /** "-rwxrwxrwx 1 root root 4522313230 Apr 10  2026 Detective Hole S01E05 ….mkv" */
    private static final Pattern LIST = Pattern.compile(
            "^([d\\-l])\\S*\\s+\\d+\\s+\\S+\\s+\\S+\\s+(\\d+)\\s+(\\w{3}\\s+\\d{1,2}\\s+(?:\\d{4}|\\d{1,2}:\\d{2}))\\s(.+)$");

    private static long listDate(String s) {
        try {
            s = s.replaceAll("\\s+", " ");
            if (s.contains(":")) {
                Calendar now = Calendar.getInstance();
                long t = new SimpleDateFormat("MMM d HH:mm yyyy", Locale.US).parse(s + " " + now.get(Calendar.YEAR)).getTime();
                return t > now.getTimeInMillis() + 86_400_000L
                        ? new SimpleDateFormat("MMM d HH:mm yyyy", Locale.US).parse(s + " " + (now.get(Calendar.YEAR) - 1)).getTime() : t;
            }
            return new SimpleDateFormat("MMM d yyyy", Locale.US).parse(s).getTime();
        } catch (Exception e) {
            return 0;
        }
    }

    /** The videos among a folder's files, each with its subtitles. */
    private static void collect(String root, List<Src> here, List<Item> out) {
        for (Src f : here) {
            String lower = f.name.toLowerCase(Locale.ROOT);
            if (VIDEO.matcher(lower).matches() && f.size >= MIN_VIDEO && !lower.contains("sample")) out.add(parse(root, f, here));
        }
    }

    private static boolean isSkipped(String name) {
        for (String s : SKIP_DIRS) if (s.equals(name)) return true;
        return false;
    }

    private static Item parse(String root, Src f, List<Src> siblings) {
        Item it = new Item();
        it.file = f;
        it.key = f.key();
        it.size = f.size;
        it.modified = f.modified;
        String base = f.name.replaceFirst("\\.[^.]+$", "");
        // Subtitles: "<same name>*.srt" next to the file, or any .srt when it is the only video in its folder.
        int videos = 0;
        for (Src s : siblings) if (VIDEO.matcher(s.name).matches() && s.size >= MIN_VIDEO) videos++;
        for (Src s : siblings) {
            if (!s.name.toLowerCase(Locale.ROOT).endsWith(".srt")) continue;
            if (s.name.startsWith(base) || videos == 1) it.subs.add(s);
        }
        Matcher ep = EP.matcher(base.replace('_', ' '));
        // The file's own folder names the show or the film when the file's name says little.
        String folder = f.parent().equals(root) ? "" : f.parent().substring(f.parent().lastIndexOf('/') + 1);
        if (ep.find()) {
            it.type = "series";
            it.season = Integer.parseInt(ep.group(1) != null ? ep.group(1) : ep.group(3));
            it.episode = Integer.parseInt(ep.group(2) != null ? ep.group(2) : ep.group(4));
            String before = base.replace('_', ' ').substring(0, ep.start()).trim();
            String src = clean(before).isEmpty() && !folder.isEmpty() ? folder : before;
            it.title = clean(src);
            it.year = year(src);
            if (it.year == 0 && !folder.isEmpty()) it.year = year(folder);
            if (!folder.isEmpty() && !clean(folder).equalsIgnoreCase(it.title)) it.alt = clean(folder);
        } else {
            it.type = "movie";
            String src = year(base) == 0 && !folder.isEmpty() && year(folder) != 0 ? folder : base;
            it.title = clean(src);
            it.year = year(src);
            if (it.title.isEmpty()) it.title = clean(folder);
        }
        // "2025 Ballerina 2160p…": a year in front of the title.
        Matcher lead = Pattern.compile("^(19[3-9]\\d|20[0-4]\\d)[ .]+(.+)$").matcher(it.title);
        if (lead.find()) {
            if (it.year == 0) it.year = Integer.parseInt(lead.group(1));
            it.title = clean(lead.group(2));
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
        return new Src(f.getAbsolutePath(), f.length(), 0, null).key();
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
            // The title as it is, then its parts: "CESTA ZLOCINU-Crime 101", "Project Hail Mary (Spasitel)",
            // and for an episode its show's folder ("Markovic - Straka").
            Set<String> tries = new LinkedHashSet<>();
            tries.add(it.title);
            String noParen = it.title.replaceAll("\\([^)]*\\)", " ").replaceAll("\\s+", " ").trim();
            tries.add(noParen);
            Matcher par = Pattern.compile("\\(([^)]*[A-Za-z][^)]*)\\)").matcher(it.title);
            while (par.find()) tries.add(par.group(1).trim());
            for (String part : noParen.split("\\s*-\\s*")) if (part.trim().length() > 2) tries.add(part.trim());
            if (it.alt != null) tries.add(it.alt);
            for (String t : tries) {
                if (t.isEmpty()) continue;
                if (!addon.tmdbKey().isEmpty()) m = matchTmdb(it, t);
                if (m == null) m = matchCinemeta(it, t);
                if (m != null) break;
            }
            if (m == null) Log.i(TAG, "no match for '" + it.title + "' (" + it.year + ") " + it.file.name);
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

    private JSONObject matchTmdb(Item it, String title) throws Exception {
        boolean tv = it.type.equals("series");
        String q = URLEncoder.encode(title, "UTF-8");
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

    private JSONObject matchCinemeta(Item it, String title) throws Exception {
        JSONArray found = new JSONObject(TvReleasesAddon.get(CINEMETA + "/catalog/" + it.type + "/top/search="
                + URLEncoder.encode(title, "UTF-8").replace("+", "%20") + ".json")).optJSONArray("metas");
        String name = fold(title);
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
                    .put("description", (it.file.ftp != null ? "💾 Na FTP disku: " : "💾 Na disku: ") + it.file.name
                            + " · " + size(it.size)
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
                    .put("description", "💾 " + (it.file.ftp != null ? "FTP " + it.file.ftp.host + ": " : "")
                            + it.file.path + "\n" + size(it.size))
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
            String q = quality(it.file.name);
            JSONObject s = new JSONObject()
                    .put("name", "💾 Môj disk" + (it.file.ftp != null ? " · FTP" : "") + (q.isEmpty() ? "" : "\n" + q))
                    .put("title", it.file.name + "\n" + size(it.size))
                    .put("url", url(it.file))
                    .put("behaviorHints", new JSONObject().put("bingeGroup", "localdisk")
                            .put("filename", it.file.name).put("videoSize", it.size));
            if (!it.subs.isEmpty()) {
                JSONArray subs = new JSONArray();
                for (Src sub : it.subs) {
                    String sn = sub.name.toLowerCase(Locale.ROOT);
                    String lang = sn.contains(".en") || sn.contains("eng") ? "eng" : sn.contains(".sk") || sn.contains("slo") ? "slo" : "cze";
                    subs.put(new JSONObject().put("id", sub.key()).put("url", url(sub)).put("lang", lang));
                }
                s.put("subtitles", subs);
            }
            out.put(s);
        }
        return new JSONObject().put("streams", out).toString();
    }

    private String url(Src f) throws Exception {
        String host = TvReleasesAddon.REQ_HOST.get();
        if (host == null || host.isEmpty()) host = "127.0.0.1:" + port;
        return "http://" + host + "/file/" + f.key() + "/" + URLEncoder.encode(f.name, "UTF-8").replace("+", "%20");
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
        if (l.contains(".dv.") || l.contains(" dv ") || l.contains("dovi") || l.contains("uhdrdv")) q += (q.isEmpty() ? "" : " ") + "DV";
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
        Src f = parts.length > 2 ? files.get(parts[2]) : null;
        if (f == null || (f.ftp == null && !new File(f.path).isFile())) {
            out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            return;
        }
        long len = f.ftp != null ? f.size : new File(f.path).length(), start = 0, end = len - 1;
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
        String head = (partial ? "HTTP/1.1 206 Partial Content\r\n" : "HTTP/1.1 200 OK\r\n")
                + "Content-Type: " + mime(f.name) + "\r\n"
                + "Accept-Ranges: bytes\r\n"
                + (partial ? "Content-Range: bytes " + start + "-" + end + "/" + len + "\r\n" : "")
                + "Content-Length: " + count + "\r\n"
                + "Access-Control-Allow-Origin: *\r\n"
                + "Connection: close\r\n\r\n";
        if (f.ftp == null) {
            out.write(head.getBytes(StandardCharsets.US_ASCII));
            if ("HEAD".equals(method)) return;
            try (RandomAccessFile raf = new RandomAccessFile(f.path, "r")) {
                raf.seek(start);
                copy(new java.io.FileInputStream(raf.getFD()), out, count);
            }
        } else {
            if ("HEAD".equals(method)) {
                out.write(head.getBytes(StandardCharsets.US_ASCII));
                return;
            }
            try (Ftp ftp = new Ftp(f.ftp)) {
                InputStream in = ftp.retr(f.path, start);
                out.write(head.getBytes(StandardCharsets.US_ASCII));
                copy(in, out, count);
            } catch (Exception e) {
                Log.w(TAG, "FTP read " + f.name + " @" + start + ": " + e.getMessage());
                throw e;
            }
        }
        out.flush();
    }

    private static void copy(InputStream in, OutputStream out, long count) throws Exception {
        byte[] buf = new byte[256 * 1024];
        while (count > 0) {
            int n = in.read(buf, 0, (int) Math.min(buf.length, count));
            if (n <= 0) break;
            out.write(buf, 0, n);
            count -= n;
        }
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

    // ---------------------------------------------------------------- FTP

    /** Just enough FTP: log in, list a folder (CWD + LIST), read a file from an offset (REST + RETR), passive mode. */
    static final class Ftp implements Closeable {
        private final Socket ctl;
        private final BufferedReader in;
        private final OutputStream out;
        private final String host;
        private Socket data;

        Ftp(FtpSource s) throws Exception {
            host = s.host;
            ctl = new Socket();
            ctl.connect(new InetSocketAddress(s.host, s.port), 8_000);
            ctl.setSoTimeout(20_000);
            in = new BufferedReader(new InputStreamReader(ctl.getInputStream(), StandardCharsets.UTF_8));
            out = ctl.getOutputStream();
            expect(reply(), "2");
            String r = cmd("USER " + s.user);
            if (r.startsWith("3")) r = cmd("PASS " + s.pass);
            if (!r.startsWith("2")) throw new Exception("login refused: " + r.substring(0, Math.min(3, r.length())));
            cmd("OPTS UTF8 ON");
            expect(cmd("TYPE I"), "2");
        }

        private String reply() throws Exception {
            String line = in.readLine();
            if (line == null) throw new Exception("FTP closed");
            if (line.length() > 3 && line.charAt(3) == '-') {
                String code = line.substring(0, 3);
                String l;
                while ((l = in.readLine()) != null && !(l.startsWith(code) && l.length() > 3 && l.charAt(3) == ' ')) {
                    // the lines of a multi-line reply
                }
            }
            return line;
        }

        private String cmd(String c) throws Exception {
            out.write((c + "\r\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
            return reply();
        }

        private static void expect(String r, String first) throws Exception {
            if (!r.startsWith(first)) throw new Exception("FTP: " + r);
        }

        private Socket pasv() throws Exception {
            String r = cmd("PASV");
            Matcher m = Pattern.compile("(\\d+),(\\d+),(\\d+),(\\d+),(\\d+),(\\d+)").matcher(r);
            if (!m.find()) throw new Exception("FTP: " + r);
            Socket d = new Socket();
            // The server's own address can be wrong behind NAT; the control connection's host is what works.
            d.connect(new InetSocketAddress(host, Integer.parseInt(m.group(5)) * 256 + Integer.parseInt(m.group(6))), 8_000);
            d.setSoTimeout(30_000);
            return d;
        }

        List<String> list(String dir) throws Exception {
            expect(cmd("CWD " + dir), "2");
            List<String> lines = new ArrayList<>();
            try (Socket d = pasv()) {
                String r = cmd("LIST");
                if (!r.startsWith("1")) throw new Exception("FTP LIST: " + r);
                BufferedReader br = new BufferedReader(new InputStreamReader(d.getInputStream(), StandardCharsets.UTF_8));
                String l;
                while ((l = br.readLine()) != null) lines.add(l);
            }
            reply();
            return lines;
        }

        InputStream retr(String path, long offset) throws Exception {
            data = pasv();
            if (offset > 0) expect(cmd("REST " + offset), "3");
            String r = cmd("RETR " + path);
            if (!r.startsWith("1")) throw new Exception("FTP RETR: " + r);
            return data.getInputStream();
        }

        @Override
        public void close() {
            try {
                if (data != null) data.close();
            } catch (Exception ignored) {
                // closing
            }
            try {
                out.write("QUIT\r\n".getBytes(StandardCharsets.US_ASCII));
            } catch (Exception ignored) {
                // closing
            }
            try {
                ctl.close();
            } catch (Exception ignored) {
                // closing
            }
        }
    }
}
