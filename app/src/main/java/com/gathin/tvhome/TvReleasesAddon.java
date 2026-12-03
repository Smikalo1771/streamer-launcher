package com.gathin.tvhome;

import android.content.Context;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A Stremio-protocol catalog add-on for Nuvio, served by the launcher itself on http://127.0.0.1:PORT (config.xml
 * tvreleases_addon, 2026-12-03). It reads the public preview of a Telegram channel that announces new TV episodes
 * ("📺 Yellowjackets [ S04 E02 ] / 🖥 Webrip Released"), finds each show's IMDb id through Cinemeta, and offers the
 * shows as one catalog, newest first. Each item carries the real IMDb id, so picking it in Nuvio opens that series'
 * own page with its seasons and episodes; streams come from the add-ons already installed in Nuvio. The add-on has
 * only a catalog: it serves no metadata and no streams.
 *
 * A second catalog, "Nové filmy" (2026-12-03), does the same for a channel announcing new films ("🎥 Wicker 2026 /
 * 🖥 Web-dl Released", config.xml movreleases_channel), matched on Cinemeta by title and year, with the source quality
 * (Web-DL, or HDCam, a recording made in a cinema) shown with each film.
 *
 * Install in Nuvio: http://127.0.0.1:7979/manifest.json. Started from HomeKeyService, which runs all the time.
 * Cached in files/tvreleases.json (the catalog) and files/tvreleases_ids.json (title to IMDb id), so the catalog
 * answers at once after a restart; it is refreshed in the background when older than REFRESH_MS.
 */
final class TvReleasesAddon {

    private static final String TAG = "TvReleases";
    private static final long REFRESH_MS = 30 * 60_000L;
    private static final int PAGES = 3;          // about 20 posts a page
    private static final int MAX_SHOWS = 40;
    private static final String CINEMETA = "https://v3-cinemeta.strem.io";
    private static final String UA = "Mozilla/5.0 (Linux; Android 14) tvhome";

    private static TvReleasesAddon instance;

    private final Context context;
    private final String channel, movieChannel;
    private final int port;
    private final File catalogFile, idsFile, movieFile;
    private volatile String catalogJson, movieJson;
    private volatile long builtAt, movieBuiltAt;
    private volatile boolean refreshing, movieRefreshing;
    private JSONObject ids;      // normalized title -> {id, name, poster, ...} or {miss: time}

    static synchronized void start(Context c) {
        if (instance != null) return;
        instance = new TvReleasesAddon(c.getApplicationContext());
        instance.listen();
    }

    private TvReleasesAddon(Context c) {
        context = c;
        channel = c.getString(R.string.tvreleases_channel);
        movieChannel = c.getString(R.string.movreleases_channel);
        port = c.getResources().getInteger(R.integer.tvreleases_port);
        File dir = c.getExternalFilesDir(null) != null ? c.getExternalFilesDir(null) : c.getFilesDir();
        catalogFile = new File(dir, "tvreleases.json");
        idsFile = new File(dir, "tvreleases_ids.json");
        movieFile = new File(dir, "movreleases.json");
        try {
            if (catalogFile.isFile()) {
                catalogJson = read(catalogFile);
                builtAt = catalogFile.lastModified();
            }
            if (movieFile.isFile()) {
                movieJson = read(movieFile);
                movieBuiltAt = movieFile.lastModified();
            }
            ids = idsFile.isFile() ? new JSONObject(read(idsFile)) : new JSONObject();
        } catch (Exception e) {
            ids = new JSONObject();
        }
    }

    // ---------------------------------------------------------------- HTTP

    private void listen() {
        Thread t = new Thread(() -> {
            while (true) {
                try (ServerSocket server = new ServerSocket(port, 16, InetAddress.getByName("127.0.0.1"))) {
                    Log.i(TAG, "listening on 127.0.0.1:" + port);
                    while (true) {
                        Socket s = server.accept();
                        Thread h = new Thread(() -> serve(s), "tvr-req");
                        h.setDaemon(true);
                        h.start();
                    }
                } catch (Exception e) {
                    Log.w(TAG, "server: " + e);
                    try {
                        Thread.sleep(10_000);
                    } catch (InterruptedException ie) {
                        return;
                    }
                }
            }
        }, "tvr-http");
        t.setDaemon(true);
        t.start();
    }

    private void serve(Socket s) {
        try (Socket sock = s) {
            sock.setSoTimeout(10_000);
            BufferedReader in = new BufferedReader(new InputStreamReader(sock.getInputStream(), StandardCharsets.UTF_8));
            String line = in.readLine();
            if (line == null) return;
            String[] req = line.split(" ");
            while ((line = in.readLine()) != null && !line.isEmpty()) {
                // headers are not needed
            }
            String path = req.length > 1 ? req[1] : "/";
            int q = path.indexOf('?');
            if (q >= 0) path = path.substring(0, q);
            int code = 200;
            String body;
            if (path.equals("/") || path.equals("/manifest.json")) {
                body = manifest();
            } else if (path.startsWith("/catalog/series/tvreleases")) {
                // Nuvio pages with /skip=N: everything fits on the first page.
                body = path.contains("skip=") && !path.contains("skip=0") ? "{\"metas\":[]}" : catalog();
            } else if (!movieChannel.isEmpty() && path.startsWith("/catalog/movie/movreleases")) {
                body = path.contains("skip=") && !path.contains("skip=0") ? "{\"metas\":[]}" : movieCatalog();
            } else {
                code = 404;
                body = "{\"err\":\"not found\"}";
            }
            byte[] b = body.getBytes(StandardCharsets.UTF_8);
            OutputStream out = sock.getOutputStream();
            out.write(("HTTP/1.1 " + code + (code == 200 ? " OK" : " Not Found") + "\r\n"
                    + "Content-Type: application/json; charset=utf-8\r\n"
                    + "Access-Control-Allow-Origin: *\r\n"
                    + "Access-Control-Allow-Headers: *\r\n"
                    + "Cache-Control: max-age=600\r\n"
                    + "Content-Length: " + b.length + "\r\n"
                    + "Connection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            if (!"HEAD".equals(req[0])) out.write(b);
            out.flush();
        } catch (Exception e) {
            Log.w(TAG, "request: " + e);
        }
    }

    private String manifest() throws Exception {
        JSONObject cat = new JSONObject().put("type", "series").put("id", "tvreleases")
                .put("name", "Nové epizódy").put("extra", new JSONArray()
                        .put(new JSONObject().put("name", "skip").put("isRequired", false)));
        JSONArray cats = new JSONArray().put(cat);
        JSONArray types = new JSONArray().put("series");
        String about = "Nové epizódy seriálov podľa Telegram kanála @" + channel;
        if (!movieChannel.isEmpty()) {
            cats.put(new JSONObject().put("type", "movie").put("id", "movreleases").put("name", "Nové filmy")
                    .put("extra", new JSONArray().put(new JSONObject().put("name", "skip").put("isRequired", false))));
            types.put("movie");
            about += " a nové filmy podľa @" + movieChannel;
        }
        return new JSONObject()
                .put("id", "sk.filip.tvreleases")
                .put("version", "1.1.0")
                .put("name", "TV Releases")
                .put("description", about + ". Klik otvorí seriál alebo film; prehráva sa z tvojich ostatných doplnkov.")
                .put("resources", new JSONArray().put("catalog"))
                .put("types", types)
                .put("idPrefixes", new JSONArray().put("tt"))
                .put("catalogs", cats)
                .put("behaviorHints", new JSONObject().put("configurable", false))
                .toString();
    }

    /** The cached catalog; a stale one is refreshed in the background, an empty one right away. */
    private String catalog() {
        boolean stale = System.currentTimeMillis() - builtAt > REFRESH_MS;
        if (catalogJson == null) {
            refresh();
        } else if (stale && !refreshing) {
            Thread t = new Thread(this::refresh, "tvr-refresh");
            t.setDaemon(true);
            t.start();
        }
        return catalogJson != null ? catalogJson : "{\"metas\":[]}";
    }

    private String movieCatalog() {
        boolean stale = System.currentTimeMillis() - movieBuiltAt > REFRESH_MS;
        if (movieJson == null) {
            refreshMovies();
        } else if (stale && !movieRefreshing) {
            Thread t = new Thread(this::refreshMovies, "tvr-movies");
            t.setDaemon(true);
            t.start();
        }
        return movieJson != null ? movieJson : "{\"metas\":[]}";
    }

    // ---------------------------------------------------------------- channel

    /** One announcement: show title, season, episode text ("02", "01-08"), "Finale"/"Complete", post time. */
    static final class Post {
        final int id;
        final String title, episodes, tag;
        final int season;
        final long time;

        Post(int id, String title, int season, String episodes, String tag, long time) {
            this.id = id;
            this.title = title;
            this.season = season;
            this.episodes = episodes;
            this.tag = tag;
            this.time = time;
        }
    }

    private static final Pattern POST_ID = Pattern.compile("data-post=\"[^\"/]+/(\\d+)\"");
    private static final Pattern TEXT = Pattern.compile("tgme_widget_message_text[^>]*>(.*?)</div>", Pattern.DOTALL);
    private static final Pattern TIME = Pattern.compile("<time datetime=\"([^\"]+)\"");
    private static final Pattern ANNOUNCE = Pattern.compile(
            "📺\\s*(.+?)\\s*\\[\\s*S(\\d+)\\s*E\\s*([\\d\\s\\-–]+?)\\s*\\]\\s*([A-Za-z]+)?");
    private static final Pattern PREV = Pattern.compile("rel=\"prev\" href=\"[^\"]*before=(\\d+)\"");

    static List<Post> parse(String html) {
        List<Post> posts = new ArrayList<>();
        String[] blocks = html.split("tgme_widget_message_wrap");
        for (int i = 1; i < blocks.length; i++) {
            String b = blocks[i];
            Matcher id = POST_ID.matcher(b), text = TEXT.matcher(b), time = TIME.matcher(b);
            if (!id.find() || !text.find()) continue;
            String plain = unescape(text.group(1).replaceAll("<br\\s*/?>", "\n").replaceAll("<[^>]+>", ""));
            Matcher a = ANNOUNCE.matcher(plain);
            if (!a.find()) continue;
            long t = 0;
            if (time.find()) {
                try {
                    t = java.time.OffsetDateTime.parse(time.group(1)).toInstant().toEpochMilli();
                } catch (Exception ignored) {
                    // no time
                }
            }
            String tag = a.group(4);
            if (tag != null && !tag.equalsIgnoreCase("Finale") && !tag.equalsIgnoreCase("Complete")) tag = null;
            posts.add(new Post(Integer.parseInt(id.group(1)), a.group(1).trim(), Integer.parseInt(a.group(2)),
                    a.group(3).replaceAll("\\s", "").replace('–', '-'), tag, t));
        }
        return posts;
    }

    private static String unescape(String s) {
        return s.replace("&amp;", "&").replace("&#39;", "'").replace("&quot;", "\"").replace("&lt;", "<")
                .replace("&gt;", ">").replace("&nbsp;", " ");
    }

    /** One film announcement: title, year, source quality ("Web-dl", "HDCam"), post time. */
    static final class MoviePost {
        final int id, year;
        final String title, quality;
        final long time;

        MoviePost(int id, String title, int year, String quality, long time) {
            this.id = id;
            this.title = title;
            this.year = year;
            this.quality = quality;
            this.time = time;
        }
    }

    // The year is the last one before the 🖥 line, so "Blade Runner 2049 2026" keeps 2049 in the title.
    private static final Pattern MOVIE = Pattern.compile(
            "🎥\\s*(.+?)\\s+((?:19|20)\\d{2})\\s*(?=\\n|🖥|$)(?:[\\s\\S]*?🖥\\s*([A-Za-z][A-Za-z\\-]*))?");

    static List<MoviePost> parseMovies(String html) {
        List<MoviePost> posts = new ArrayList<>();
        String[] blocks = html.split("tgme_widget_message_wrap");
        for (int i = 1; i < blocks.length; i++) {
            String b = blocks[i];
            Matcher id = POST_ID.matcher(b), text = TEXT.matcher(b), time = TIME.matcher(b);
            if (!id.find() || !text.find()) continue;
            String plain = unescape(text.group(1).replaceAll("<br\\s*/?>", "\n").replaceAll("<[^>]+>", ""))
                    .replaceAll("[\u200b\u200c\u200d\ufe0f\u2060]", "");
            Matcher a = MOVIE.matcher(plain);
            if (!a.find()) continue;
            long t = 0;
            if (time.find()) {
                try {
                    t = java.time.OffsetDateTime.parse(time.group(1)).toInstant().toEpochMilli();
                } catch (Exception ignored) {
                    // no time
                }
            }
            posts.add(new MoviePost(Integer.parseInt(id.group(1)), a.group(1).trim(), Integer.parseInt(a.group(2)),
                    a.group(3) != null ? a.group(3) : "", t));
        }
        return posts;
    }

    /** "Web-dl" -> "Web-DL", "HDCam" -> "HDCam"; for the label under the poster. */
    static String qualityLabel(String q) {
        String l = q.toLowerCase(Locale.ROOT);
        if (l.startsWith("web-dl") || l.equals("webdl")) return "Web-DL";
        if (l.startsWith("webrip")) return "WebRip";
        if (l.startsWith("hdcam") || l.equals("cam")) return "HDCam";
        if (l.startsWith("hdts") || l.startsWith("ts")) return "HDTS";
        if (l.startsWith("bluray") || l.startsWith("blu")) return "BluRay";
        return q;
    }

    static String norm(String s) {
        return s.toLowerCase(Locale.ROOT).replace("&", "and").replaceAll("[^a-z0-9]", "");
    }

    // ---------------------------------------------------------------- refresh

    private synchronized void refresh() {
        if (refreshing) return;
        refreshing = true;
        try {
            List<Post> posts = new ArrayList<>();
            String url = "https://t.me/s/" + channel;
            for (int p = 0; p < PAGES && url != null; p++) {
                String html = get(url);
                posts.addAll(parse(html));
                Matcher prev = PREV.matcher(html);
                url = prev.find() ? "https://t.me/s/" + channel + "?before=" + prev.group(1) : null;
            }
            if (posts.isEmpty()) {
                Log.w(TAG, "no posts parsed");
                return;
            }
            posts.sort((x, y) -> Integer.compare(y.id, x.id));   // newest first

            JSONArray metas = new JSONArray();
            Set<String> seen = new HashSet<>();
            DateTimeFormatter day = DateTimeFormatter.ofPattern("d. M.").withZone(ZoneId.systemDefault());
            for (Post post : posts) {
                if (metas.length() >= MAX_SHOWS) break;
                String key = norm(post.title);
                if (!seen.add(key)) continue;
                JSONObject m = resolve(post);
                if (m == null) continue;
                StringBuilder ep = new StringBuilder("S").append(String.format(Locale.ROOT, "%02d", post.season))
                        .append(" E").append(post.episodes);
                if ("Finale".equalsIgnoreCase(post.tag)) ep.append(" · finále");
                if ("Complete".equalsIgnoreCase(post.tag)) ep.append(" · celá séria");
                String when = post.time > 0 ? day.format(Instant.ofEpochMilli(post.time)) : "";
                JSONObject out = new JSONObject()
                        .put("id", m.getString("id"))
                        .put("type", "series")
                        .put("name", m.optString("name", post.title))
                        .put("poster", m.optString("poster", ""))
                        .put("posterShape", "poster")
                        .put("releaseInfo", ep.toString())
                        .put("description", "Nové: " + ep + (when.isEmpty() ? "" : " (" + when + ")")
                                + (m.optString("description").isEmpty() ? "" : "\n\n" + m.optString("description")));
                if (!m.optString("background").isEmpty()) out.put("background", m.optString("background"));
                if (!m.optString("logo").isEmpty()) out.put("logo", m.optString("logo"));
                metas.put(out);
            }
            String json = new JSONObject().put("metas", metas).toString();
            catalogJson = json;
            builtAt = System.currentTimeMillis();
            write(catalogFile, json);
            write(idsFile, ids.toString());
            Log.i(TAG, "catalog: " + metas.length() + " shows from " + posts.size() + " posts");
        } catch (Exception e) {
            Log.w(TAG, "refresh: " + e);
            builtAt = System.currentTimeMillis() - REFRESH_MS + 5 * 60_000L;   // try again in 5 min
        } finally {
            refreshing = false;
        }
    }

    private synchronized void refreshMovies() {
        if (movieRefreshing) return;
        movieRefreshing = true;
        try {
            List<MoviePost> posts = new ArrayList<>();
            String url = "https://t.me/s/" + movieChannel;
            for (int p = 0; p < PAGES && url != null; p++) {
                String html = get(url);
                posts.addAll(parseMovies(html));
                Matcher prev = PREV.matcher(html);
                url = prev.find() ? "https://t.me/s/" + movieChannel + "?before=" + prev.group(1) : null;
            }
            if (posts.isEmpty()) {
                Log.w(TAG, "no film posts parsed");
                return;
            }
            posts.sort((x, y) -> Integer.compare(y.id, x.id));   // newest first
            JSONArray metas = new JSONArray();
            Set<String> seen = new HashSet<>();
            DateTimeFormatter day = DateTimeFormatter.ofPattern("d. M.").withZone(ZoneId.systemDefault());
            for (MoviePost post : posts) {
                if (metas.length() >= MAX_SHOWS) break;
                String key = "m:" + norm(post.title) + ":" + post.year;
                if (!seen.add(key)) continue;   // the newest post of a film (an HDCam can be followed by a Web-DL)
                JSONObject m = resolveMovie(post, key);
                if (m == null) continue;
                String q = qualityLabel(post.quality);
                String info = post.year + (q.isEmpty() ? "" : " · " + q);
                String when = post.time > 0 ? day.format(Instant.ofEpochMilli(post.time)) : "";
                String note = q.equals("HDCam") || q.equals("HDTS")
                        ? "Kvalita: " + q + " – nahrávka z kina, obraz a zvuk sú horšie."
                        : q.isEmpty() ? "" : "Kvalita: " + q + ".";
                JSONObject out = new JSONObject()
                        .put("id", m.getString("id"))
                        .put("type", "movie")
                        .put("name", m.optString("name", post.title))
                        .put("poster", m.optString("poster", ""))
                        .put("posterShape", "poster")
                        .put("releaseInfo", info)
                        .put("description", "Nové" + (when.isEmpty() ? "" : " (" + when + ")")
                                + (note.isEmpty() ? "" : " · " + note)
                                + (m.optString("description").isEmpty() ? "" : "\n\n" + m.optString("description")));
                if (!m.optString("background").isEmpty()) out.put("background", m.optString("background"));
                if (!m.optString("logo").isEmpty()) out.put("logo", m.optString("logo"));
                metas.put(out);
            }
            String json = new JSONObject().put("metas", metas).toString();
            movieJson = json;
            movieBuiltAt = System.currentTimeMillis();
            write(movieFile, json);
            write(idsFile, ids.toString());
            Log.i(TAG, "film catalog: " + metas.length() + " films from " + posts.size() + " posts");
        } catch (Exception e) {
            Log.w(TAG, "film refresh: " + e);
            movieBuiltAt = System.currentTimeMillis() - REFRESH_MS + 5 * 60_000L;
        } finally {
            movieRefreshing = false;
        }
    }

    /**
     * The Cinemeta film for a post, cached by title and year: a search result with the same (or nearly the same) name
     * and the announced year, or one year off (festival year against release year). None: the film is left out.
     */
    private JSONObject resolveMovie(MoviePost post, String key) throws Exception {
        JSONObject cached = ids.optJSONObject(key);
        if (cached != null) {
            if (!cached.has("miss")) return cached;
            if (System.currentTimeMillis() - cached.optLong("miss") < 6 * 3600_000L) return null;
        }
        JSONArray found = new JSONObject(get(CINEMETA + "/catalog/movie/top/search="
                + URLEncoder.encode(post.title, "UTF-8").replace("+", "%20") + ".json")).optJSONArray("metas");
        String name = norm(post.title);
        JSONObject best = null;
        int bestDiff = 2;
        for (int i = 0; found != null && i < found.length(); i++) {
            JSONObject c = found.getJSONObject(i);
            if (!similar(name, norm(c.optString("name")))) continue;
            Matcher y = Pattern.compile("(\\d{4})").matcher(c.optString("releaseInfo") + " " + c.optString("year"));
            if (!y.find()) continue;
            int diff = Math.abs(Integer.parseInt(y.group(1)) - post.year);
            if (diff < bestDiff) {
                bestDiff = diff;
                best = new JSONObject().put("id", c.getString("id")).put("name", c.optString("name"))
                        .put("poster", c.optString("poster")).put("background", c.optString("background"))
                        .put("logo", c.optString("logo")).put("description", c.optString("description"));
                if (diff == 0) break;
            }
        }
        if (best != null) {
            try {
                JSONObject meta = new JSONObject(get(CINEMETA + "/meta/movie/" + best.getString("id") + ".json"))
                        .getJSONObject("meta");
                for (String f : new String[]{"name", "poster", "background", "logo", "description"}) {
                    if (!meta.optString(f).isEmpty()) best.put(f, meta.optString(f));
                }
            } catch (Exception e) {
                // the search result is enough
            }
        }
        ids.put(key, best != null ? best : new JSONObject().put("miss", System.currentTimeMillis()));
        if (best == null) Log.i(TAG, "no IMDb match for film '" + post.title + "' (" + post.year + ")");
        return best;
    }

    /**
     * The Cinemeta series for a post, cached by title. Among the search results whose name matches the title, the one
     * that has the announced episode with the latest release date wins (a remake and its original share a name).
     */
    private JSONObject resolve(Post post) throws Exception {
        String key = norm(post.title);
        JSONObject cached = ids.optJSONObject(key);
        if (cached != null) {
            if (!cached.has("miss")) return cached;
            if (System.currentTimeMillis() - cached.optLong("miss") < 24 * 3600_000L) return null;
        }
        JSONArray found = new JSONObject(get(CINEMETA + "/catalog/series/top/search="
                + URLEncoder.encode(post.title, "UTF-8").replace("+", "%20") + ".json")).optJSONArray("metas");
        JSONObject best = null;
        long bestDate = Long.MIN_VALUE;
        int episode;
        try {
            episode = Integer.parseInt(post.episodes.split("-")[0]);
        } catch (NumberFormatException e) {
            episode = 1;
        }
        int checked = 0;
        for (int i = 0; found != null && i < found.length() && checked < 8; i++) {
            JSONObject c = found.getJSONObject(i);
            if (!similar(key, norm(c.optString("name")))) continue;
            checked++;
            // Without the episode (or without Cinemeta details at all, common for brand-new shows) a candidate counts
            // from the first of January of its start year, so a new remake beats an old show of the same name.
            long date = Long.MIN_VALUE + 1;
            Matcher year = Pattern.compile("(\\d{4})").matcher(c.optString("releaseInfo"));
            if (year.find()) {
                date = java.time.LocalDate.of(Integer.parseInt(year.group(1)), 1, 1)
                        .atStartOfDay(java.time.ZoneOffset.UTC).toInstant().toEpochMilli();
            }
            JSONObject pick = new JSONObject().put("id", c.getString("id")).put("name", c.optString("name"))
                    .put("poster", c.optString("poster")).put("background", c.optString("background"))
                    .put("logo", c.optString("logo")).put("description", c.optString("description"));
            try {
                JSONObject meta = new JSONObject(get(CINEMETA + "/meta/series/" + c.getString("id") + ".json"))
                        .getJSONObject("meta");
                JSONArray videos = meta.optJSONArray("videos");
                for (int v = 0; videos != null && v < videos.length(); v++) {
                    JSONObject vid = videos.getJSONObject(v);
                    if (vid.optInt("season") == post.season && vid.optInt("episode") == episode) {
                        String rel = vid.optString("released");
                        date = rel.isEmpty() ? 0 : Instant.parse(rel).toEpochMilli();
                        break;
                    }
                }
                for (String f : new String[]{"name", "poster", "background", "logo", "description"}) {
                    if (!meta.optString(f).isEmpty()) pick.put(f, meta.optString(f));
                }
            } catch (Exception e) {
                Log.i(TAG, "no Cinemeta details for " + c.optString("id") + ", judged by its year");
            }
            if (date > bestDate) {
                bestDate = date;
                best = pick;
            }
        }
        ids.put(key, best != null ? best : new JSONObject().put("miss", System.currentTimeMillis()));
        if (best == null) Log.i(TAG, "no IMDb match for '" + post.title + "'");
        return best;
    }

    /**
     * Same title, or a typo or two apart ("Blad Runner 2099"). Not a title that merely starts the same ("Trinity" is not
     * "Trinity Seven"): a show left out is better than one that opens the wrong series.
     */
    static boolean similar(String a, String b) {
        if (a.isEmpty() || b.isEmpty()) return false;
        if (a.equals(b)) return true;
        int allowed = Math.min(a.length(), b.length()) >= 12 ? 2 : 1;
        return Math.abs(a.length() - b.length()) <= allowed && distance(a, b) <= allowed;
    }

    private static int distance(String a, String b) {
        int[] prev = new int[b.length() + 1], cur = new int[b.length() + 1];
        for (int j = 0; j <= b.length(); j++) prev[j] = j;
        for (int i = 1; i <= a.length(); i++) {
            cur[0] = i;
            for (int j = 1; j <= b.length(); j++) {
                cur[j] = Math.min(Math.min(cur[j - 1] + 1, prev[j] + 1),
                        prev[j - 1] + (a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1));
            }
            int[] t = prev;
            prev = cur;
            cur = t;
        }
        return prev[b.length()];
    }

    // ---------------------------------------------------------------- io

    private static String get(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        try {
            c.setConnectTimeout(10_000);
            c.setReadTimeout(15_000);
            c.setRequestProperty("User-Agent", UA);
            if (c.getResponseCode() != 200) throw new Exception("HTTP " + c.getResponseCode() + " " + url);
            try (InputStream in = c.getInputStream()) {
                return new String(readAll(in), StandardCharsets.UTF_8);
            }
        } finally {
            c.disconnect();
        }
    }

    private static byte[] readAll(InputStream in) throws Exception {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        return out.toByteArray();
    }

    private static String read(File f) throws Exception {
        return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
    }

    private static void write(File f, String s) {
        try {
            File tmp = new File(f.getPath() + ".tmp");
            Files.write(tmp.toPath(), s.getBytes(StandardCharsets.UTF_8));
            if (!tmp.renameTo(f)) Files.write(f.toPath(), s.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            Log.w(TAG, "write " + f + ": " + e);
        }
    }
}
