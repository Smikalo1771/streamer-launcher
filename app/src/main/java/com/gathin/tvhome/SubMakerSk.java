package com.gathin.tvhome;

import android.content.Context;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * "SubMaker SK": the SubMaker subtitle add-on in Slovak. SubMaker has no Slovak user interface, so this add-on, served
 * under /submaker/ by TvReleasesAddon, passes the user's own SubMaker through and translates what it shows: the entry
 * names ("Make Slovak" becomes "Preložiť do slovenčiny") and the informational subtitles it sends while translating or
 * on an error ("TRANSLATION IN PROGRESS"...). The subtitles themselves are left alone. The English texts and their
 * Slovak versions are in res/raw/submaker_sk.json (from SubMaker 1.4.98's locales/en.json).
 *
 * The user's SubMaker add-on URL (with its config token) is in files/submaker_url.txt; it is never logged.
 */
final class SubMakerSk {

    private static final String TAG = "TvReleases.SubMaker";
    static final String PREFIX = "/submaker";

    private final File urlFile;
    private final List<Pattern> en = new ArrayList<>();
    private final List<String> sk = new ArrayList<>();

    SubMakerSk(Context ctx, File dir) {
        urlFile = new File(dir, "submaker_url.txt");
        try (InputStream in = ctx.getResources().openRawResource(R.raw.submaker_sk)) {
            JSONArray pairs = new JSONObject(new String(readAll(in), StandardCharsets.UTF_8)).getJSONArray("pairs");
            for (int i = 0; i < pairs.length(); i++) {
                JSONObject p = pairs.getJSONObject(i);
                en.add(template(p.getString("en")));
                sk.add(p.getString("sk").replace("\\n", "\n"));
            }
        } catch (Exception e) {
            Log.w(TAG, "texts: " + e);
        }
    }

    /** The upstream base (without /manifest.json), or null when the user has not set one. */
    private String base() {
        try {
            if (!urlFile.isFile()) return null;
            String u = TvReleasesAddon.read(urlFile).trim();
            if (!u.startsWith("https://")) return null;
            return u.replaceFirst("/manifest\\.json$", "").replaceFirst("/+$", "");
        } catch (Exception e) {
            return null;
        }
    }

    /** A request under /submaker: [content type, body], or null for not found. rawPath keeps its query. */
    String[] serve(String rawPath) throws Exception {
        String base = base();
        if (base == null) return null;
        String sub = rawPath.substring(PREFIX.length());
        if (sub.isEmpty() || sub.equals("/") || sub.startsWith("/manifest.json")) return json(manifest(base));
        if (sub.startsWith("/subtitles/")) return json(subtitles(base, sub));
        if (sub.startsWith("/srt?u=")) {
            String u = URLDecoder.decode(sub.substring("/srt?u=".length()), "UTF-8");
            // Only the user's own SubMaker: this must not become an open proxy.
            if (!u.startsWith(base + "/")) return null;
            return new String[] {"text/plain; charset=utf-8", srt(u)};
        }
        return null;
    }

    private static String[] json(String body) {
        return new String[] {"application/json; charset=utf-8", body};
    }

    private String manifest(String base) throws Exception {
        JSONObject m = new JSONObject(fetch(base + "/manifest.json"));
        m.put("id", "sk.filip.submaker");
        m.put("name", "SubMaker SK");
        m.put("description", "Titulky z OpenSubtitles, SubDL a ďalších zdrojov a ich preklad do slovenčiny pomocou AI "
                + "(tvoj SubMaker | ElfHosted, texty doplnku po slovensky).");
        m.remove("config");
        m.put("behaviorHints", new JSONObject().put("configurable", false).put("configurationRequired", false));
        return m.toString();
    }

    private String subtitles(String base, String sub) throws Exception {
        JSONObject r = new JSONObject(fetch(base + sub));
        JSONArray list = r.optJSONArray("subtitles");
        if (list == null) return r.toString();
        String self = "http://" + host() + PREFIX + "/srt?u=";
        for (int i = 0; i < list.length(); i++) {
            JSONObject s = list.getJSONObject(i);
            String lang = s.optString("lang");
            String nl = action(lang);
            if (nl != null) {
                s.put("lang", nl);
                String label = s.optString("label");
                if (label.startsWith(lang)) s.put("label", nl + label.substring(lang.length()));
            } else if ("Sub Toolbox".equals(lang)) {
                s.put("lang", "Nástroje titulkov");
            }
            // Informational subtitles (translation progress, errors) come from SubMaker itself: pass them through here.
            String url = s.optString("url");
            if (url.startsWith(base + "/") && (nl != null || url.contains("/error-subtitle/"))) {
                s.put("url", self + URLEncoder.encode(url, "UTF-8"));
            }
        }
        return r.toString();
    }

    /** "Make Slovak" and the like in Slovak; null for an ordinary subtitle language. */
    private static String action(String lang) {
        if (lang.equals("Make Slovak")) return "Preložiť do slovenčiny";
        if (lang.equals("Make Czech")) return "Preložiť do češtiny";
        if (lang.startsWith("Make ")) return "Preložiť: " + lang.substring(5);
        if (lang.startsWith("Learn ")) return "Učiť sa: " + lang.substring(6);
        return null;
    }

    private String srt(String url) throws Exception {
        String text = fetch(url);
        // The informational texts sit in short cues; whole subtitle files can be long, so only touch them when an
        // English message of SubMaker's own is in there at all.
        for (int i = 0; i < en.size(); i++) {
            Matcher m = en.get(i).matcher(text);
            if (!m.find()) continue;
            StringBuilder out = new StringBuilder();
            int last = 0;
            do {
                out.append(text, last, m.start());
                String rep = sk.get(i);
                for (int g = 1; g <= m.groupCount(); g++) rep = rep.replaceFirst("\\{\\w+\\}", Matcher.quoteReplacement(m.group(g)));
                out.append(rep);
                last = m.end();
            } while (m.find());
            out.append(text, last, text.length());
            text = out.toString();
        }
        return text;
    }

    /** An English template with {name} placeholders as a pattern; "\n" in the template is a line break. */
    private static Pattern template(String t) {
        String s = t.replace("\\n", "\n");
        StringBuilder re = new StringBuilder();
        Matcher m = Pattern.compile("\\{\\w+\\}").matcher(s);
        int last = 0;
        while (m.find()) {
            re.append(Pattern.quote(s.substring(last, m.start()))).append("(.+?)");
            last = m.end();
        }
        re.append(Pattern.quote(s.substring(last)));
        return Pattern.compile(re.toString());
    }

    private static String host() {
        String h = TvReleasesAddon.REQ_HOST.get();
        return h == null || h.isEmpty() ? "127.0.0.1:7979" : h;
    }

    private static String fetch(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        try {
            c.setConnectTimeout(15_000);
            c.setReadTimeout(90_000);
            c.setRequestProperty("User-Agent", "SubMakerSK/1.0 (Nuvio)");
            int code = c.getResponseCode();
            if (code != 200) throw new Exception("HTTP " + code);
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
}
