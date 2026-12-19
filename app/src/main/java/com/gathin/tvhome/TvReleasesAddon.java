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
 * Two more catalogs, "Dokumenty – filmy" and "Dokumenty – seriály" (config.xml docs_catalogs, 2026-12-03), pass
 * Cinemeta's popular documentaries through, page by page.
 *
 * Jellyfin (config.xml jellyfin_url, 2026-12-03): every library of the user's Jellyfin server becomes a catalog
 * "jf-<library id>" (movies as movie, shows as series, mixed libraries as both), newest first, 50 a page. Only items
 * with an IMDb id are listed, so a pick opens the normal Nuvio page, where Nuvio's own Jellyfin connection and the
 * add-ons offer streams. The API key is read from files/jellyfin_key.txt (written by the user, never committed).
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
    private final boolean docs;
    private final java.util.Map<String, String> docsCache = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.Map<String, Long> docsTime = new java.util.concurrent.ConcurrentHashMap<>();
    private static final long DOCS_MS = 6 * 3600_000L;
    private static final Pattern SKIP = Pattern.compile("skip=(\\d+)");
    private JSONObject ids;      // normalized title -> {id, name, poster, ...} or {miss: time}
    private final File skFile;   // IMDb id -> Slovak/Czech title, plot, rating and genres from TMDB
    private JSONObject sk;
    private final String jfUrl;
    private final File jfKeyFile;
    private volatile String jfUser;
    private volatile JSONArray jfViews;
    private volatile long jfViewsAt;
    private static final long JF_VIEWS_MS = 10 * 60_000L, JF_PAGE_MS = 10 * 60_000L;
    private static final int JF_PAGE = 50;
    private final File tmdbKeyFile;
    private final java.util.Map<String, String> digCache = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.Map<String, Long> digTime = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.Map<String, String> tmdbImdb = new java.util.concurrent.ConcurrentHashMap<>();
    private static final long DIG_MS = 3 * 3600_000L;
    private static final int DIG_DAYS = 60, TV_DAYS = 7;
    private LocalMedia local;
    private SosacBridge sosac;
    private SubMakerSk submaker;

    Context context() {
        return context;
    }

    static synchronized void start(Context c) {
        if (instance != null) return;
        instance = new TvReleasesAddon(c.getApplicationContext());
        instance.listen();
    }

    private TvReleasesAddon(Context c) {
        context = c;
        channel = c.getString(R.string.tvreleases_channel);
        movieChannel = c.getString(R.string.movreleases_channel);
        docs = c.getResources().getBoolean(R.bool.docs_catalogs);
        port = c.getResources().getInteger(R.integer.tvreleases_port);
        File dir = c.getExternalFilesDir(null) != null ? c.getExternalFilesDir(null) : c.getFilesDir();
        catalogFile = new File(dir, "tvreleases.json");
        idsFile = new File(dir, "tvreleases_ids.json");
        skFile = new File(dir, "tvreleases_sk.json");
        movieFile = new File(dir, "movreleases.json");
        String u = c.getString(R.string.jellyfin_url).trim();
        jfUrl = u.endsWith("/") ? u.substring(0, u.length() - 1) : u;
        jfKeyFile = new File(dir, "jellyfin_key.txt");
        tmdbKeyFile = new File(dir, "tmdb_key.txt");
        if (c.getResources().getBoolean(R.bool.local_media)) local = new LocalMedia(this, dir, port);
        sosac = new SosacBridge(this, dir);
        submaker = new SubMakerSk(c, dir);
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
            sk = skFile.isFile() ? new JSONObject(read(skFile)) : new JSONObject();
        } catch (Exception e) {
            ids = new JSONObject();
            sk = new JSONObject();
        }
        keepFresh();
    }

    /**
     * Both channel lists are refreshed every REFRESH_MS on their own (2026-12-07), not only when Nuvio asks: before,
     * a list went stale while nobody looked, and the first look still got the old one.
     */
    private void keepFresh() {
        Thread t = new Thread(() -> {
            while (true) {
                try {
                    Thread.sleep(60_000);
                    long now = System.currentTimeMillis();
                    if (now - builtAt > REFRESH_MS && !refreshing) refresh();
                    if (!movieChannel.isEmpty() && now - movieBuiltAt > REFRESH_MS && !movieRefreshing) refreshMovies();
                } catch (InterruptedException e) {
                    return;
                } catch (Throwable e) {
                    Log.w(TAG, "keepFresh: " + e);
                }
            }
        }, "tvr-keepfresh");
        t.setDaemon(true);
        t.start();
    }

    // ---------------------------------------------------------------- HTTP

    /** Host header of the request being served, so stream URLs point back the way the client came (LAN or loopback). */
    static final ThreadLocal<String> REQ_HOST = new ThreadLocal<>();

    private void listen() {
        Thread t = new Thread(() -> {
            while (true) {
                // All interfaces: the Zidoo in the bedroom uses this add-on too, over the LAN (http://<streamer-ip>:PORT).
                try (ServerSocket server = new ServerSocket(port, 16, InetAddress.getByName("0.0.0.0"))) {
                    Log.i(TAG, "listening on 0.0.0.0:" + port);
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
            String range = null;
            while ((line = in.readLine()) != null && !line.isEmpty()) {
                if (line.regionMatches(true, 0, "Range:", 0, 6)) range = line.substring(6).trim();
                else if (line.regionMatches(true, 0, "Host:", 0, 5)) REQ_HOST.set(line.substring(5).trim());
            }
            String path = req.length > 1 ? req[1] : "/";
            int q = path.indexOf('?');
            if (q >= 0) path = path.substring(0, q);
            if (path.contains("/jf")) Log.i(TAG, "request " + path);
            int code = 200;
            String body;
            String ctype = "application/json; charset=utf-8";
            if (local != null && path.startsWith("/file/")) {
                local.serveFile(sock.getOutputStream(), req[0], path, range);
                return;
            }
            String dpath = java.net.URLDecoder.decode(path, "UTF-8");
            String[] sm = null;
            if (submaker != null && (path.equals(SubMakerSk.PREFIX) || path.startsWith(SubMakerSk.PREFIX + "/"))) {
                try {
                    sm = submaker.serve(req[1]);
                } catch (Exception e) {
                    Log.w(TAG, "submaker: " + e.getClass().getSimpleName());
                }
            }
            if (sm != null) {
                ctype = sm[0];
                body = sm[1];
            } else if (path.startsWith(SubMakerSk.PREFIX + "/")) {
                code = 404;
                body = "{\"err\":\"submaker\"}";
            } else if (path.equals("/") || path.equals("/manifest.json")) {
                body = manifest();
            } else if (path.startsWith("/catalog/series/tvreleases")) {
                // Nuvio pages with /skip=N: everything fits on the first page.
                body = path.contains("skip=") && !path.contains("skip=0") ? "{\"metas\":[]}" : catalog();
            } else if (!movieChannel.isEmpty() && path.startsWith("/catalog/movie/movreleases")) {
                body = path.contains("skip=") && !path.contains("skip=0") ? "{\"metas\":[]}" : movieCatalog();
            } else if (path.startsWith("/catalog/movie/digital")) {
                Matcher sk = SKIP.matcher(path);
                body = digital("movie", sk.find() ? Integer.parseInt(sk.group(1)) : 0);
            } else if (path.startsWith("/catalog/series/digital")) {
                Matcher sk = SKIP.matcher(path);
                body = digital("series", sk.find() ? Integer.parseInt(sk.group(1)) : 0);
            } else if (docs && (path.startsWith("/catalog/movie/docs") || path.startsWith("/catalog/series/docs"))) {
                Matcher sk = SKIP.matcher(path);
                body = docs(path.startsWith("/catalog/movie/") ? "movie" : "series", sk.find() ? sk.group(1) : "0");
            } else if (path.startsWith("/catalog/movie/jfsearch") || path.startsWith("/catalog/series/jfsearch")) {
                Matcher se = JF_SEARCH.matcher(path);
                Matcher sk = SKIP.matcher(path);
                String term = se.find() ? java.net.URLDecoder.decode(se.group(1), "UTF-8").trim() : "";
                body = term.isEmpty() ? "{\"metas\":[]}" : jellyfin(path.startsWith("/catalog/movie/") ? "movie" : "series",
                        null, sk.find() ? Integer.parseInt(sk.group(1)) : 0, term);
            } else if (path.startsWith("/catalog/movie/jf-") || path.startsWith("/catalog/series/jf-")) {
                Matcher jm = JF_PATH.matcher(path);
                Matcher sk = SKIP.matcher(path);
                Matcher se = JF_SEARCH.matcher(path);
                String term = se.find() ? java.net.URLDecoder.decode(se.group(1), "UTF-8").trim() : "";
                if (jm.find()) {
                    // A filter set from the remote (blue button on the library's tab) narrows the library's own row.
                    if (term.isEmpty()) term = filterFor(jm.group(2));
                    body = jellyfin(jm.group(1), jm.group(2), sk.find() ? Integer.parseInt(sk.group(1)) : 0, term);
                } else {
                    body = "{\"metas\":[]}";
                }
            } else if (dpath.startsWith("/catalog/movie/sosac-") || dpath.startsWith("/catalog/series/sosac-")) {
                body = sosac.catalog(dpath);
            } else if (local != null && (path.startsWith("/catalog/movie/local") || path.startsWith("/catalog/series/local"))) {
                Matcher sk = SKIP.matcher(path);
                body = local.catalog(path.startsWith("/catalog/movie/") ? "movie" : "series", sk.find() ? Integer.parseInt(sk.group(1)) : 0);
            } else if (local != null && dpath.startsWith("/meta/movie/localfile:")) {
                body = local.meta(dpath.substring("/meta/movie/".length()).replaceFirst("\\.json$", ""));
            } else if (dpath.startsWith("/stream/movie/") || dpath.startsWith("/stream/series/")) {
                String type = dpath.startsWith("/stream/movie/") ? "movie" : "series";
                String sid = dpath.substring(("/stream/" + type + "/").length()).replaceFirst("\\.json$", "");
                JSONObject r = local != null ? new JSONObject(local.streams(type, sid))
                        : new JSONObject().put("streams", new JSONArray());
                sosac.streams(type, sid, r.getJSONArray("streams"));
                body = r.toString();
            } else if (path.startsWith("/jffilter/")) {
                // /jffilter/<library id>/<words>: a test hook for the filter the blue button sets.
                Matcher v = Pattern.compile("^/jffilter/([0-9a-fA-F]+)/?(.*)$").matcher(path);
                if (v.find()) setFilter(v.group(1), java.net.URLDecoder.decode(v.group(2), "UTF-8"));
                body = "{\"ok\":true}";
            } else {
                code = 404;
                body = "{\"err\":\"not found\"}";
            }
            byte[] b = body.getBytes(StandardCharsets.UTF_8);
            OutputStream out = sock.getOutputStream();
            out.write(("HTTP/1.1 " + code + (code == 200 ? " OK" : " Not Found") + "\r\n"
                    + "Content-Type: " + ctype + "\r\n"
                    + "Access-Control-Allow-Origin: *\r\n"
                    + "Access-Control-Allow-Headers: *\r\n"
                    + (path.startsWith("/stream/") || path.startsWith(SubMakerSk.PREFIX) || path.contains("/local") || path.contains("releases")
                            ? "Cache-Control: no-cache\r\n" : "Cache-Control: max-age=600\r\n")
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
        if (docs) {
            JSONArray skip = new JSONArray().put(new JSONObject().put("name", "skip").put("isRequired", false));
            cats.put(new JSONObject().put("type", "movie").put("id", "docs").put("name", "Dokumenty – filmy")
                    .put("extra", skip));
            cats.put(new JSONObject().put("type", "series").put("id", "docs").put("name", "Dokumenty – seriály")
                    .put("extra", new JSONArray(skip.toString())));
            if (!types.toString().contains("movie")) types.put("movie");
            about += ", populárne dokumenty";
        }
        if (!tmdbKey().isEmpty()) {
            cats.put(new JSONObject().put("type", "movie").put("id", "digital").put("name", "Nové filmy – digitálne")
                    .put("extra", new JSONArray().put(new JSONObject().put("name", "skip").put("isRequired", false))));
            cats.put(new JSONObject().put("type", "series").put("id", "digital").put("name", "Nové epizódy – seriály")
                    .put("extra", new JSONArray().put(new JSONObject().put("name", "skip").put("isRequired", false))));
            if (!types.toString().contains("movie")) types.put("movie");
            about += ", filmy nedávno vydané digitálne a seriály s novou epizódou (TMDB)";
        }
        if (local != null) {
            cats.put(new JSONObject().put("type", "movie").put("id", "local").put("name", "Môj disk – filmy")
                    .put("extra", new JSONArray().put(new JSONObject().put("name", "skip").put("isRequired", false))));
            cats.put(new JSONObject().put("type", "series").put("id", "local").put("name", "Môj disk – seriály")
                    .put("extra", new JSONArray().put(new JSONObject().put("name", "skip").put("isRequired", false))));
            if (!types.toString().contains("movie")) types.put("movie");
            about += ", filmy a seriály z diskov pripojených k Streameru";
        }
        if (sosac != null) sosac.addCatalogs(cats);
        JSONArray views = jellyfinViews();
        for (int i = 0; views != null && i < views.length(); i++) {
            JSONObject v = views.getJSONObject(i);
            String ct = v.optString("CollectionType", "");
            String name = v.optString("Name", "Jellyfin");
            if (ct.equals("music") || ct.equals("musicvideos") || ct.equals("livetv") || ct.equals("playlists")
                    || ct.equals("books") || ct.equals("photos") || ct.equals("boxsets")) continue;
            boolean movie = !ct.equals("tvshows"), series = !ct.equals("movies");
            JSONArray skip = new JSONArray().put(new JSONObject().put("name", "skip").put("isRequired", false));
            if (movie) cats.put(new JSONObject().put("type", "movie").put("id", "jf-" + v.getString("Id"))
                    .put("name", series ? name + " – filmy" : name).put("extra", skip));
            if (series) cats.put(new JSONObject().put("type", "series").put("id", "jf-" + v.getString("Id"))
                    .put("name", movie ? name + " – seriály" : name).put("extra", new JSONArray(skip.toString())));
            if (!types.toString().contains("movie")) types.put("movie");
        }
        if (views != null && views.length() > 0) {
            about += ", knižnice Jellyfinu";
            // Search-only catalogs over the whole server: Nuvio's search screen (the magnifier) asks only catalogs
            // whose search extra is required, and they never show up as rows on Home.
            for (String t : new String[]{"movie", "series"}) {
                cats.put(new JSONObject().put("type", t).put("id", "jfsearch")
                        .put("name", "movie".equals(t) ? "Jellyfin – filmy" : "Jellyfin – seriály")
                        .put("extra", new JSONArray()
                                .put(new JSONObject().put("name", "search").put("isRequired", true))
                                .put(new JSONObject().put("name", "skip").put("isRequired", false))));
            }
        }
        return new JSONObject()
                .put("id", "sk.filip.tvreleases")
                .put("version", "1.8.0")
                .put("name", "HDD Smikalo")
                .put("description", about + ". Klik otvorí seriál alebo film; prehráva sa z tvojich ostatných doplnkov.")
                .put("resources", local == null ? new JSONArray().put("catalog") : new JSONArray().put("catalog")
                        .put(new JSONObject().put("name", "stream").put("types", new JSONArray().put("movie").put("series"))
                                .put("idPrefixes", new JSONArray().put("tt").put("localfile:")))
                        .put(new JSONObject().put("name", "meta").put("types", new JSONArray().put("movie"))
                                .put("idPrefixes", new JSONArray().put("localfile:"))))
                .put("types", types)
                .put("idPrefixes", local == null ? new JSONArray().put("tt") : new JSONArray().put("tt").put("localfile:"))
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
            // Wait a little for the new list, so Nuvio's home screen shows it now and not on its next visit.
            Thread t = new Thread(this::refresh, "tvr-refresh");
            t.setDaemon(true);
            t.start();
            try {
                t.join(10_000);
            } catch (InterruptedException ignored) {
                // the old list then
            }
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
            try {
                t.join(10_000);
            } catch (InterruptedException ignored) {
                // the old list then
            }
        }
        return movieJson != null ? movieJson : "{\"metas\":[]}";
    }

    /** Cinemeta's popular documentaries of a type, one page of 50 from skip; cached for DOCS_MS. */
    private String docs(String type, String skip) {
        String key = type + ":" + skip;
        Long at = docsTime.get(key);
        if (at != null && System.currentTimeMillis() - at < DOCS_MS) return docsCache.get(key);
        try {
            String json = get(CINEMETA + "/catalog/" + type + "/top/genre=Documentary"
                    + ("0".equals(skip) ? "" : "&skip=" + skip) + ".json");
            JSONArray in = new JSONObject(json).optJSONArray("metas");
            JSONArray out = new JSONArray();
            for (int i = 0; in != null && i < in.length(); i++) {
                JSONObject m = in.getJSONObject(i);
                String id = m.optString("id", m.optString("imdb_id"));
                if (!id.startsWith("tt")) continue;
                JSONObject o = new JSONObject().put("id", id).put("type", type)
                        .put("name", m.optString("name")).put("poster", m.optString("poster"))
                        .put("posterShape", "poster").put("releaseInfo", m.optString("releaseInfo"))
                        .put("description", m.optString("description"));
                if (!m.optString("background").isEmpty()) o.put("background", m.optString("background"));
                if (!m.optString("logo").isEmpty()) o.put("logo", m.optString("logo"));
                out.put(o);
            }
            String body = new JSONObject().put("metas", out).toString();
            docsCache.put(key, body);
            docsTime.put(key, System.currentTimeMillis());
            return body;
        } catch (Exception e) {
            Log.w(TAG, "docs " + key + ": " + e);
            String old = docsCache.get(key);
            return old != null ? old : "{\"metas\":[]}";
        }
    }

    // ---------------------------------------------------------------- TMDB digital releases

    /** files/tmdb_key.txt: a TMDB v3 API key (32 hex) or a v4 read access token (starts with eyJ). */
    String tmdbKey() {
        try {
            if (!tmdbKeyFile.isFile()) return "";
            // Pick out the key itself, in case more text got pasted into the file around it.
            Matcher m = Pattern.compile("eyJ[A-Za-z0-9._-]{40,}|\\b[0-9a-fA-F]{32}\\b").matcher(read(tmdbKeyFile));
            return m.find() ? m.group() : "";
        } catch (Exception e) {
            return "";
        }
    }

    String tmdb(String path) throws Exception {
        String key = tmdbKey();
        boolean bearer = key.startsWith("eyJ");
        String url = "https://api.themoviedb.org/3" + path + (bearer ? "" : (path.contains("?") ? "&" : "?") + "api_key=" + key);
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        try {
            c.setConnectTimeout(10_000);
            c.setReadTimeout(15_000);
            c.setRequestProperty("User-Agent", UA);
            c.setRequestProperty("Accept", "application/json");
            if (bearer) c.setRequestProperty("Authorization", "Bearer " + key);
            if (c.getResponseCode() != 200) throw new Exception("TMDB HTTP " + c.getResponseCode() + " " + path);
            try (InputStream in = c.getInputStream()) {
                return new String(readAll(in), StandardCharsets.UTF_8);
            }
        } finally {
            c.disconnect();
        }
    }

    /**
     * Movies whose US digital release (TMDB release type 4) fell in the last DIG_DAYS days, most popular first.
     * TMDB ids are mapped to IMDb ids (external_ids, cached) so Nuvio opens them like any Cinemeta title.
     */
    private String digital(String type, int skip) {
        int page = skip / 20 + 1;
        boolean tv = type.equals("series");
        String key = type + page;
        Long at = digTime.get(key);
        if (at != null && System.currentTimeMillis() - at < DIG_MS) return digCache.get(key);
        try {
            java.text.SimpleDateFormat df = new java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US);
            long now = System.currentTimeMillis();
            String to = df.format(new java.util.Date(now));
            String from = df.format(new java.util.Date(now - (tv ? TV_DAYS : DIG_DAYS) * 86_400_000L));
            // Series: shows with an episode aired in the last TV_DAYS days; talk, news, reality and soaps left out.
            JSONArray in = new JSONObject(tmdb(tv
                    ? "/discover/tv?language=cs-CZ&air_date.gte=" + from + "&air_date.lte=" + to
                      + "&without_genres=10762,10763,10764,10766,10767&sort_by=popularity.desc&vote_count.gte=100"
                      + "&watch_region=US&with_watch_monetization_types=flatrate"
                      + "&first_air_date.gte=" + df.format(new java.util.Date(now - 8L * 365 * 86_400_000L))
                      + "&include_adult=false&page=" + page
                    : "/discover/movie?language=cs-CZ&region=US&with_release_type=4"
                      + "&release_date.gte=" + from + "&release_date.lte=" + to
                      + "&sort_by=popularity.desc&vote_count.gte=5&include_adult=false&page=" + page))
                    .optJSONArray("results");
            int n = in == null ? 0 : in.length();
            String[] imdb = new String[n];
            Thread[] th = new Thread[n];
            for (int i = 0; i < n; i++) {
                final int k = i;
                final int id = in.getJSONObject(i).getInt("id");
                th[i] = new Thread(() -> {
                    try {
                        String ck = (tv ? "tv" : "m") + id;
                        String cached = tmdbImdb.get(ck);
                        if (cached == null) {
                            cached = new JSONObject(tmdb((tv ? "/tv/" : "/movie/") + id + "/external_ids"))
                                    .optString("imdb_id", "");
                            if (cached.equals("null")) cached = "";
                            tmdbImdb.put(ck, cached);
                        }
                        imdb[k] = cached;
                    } catch (Exception e) {
                        imdb[k] = "";
                    }
                });
                th[i].start();
            }
            for (Thread t : th) t.join(20_000);
            JSONArray out = new JSONArray();
            for (int i = 0; i < n; i++) {
                if (imdb[i] == null || !imdb[i].startsWith("tt")) continue;
                JSONObject m = in.getJSONObject(i);
                String date = m.optString(tv ? "first_air_date" : "release_date", "");
                JSONObject o = new JSONObject().put("id", imdb[i]).put("type", type)
                        .put("name", m.optString(tv ? "name" : "title")).put("posterShape", "poster")
                        .put("releaseInfo", date.length() >= 4 ? date.substring(0, 4) : "")
                        .put("description", m.optString("overview"));
                if (!m.optString("poster_path").isEmpty() && !m.isNull("poster_path"))
                    o.put("poster", "https://image.tmdb.org/t/p/w500" + m.getString("poster_path"));
                if (!m.optString("backdrop_path").isEmpty() && !m.isNull("backdrop_path"))
                    o.put("background", "https://image.tmdb.org/t/p/w1280" + m.getString("backdrop_path"));
                out.put(o);
            }
            String body = new JSONObject().put("metas", out).toString();
            digCache.put(key, body);
            digTime.put(key, System.currentTimeMillis());
            return body;
        } catch (Exception e) {
            Log.w(TAG, "digital " + key + ": " + e);
            String old = digCache.get(key);
            return old != null ? old : "{\"metas\":[]}";
        }
    }

    // ---------------------------------------------------------------- Jellyfin

    private static final Pattern JF_SEARCH = Pattern.compile("search=([^/&]+?)(?:\\.json|&|/|$)");
    private static final Pattern JF_PATH = Pattern.compile("^/catalog/(movie|series)/jf-([0-9a-fA-F]+)");
    private final java.util.Map<String, String> jfCache = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.Map<String, Long> jfTime = new java.util.concurrent.ConcurrentHashMap<>();

    private volatile String jfToken;
    private static final String JF_CLIENT = "MediaBrowser Client=\"TV Releases\", Device=\"Streamer\", "
            + "DeviceId=\"tvhome-tvreleases\", Version=\"1.3.0\"";

    /**
     * files/jellyfin_key.txt holds either one line, an API key or access token, or two lines, user name and password.
     * With a name and password the add-on signs in once (AuthenticateByName) and keeps the session token in memory.
     */
    private String jfKey() {
        if (jfToken != null) return jfToken;
        try {
            if (!jfKeyFile.isFile()) return "";
            String[] lines = read(jfKeyFile).trim().split("\\r?\\n");
            if (lines.length < 2) return jfToken = lines[0].trim();
            HttpURLConnection c = (HttpURLConnection) new URL(jfUrl + "/Users/AuthenticateByName").openConnection();
            try {
                c.setConnectTimeout(8_000);
                c.setReadTimeout(15_000);
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/json");
                c.setRequestProperty("Authorization", JF_CLIENT);
                byte[] b = new JSONObject().put("Username", lines[0].trim()).put("Pw", lines[1].trim())
                        .toString().getBytes(StandardCharsets.UTF_8);
                c.getOutputStream().write(b);
                if (c.getResponseCode() != 200) throw new Exception("sign-in HTTP " + c.getResponseCode());
                try (InputStream in = c.getInputStream()) {
                    JSONObject r = new JSONObject(new String(readAll(in), StandardCharsets.UTF_8));
                    jfUser = r.getJSONObject("User").getString("Id");
                    return jfToken = r.getString("AccessToken");
                }
            } finally {
                c.disconnect();
            }
        } catch (Exception e) {
            Log.w(TAG, "jellyfin key: " + e);
            return "";
        }
    }

    private String jfGet(String path) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(jfUrl + path).openConnection();
        try {
            c.setConnectTimeout(8_000);
            c.setReadTimeout(15_000);
            c.setRequestProperty("User-Agent", UA);
            // Jellyfin 10.11+ refuses the legacy X-Emby-* headers.
            c.setRequestProperty("Authorization", JF_CLIENT + ", Token=\"" + jfKey() + "\"");
            int code = c.getResponseCode();
            if (code == 401 || code == 403) {
                // Signed out, or the cached user is not the one this token belongs to: sign in and look the user up again.
                jfToken = null;
                jfUser = null;
            }
            if (code != 200) throw new Exception("HTTP " + code + " " + path);
            try (InputStream in = c.getInputStream()) {
                return new String(readAll(in), StandardCharsets.UTF_8);
            }
        } finally {
            c.disconnect();
        }
    }

    /** The user the key acts for: the first enabled administrator, else the first enabled user. */
    private String jellyfinUser() throws Exception {
        if (jfUser != null) return jfUser;
        // A name+password sign-in sets jfUser itself. Without a token (sign-in failed, server unreachable) stop
        // here: the user list below would hand back someone else's id, and every request would then fail with 403.
        if (jfKey().isEmpty()) throw new Exception("Jellyfin: not signed in");
        if (jfUser != null) return jfUser;
        try {
            // A user's own token: /Users/Me answers; an API key has no user and needs the list.
            jfUser = new JSONObject(jfGet("/Users/Me")).getString("Id");
            return jfUser;
        } catch (Exception ignored) {
        }
        JSONArray users = new JSONArray(jfGet("/Users"));
        String first = null;
        for (int i = 0; i < users.length(); i++) {
            JSONObject u = users.getJSONObject(i);
            JSONObject p = u.optJSONObject("Policy");
            if (p != null && p.optBoolean("IsDisabled")) continue;
            if (first == null) first = u.getString("Id");
            if (p != null && p.optBoolean("IsAdministrator")) {
                first = u.getString("Id");
                break;
            }
        }
        if (first == null) throw new Exception("no Jellyfin user");
        jfUser = first;
        return first;
    }

    /** The libraries, cached for JF_VIEWS_MS; null when Jellyfin is off, has no key or cannot be reached. */
    private JSONArray jellyfinViews() {
        if (jfUrl.isEmpty() || jfKey().isEmpty()) return null;
        if (jfViews != null && System.currentTimeMillis() - jfViewsAt < JF_VIEWS_MS) return jfViews;
        try {
            JSONObject r = new JSONObject(jfGet("/UserViews?UserId=" + jellyfinUser()));
            jfViews = r.optJSONArray("Items");
            jfViewsAt = System.currentTimeMillis();
        } catch (Exception e) {
            Log.w(TAG, "jellyfin views: " + e);
        }
        return jfViews;
    }

    /** One page of a library: items with an IMDb id, newest added first, or those matching a search term. */
    /** Library id -> search words typed for that library's tab; each expires after JF_FILTER_MS. */
    private static final java.util.Map<String, String> jfFilter = new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.Map<String, Long> jfFilterAt = new java.util.concurrent.ConcurrentHashMap<>();
    private static final long JF_FILTER_MS = 30 * 60_000L;

    static void setFilter(String view, String words) {
        words = words == null ? "" : words.trim();
        if (words.isEmpty()) {
            jfFilter.remove(view);
            jfFilterAt.remove(view);
        } else {
            jfFilter.put(view, words);
            jfFilterAt.put(view, System.currentTimeMillis());
        }
    }

    static String filterFor(String view) {
        Long at = jfFilterAt.get(view);
        if (at == null || System.currentTimeMillis() - at > JF_FILTER_MS) {
            jfFilter.remove(view);
            return "";
        }
        String w = jfFilter.get(view);
        return w == null ? "" : w;
    }

    private String jellyfin(String type, String view, int skip, String term) {
        String key = type + ":" + view + ":" + skip + ":" + term.toLowerCase(Locale.ROOT);
        Long at = jfTime.get(key);
        if (at != null && System.currentTimeMillis() - at < JF_PAGE_MS) return jfCache.get(key);
        try {
            String json = jfGet("/Items?UserId=" + jellyfinUser() + "&" + (view == null ? "" : "ParentId=" + view + "&")
                    + "Recursive=true&IncludeItemTypes=" + ("movie".equals(type) ? "Movie" : "Series")
                    + (term.isEmpty() ? "&SortBy=DateCreated,SortName&SortOrder=Descending"
                            : "&SearchTerm=" + URLEncoder.encode(term, "UTF-8") + "&SortBy=SortName&SortOrder=Ascending")
                    + "&StartIndex=" + skip + "&Limit=" + JF_PAGE
                    + "&Fields=ProviderIds,Overview,Genres&EnableImageTypes=Primary,Backdrop&ImageTypeLimit=1");
            JSONArray in = new JSONObject(json).optJSONArray("Items");
            JSONArray out = new JSONArray();
            int noId = 0;
            for (int i = 0; in != null && i < in.length(); i++) {
                JSONObject m = in.getJSONObject(i);
                JSONObject pids = m.optJSONObject("ProviderIds");
                String imdb = pids == null ? "" : pids.optString("Imdb", pids.optString("IMDB", ""));
                if (!imdb.startsWith("tt")) {
                    noId++;
                    continue;
                }
                String id = m.getString("Id");
                JSONObject o = new JSONObject().put("id", imdb).put("type", type)
                        .put("name", m.optString("Name")).put("posterShape", "poster")
                        .put("poster", jfUrl + "/Items/" + id + "/Images/Primary?maxHeight=450&quality=85")
                        .put("description", m.optString("Overview"));
                if (m.has("ProductionYear")) o.put("releaseInfo", String.valueOf(m.optInt("ProductionYear")));
                JSONArray bd = m.optJSONArray("BackdropImageTags");
                if (bd != null && bd.length() > 0)
                    o.put("background", jfUrl + "/Items/" + id + "/Images/Backdrop?maxWidth=1280&quality=80");
                JSONArray g = m.optJSONArray("Genres");
                if (g != null) o.put("genres", g);
                out.put(o);
            }
            if (noId > 0) Log.i(TAG, "jellyfin " + key + ": " + noId + " items without an IMDb id skipped");
            String body = new JSONObject().put("metas", out).toString();
            jfCache.put(key, body);
            jfTime.put(key, System.currentTimeMillis());
            return body;
        } catch (Exception e) {
            Log.w(TAG, "jellyfin " + key + ": " + e);
            String old = jfCache.get(key);
            return old != null ? old : "{\"metas\":[]}";
        }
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

    // ---------------------------------------------------------------- Slovak / Czech details (TMDB)

    private static final long SK_FULL_MS = 14L * 24 * 3600_000L;    // ratings move slowly
    private static final long SK_EMPTY_MS = 2L * 24 * 3600_000L;    // a new title gets its translation later
    private static final java.util.Map<Integer, String> GENRES = new java.util.HashMap<>();
    static {
        Object[] g = {28, "Akčný", 12, "Dobrodružný", 16, "Animovaný", 35, "Komédia", 80, "Krimi", 99, "Dokumentárny",
                18, "Dráma", 10751, "Rodinný", 14, "Fantasy", 36, "Historický", 27, "Horor", 10402, "Hudobný",
                9648, "Mysteriózny", 10749, "Romantický", 878, "Sci-fi", 10770, "TV film", 53, "Thriller",
                10752, "Vojnový", 37, "Western", 10759, "Akčný a dobrodružný", 10762, "Pre deti", 10763, "Spravodajský",
                10764, "Reality", 10765, "Sci-fi a fantasy", 10766, "Telenovela", 10767, "Talk show",
                10768, "Vojnový a politický"};
        for (int i = 0; i < g.length; i += 2) GENRES.put((Integer) g[i], (String) g[i + 1]);
    }

    /**
     * The catalog text of a title: its Slovak (or Czech) name, the TMDB rating and genres, the "new" line, then the plot
     * in Slovak, Czech when TMDB has no Slovak one, else Cinemeta's English one. Looked up by IMDb id, cached in skFile.
     */
    private String local(JSONObject m, boolean tv, String news) {
        String plot = m.optString("description");
        String head = "";
        try {
            JSONObject d = skDetails(m.getString("id"), tv);
            if (d != null) {
                List<String> parts = new ArrayList<>();
                String title = d.optString("title");
                // TMDB gives the original title when it has no Slovak one: show only a real translation.
                if (!title.isEmpty() && !norm(title).equals(norm(m.optString("name")))
                        && !norm(title).equals(norm(d.optString("original")))) parts.add(title);
                if (d.optInt("votes") >= 5 && d.optDouble("rating") > 0) {
                    parts.add("★ " + String.format(Locale.forLanguageTag("sk"), "%.1f", d.optDouble("rating")) + " (TMDB)");
                }
                if (!d.optString("genres").isEmpty()) parts.add(d.optString("genres"));
                head = String.join(" · ", parts);
                if (!d.optString("plot").isEmpty()) plot = d.optString("plot");
            }
        } catch (Exception e) {
            Log.w(TAG, "sk " + m.optString("id") + ": " + e.getClass().getSimpleName());
        }
        return (head.isEmpty() ? "" : head + "\n") + news + (plot.isEmpty() ? "" : "\n\n" + plot);
    }

    private JSONObject skDetails(String imdb, boolean tv) throws Exception {
        if (!imdb.startsWith("tt") || tmdbKey().isEmpty()) return null;
        JSONObject c = sk.optJSONObject(imdb);
        long now = System.currentTimeMillis();
        if (c != null && (c.has("original") || !c.has("title"))
                && now - c.optLong("at") < (c.optString("plot").isEmpty() ? SK_EMPTY_MS : SK_FULL_MS)) return c;
        JSONObject f = new JSONObject(tmdb("/find/" + imdb + "?external_source=imdb_id&language=sk-SK"));
        JSONArray r = f.optJSONArray(tv ? "tv_results" : "movie_results");
        if (r == null || r.length() == 0) r = f.optJSONArray(tv ? "movie_results" : "tv_results");
        if (r == null || r.length() == 0) {
            JSONObject miss = new JSONObject().put("at", now);
            sk.put(imdb, miss);
            return miss;
        }
        JSONObject t = r.getJSONObject(0);
        boolean isTv = t.has("name") && !t.has("title");
        String plot = t.optString("overview").trim();
        if (plot.isEmpty()) {
            JSONObject cs = new JSONObject(tmdb("/" + (isTv ? "tv/" : "movie/") + t.getInt("id") + "?language=cs-CZ"));
            plot = cs.optString("overview").trim();
        }
        List<String> genres = new ArrayList<>();
        JSONArray g = t.optJSONArray("genre_ids");
        for (int i = 0; g != null && i < g.length() && genres.size() < 3; i++) {
            String name = GENRES.get(g.optInt(i));
            if (name != null) genres.add(name);
        }
        JSONObject d = new JSONObject().put("at", now)
                .put("title", t.optString(isTv ? "name" : "title").trim())
                .put("original", t.optString(isTv ? "original_name" : "original_title").trim())
                .put("plot", plot)
                .put("rating", t.optDouble("vote_average", 0))
                .put("votes", t.optInt("vote_count"))
                .put("genres", String.join(", ", genres));
        sk.put(imdb, d);
        return d;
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
                        .put("description", local(m, true, "Nové: " + ep + (when.isEmpty() ? "" : " (" + when + ")")));
                if (!m.optString("background").isEmpty()) out.put("background", m.optString("background"));
                if (!m.optString("logo").isEmpty()) out.put("logo", m.optString("logo"));
                metas.put(out);
            }
            String json = new JSONObject().put("metas", metas).toString();
            write(skFile, sk.toString());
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
                        .put("description", local(m, false, "Nové" + (when.isEmpty() ? "" : " (" + when + ")")
                                + (note.isEmpty() ? "" : " · " + note)));
                if (!m.optString("background").isEmpty()) out.put("background", m.optString("background"));
                if (!m.optString("logo").isEmpty()) out.put("logo", m.optString("logo"));
                metas.put(out);
            }
            String json = new JSONObject().put("metas", metas).toString();
            write(skFile, sk.toString());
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

    static String get(String url) throws Exception {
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

    static String read(File f) throws Exception {
        return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
    }

    static void write(File f, String s) {
        try {
            File tmp = new File(f.getPath() + ".tmp");
            Files.write(tmp.toPath(), s.getBytes(StandardCharsets.UTF_8));
            if (!tmp.renameTo(f)) Files.write(f.toPath(), s.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            Log.w(TAG, "write " + f + ": " + e);
        }
    }
}
