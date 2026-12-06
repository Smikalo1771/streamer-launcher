package com.gathin.tvhome;

import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Sosáč streams on every film and episode page in Nuvio (2026-12-06).
 *
 * The SosacTV2 add-on only knows its own ids ("sosac2_36309:movies"), so Nuvio, which asks every add-on by IMDb id
 * ("tt12042730"), always gets an empty list from it. This looks the IMDb title up in Sosáč's own search (by its
 * original name, then its Czech name from TMDB), keeps the entries with the same name and year, and returns their
 * streams, labelled with Sosáč's language tag ("CZ", "EN + CZ titulky"). For an episode it finds the show's episode
 * in Sosáč's episode list first.
 *
 * The user's Sosáč add-on address (with its userId) is read from files/sosac_url.txt on the TV, never committed.
 */
final class SosacBridge {

    private static final String TAG = "SosacBridge";
    private static final String CINEMETA = "https://v3-cinemeta.strem.io";
    /** "Spasitel - (Project Hail Mary) - EN, EN + CZ titulky, CZ - (2026)" or "Stranger Things - CZ - (2016)". */
    private static final Pattern NAME = Pattern.compile("^(.*?)(?: - \\((.+?)\\))?(?: - (.+?))? - \\((\\d{4})\\)\\s*$");

    private final TvReleasesAddon addon;
    private final File urlFile, cacheFile;
    private JSONObject cache;                         // "movie|tt123" -> ["sosac2_1:movies", ...] (+ "at")

    SosacBridge(TvReleasesAddon addon, File dir) {
        this.addon = addon;
        urlFile = new File(dir, "sosac_url.txt");
        cacheFile = new File(dir, "sosac_ids.json");
        try {
            cache = cacheFile.isFile() ? new JSONObject(TvReleasesAddon.read(cacheFile)) : new JSONObject();
        } catch (Exception e) {
            cache = new JSONObject();
        }
    }

    /** The add-on's base and its query: "https://stremio.sosac.tv/cs", "?userId=…"; null when not set up. */
    private String[] base() {
        try {
            if (!urlFile.isFile()) return null;
            String u = TvReleasesAddon.read(urlFile).trim().replace("/manifest.json", "");
            int q = u.indexOf('?');
            String b = q < 0 ? u : u.substring(0, q), query = q < 0 ? "" : u.substring(q);
            while (b.endsWith("/")) b = b.substring(0, b.length() - 1);
            return b.startsWith("http") ? new String[]{b, query} : null;
        } catch (Exception e) {
            return null;
        }
    }

    boolean enabled() {
        return base() != null;
    }

    /** Streams for "tt123" (film) or "tt123:1:2" (episode), added to out. */
    void streams(String type, String id, JSONArray out) {
        String[] b = base();
        if (b == null || !id.startsWith("tt")) return;
        try {
            String[] p = id.split(":");
            boolean series = type.equals("series");
            if (series && p.length < 3) return;
            List<String> entries = entries(b, series ? "series" : "movie", p[0]);
            for (String e : entries) {
                String sid = e;
                String eid = e.replaceFirst("\\|.*$", "");
                if (series) {
                    sid = episode(b, eid, Integer.parseInt(p[1]), Integer.parseInt(p[2]));
                    if (sid == null) continue;
                } else {
                    sid = eid;
                }
                JSONArray ss = new JSONObject(TvReleasesAddon.get(b[0] + "/stream/" + type + "/" + enc(sid) + ".json" + b[1]))
                        .optJSONArray("streams");
                for (int i = 0; ss != null && i < ss.length(); i++) {
                    JSONObject s = ss.getJSONObject(i);
                    String title = s.optString("title", s.optString("quality"));
                    out.put(new JSONObject()
                            .put("name", "🍿 Sosáč\n" + s.optString("quality", ""))
                            .put("title", title)
                            .put("url", s.getString("url"))
                            .put("behaviorHints", new JSONObject().put("bingeGroup", "sosac-" + s.optString("quality"))
                                    .put("notWebReady", false)));
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "streams " + id + ": " + e.getMessage());
        }
    }

    /** The Sosáč entries of a title, "sosac2_1:movies|EN + CZ titulky", from the cache or a fresh search. */
    private List<String> entries(String[] b, String type, String imdb) throws Exception {
        String k = type + "|" + imdb;
        JSONObject c = cache.optJSONObject(k);
        long ttl = c != null && c.optJSONArray("ids").length() == 0 ? 24 * 3600_000L : 30L * 24 * 3600_000L;
        if (c == null || System.currentTimeMillis() - c.optLong("at") > ttl) {
            JSONArray ids = new JSONArray();
            for (String s : find(b, type, imdb)) ids.put(s);
            c = new JSONObject().put("ids", ids).put("at", System.currentTimeMillis());
            cache.put(k, c);
            TvReleasesAddon.write(cacheFile, cache.toString());
            Log.i(TAG, imdb + " -> " + ids);
        }
        List<String> out = new ArrayList<>();
        JSONArray ids = c.getJSONArray("ids");
        for (int i = 0; i < ids.length(); i++) out.add(ids.getString(i));
        return out;
    }

    private List<String> find(String[] b, String type, String imdb) throws Exception {
        JSONObject meta = new JSONObject(TvReleasesAddon.get(CINEMETA + "/meta/" + type + "/" + imdb + ".json")).optJSONObject("meta");
        Set<String> names = new LinkedHashSet<>();
        int year = 0;
        if (meta != null) {
            names.add(meta.optString("name"));
            Matcher y = Pattern.compile("(\\d{4})").matcher(meta.optString("releaseInfo") + " " + meta.optString("year"));
            if (y.find()) year = Integer.parseInt(y.group(1));
        }
        // The Czech name, for films known here by it alone.
        if (!addon.tmdbKey().isEmpty()) {
            try {
                JSONObject f = new JSONObject(addon.tmdb("/find/" + imdb + "?external_source=imdb_id&language=cs-CZ"));
                JSONArray r = f.optJSONArray(type.equals("series") ? "tv_results" : "movie_results");
                if (r != null && r.length() > 0) {
                    JSONObject t = r.getJSONObject(0);
                    names.add(t.optString(type.equals("series") ? "name" : "title"));
                    names.add(t.optString(type.equals("series") ? "original_name" : "original_title"));
                    String d = t.optString(type.equals("series") ? "first_air_date" : "release_date");
                    if (year == 0 && d.length() >= 4) year = Integer.parseInt(d.substring(0, 4));
                }
            } catch (Exception e) {
                // Cinemeta's name only
            }
        }
        names.remove("");
        Set<String> wanted = new LinkedHashSet<>();
        for (String n : names) wanted.add(LocalMedia.fold(n));
        List<String> out = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        String cat = type.equals("series") ? "sosac2-series-search" : "sosac2-movies-search";
        // Sosáč's search finds nothing with punctuation in it ("Predator: Badlands"), so it gets plain words; the part
        // before a colon is tried last.
        Set<String> queries = new LinkedHashSet<>();
        for (String n : names) queries.add(n.replaceAll("[:\\-–—,.!?'’&/]", " ").replaceAll("\\s+", " ").trim());
        for (String n : names) if (n.contains(":")) queries.add(n.substring(0, n.indexOf(':')).trim());
        queries.remove("");
        for (String n : queries) {
            JSONArray metas = new JSONObject(TvReleasesAddon.get(b[0] + "/catalog/" + type + "/" + cat + "/search="
                    + enc(n) + ".json" + b[1])).optJSONArray("metas");
            for (int i = 0; metas != null && i < metas.length(); i++) {
                JSONObject m = metas.getJSONObject(i);
                Matcher nm = NAME.matcher(m.optString("name"));
                if (!nm.find() || seen.contains(m.getString("id"))) continue;
                int y = Integer.parseInt(nm.group(4));
                if (year != 0 && Math.abs(y - year) > 1) continue;
                boolean same = false;
                // Names with " - " of their own ("Mission: Impossible - Poslední zúčtování - (Mission: Impossible -
                // The Final Reckoning) - EN, CZ - (2025)"): the Czech name up to " - (", the original in its brackets.
                String full = m.optString("name");
                int br = full.indexOf(" - (");
                Matcher orig = Pattern.compile(" - \\((.+)\\) - ").matcher(full);
                String cz = br > 0 ? full.substring(0, br) : null;
                String on = orig.find() ? orig.group(1) : null;
                for (String cand : new String[]{nm.group(1), nm.group(2), cz, on}) {
                    if (cand == null) continue;
                    String f = LocalMedia.fold(cand);
                    for (String w : wanted) if (TvReleasesAddon.similar(w, f)) same = true;
                }
                if (!same) continue;
                seen.add(m.getString("id"));
                out.add(m.getString("id") + "|" + (nm.group(3) != null ? nm.group(3) : ""));
            }
            if (!out.isEmpty()) break;
        }
        return out;
    }

    /** Sosáč's own id of an episode ("sosac2_21:1:1") from its show's episode list. */
    private String episode(String[] b, String show, int season, int episode) throws Exception {
        String k = "ep|" + show;
        JSONObject c = cache.optJSONObject(k);
        if (c == null || System.currentTimeMillis() - c.optLong("at") > 12 * 3600_000L) {
            JSONObject meta = new JSONObject(TvReleasesAddon.get(b[0] + "/meta/series/" + enc(show) + ".json" + b[1]))
                    .optJSONObject("meta");
            JSONObject eps = new JSONObject();
            JSONArray v = meta != null ? meta.optJSONArray("videos") : null;
            for (int i = 0; v != null && i < v.length(); i++) {
                JSONObject e = v.getJSONObject(i);
                eps.put(e.optInt("season") + ":" + e.optInt("episode"), e.getString("id"));
            }
            c = new JSONObject().put("eps", eps).put("at", System.currentTimeMillis());
            cache.put(k, c);
        }
        return c.getJSONObject("eps").optString(season + ":" + episode, null);
    }

    // ---------------------------------------------------------------- catalogs needing a choice

    private static final String[] DUBS = {"SLOVENSKÝ", "ČESKÝ", "ANGLICKÝ", "ČÍNSKÝ", "NĚMECKÝ", "ŘECKÝ", "ŠPANĚLSKÝ",
            "FINSKÝ", "FRANCOUZSKÝ", "CHORVATSKÝ", "INDSKÝ", "ITALSKÝ", "JAPONSKÝ", "KOREJSKÝ", "NIZOZEMSKÝ", "NORSKÝ",
            "POLSKÝ", "PORTUGALSKÝ", "RUSKÝ", "TURECKÝ", "VIETNAMSKÝ"};

    /**
     * Sosáč's "by dubbing" and "A–Z" lists need a language or a letter, which Nuvio's home screen never sends, so their
     * rows stay empty. These copies make the choice optional (Slovak dubbing, letter A by default); the full list's
     * filter still picks any other.
     */
    void addCatalogs(JSONArray cats) throws Exception {
        if (!enabled()) return;
        JSONArray dubs = new JSONArray(), letters = new JSONArray();
        for (String d : DUBS) dubs.put(d);
        for (char ch = 'a'; ch <= 'z'; ch++) letters.put(String.valueOf(ch));
        String[][] defs = {{"movie", "sosac-dub", "Sosáč – filmy podľa dabingu"}, {"series", "sosac-dub", "Sosáč – seriály podľa dabingu"},
                {"movie", "sosac-az", "Sosáč – filmy od A po Z"}, {"series", "sosac-az", "Sosáč – seriály od A po Z"}};
        for (String[] d : defs) {
            cats.put(new JSONObject().put("type", d[0]).put("id", d[1]).put("name", d[2])
                    .put("genres", d[1].equals("sosac-dub") ? dubs : letters)
                    .put("extra", new JSONArray()
                            .put(new JSONObject().put("name", "genre").put("isRequired", false)
                                    .put("options", d[1].equals("sosac-dub") ? dubs : letters))
                            .put(new JSONObject().put("name", "skip").put("isRequired", false))));
        }
    }

    /** /catalog/<type>/sosac-dub|sosac-az[/genre=…][/skip=…].json, decoded. */
    String catalog(String path) throws Exception {
        String[] b = base();
        if (b == null) return "{\"metas\":[]}";
        boolean movie = path.startsWith("/catalog/movie/");
        boolean dub = path.contains("/sosac-dub");
        Matcher g = Pattern.compile("genre=([^/&]+?)(?:&|/|\\.json|$)").matcher(path);
        Matcher s = Pattern.compile("skip=(\\d+)").matcher(path);
        String genre = g.find() ? g.group(1) : (dub ? "SLOVENSKÝ" : "a");
        String id = "sosac2-" + (movie ? "movies" : "series") + (dub ? "-by-dubbing" : "-a-z");
        String url = b[0] + "/catalog/" + (movie ? "movie" : "series") + "/" + id + "/genre=" + enc(genre)
                + (s.find() && !s.group(1).equals("0") ? "&skip=" + s.group(1) : "") + ".json" + b[1];
        return TvReleasesAddon.get(url);
    }

    private static String lang(String entry) {
        int i = entry.indexOf('|');
        return i < 0 ? "" : entry.substring(i + 1);
    }

    private static String enc(String s) throws Exception {
        return URLEncoder.encode(s, "UTF-8").replace("+", "%20").replace("%3A", ":");
    }
}
