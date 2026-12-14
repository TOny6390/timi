package com.github.catvod.spider;

import android.content.Context;

import com.github.catvod.crawler.Spider;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URLEncoder;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.GZIPInputStream;

/**
 * TVBox / CatVod spider for 蝴蝶影院 / 久久TV 6.0.0 (com.hdbox.hdhd.tv).
 *
 * <p>Protocol recovered from the SecShell-packed APK by DEX string mining,
 * device cache/prefs forensics and single-request API probing:</p>
 *
 * <pre>
 *   host  : http://111.170.141.168:89
 *   base  : /api.php/gg/
 *   nav       -> classification list
 *   tuijian   -> home sections
 *   videb     -> category list, params: tid, pg, token
 *   sousuo    -> search, param: text (NOT wd/key/q)
 *   video_detail -> detail, params: id, token
 * </pre>
 *
 * <p>The account token is required by {@code video_detail} and is supplied
 * through {@code ext}, never embedded in the jar. Ext formats accepted:</p>
 * <pre>
 *   http://host;token
 *   http://host|token
 *   {"host":"http://host","token":"...","parse":"http://parser/?url=%s"}
 * </pre>
 *
 * <p>Playback: episodes whose payload already is an http(s) stream are passed
 * through. Packed-token lines (PAN1, NBY, BBA/ddsj, qsvip, jplink, rose) are
 * resolved at play time by</p>
 * <pre>
 *   /api.php/gg/parse_video?bm=&lt;line code&gt;&amp;url=&lt;packed token&gt;
 * </pre>
 * <p>which answers {@code {"code":1,"msg":"解析成功","data":{"play_url":"..."}}}
 * with the real stream (m3u8/mp4) for that line. The {@code bm} parameter was
 * recovered from a packet capture of the official client; without it the
 * endpoint only echoes the token back.</p>
 *
 * <p>Caveat: the server-proxied line (host :8093, e.g. PAN1) hands out a
 * one-shot playlist URL — it answers 200 once and 410 Gone afterwards, so every
 * playerContent call must resolve a fresh URL. Never cache those.</p>
 */
public class Hudie extends Spider {

    private static final String DEFAULT_HOST = "http://111.170.141.168:89";
    private static final String PATH = "/api.php/gg/";
    private static final String UA = "okhttp/4.9.3";
    /** UA the official client uses when pulling playlists/segments. */
    private static final String UA_PLAY = "Mozilla/5.0 (Linux; Android) AppleWebKit/537.36";

    private static final String[][] FALLBACK_CATS = {
            {"2", "剧集"}, {"1", "电影"}, {"20", "综艺"}, {"4", "动漫"},
            {"27", "欧美"}, {"28", "日韩"}, {"29", "纪录"}, {"25", "少儿"}
    };

    /** Direct-playable lines first; packed-token lines remain visible below them. */
    private static final String[] PREFERRED_LINES = {
            "bfzym3u8", "PAN1", "NBY", "BBA", "qsvip", "jplink", "rose",
            "youku", "qq", "mgtv", "co"
    };

    private static final Set<String> WEB_LINES = new HashSet<>(Arrays.asList("youku", "qq", "mgtv"));

    private String host = DEFAULT_HOST;
    private String token = "";
    private String parseTemplate = "";

    @Override
    public void init(Context context) throws Exception {
        super.init(context);
    }

    @Override
    public void init(Context context, String ext) throws Exception {
        super.init(context, ext);
        parseExt(ext);
        // Hand the API endpoint to the proxy so it can re-mint links that die
        // between the player's probe and the actual playback.
        Proxy.setResolver(host, token);
    }

    // ------------------------------------------------------------------
    // CatVod entry points
    // ------------------------------------------------------------------

    @Override
    public String homeContent(boolean filter) throws Exception {
        JSONObject out = new JSONObject();
        out.put("class", classList());

        JSONArray videos = new JSONArray();
        try {
            JSONObject resp = token.isEmpty()
                    ? call("tuijian")
                    : call("tuijian", "token", token);
            JSONArray sections = resp.optJSONArray("list");
            if (sections != null) {
                for (int i = 0; i < sections.length(); i++) {
                    JSONObject sec = sections.optJSONObject(i);
                    if (sec == null) continue;
                    JSONArray arr = sec.optJSONArray("list");
                    if (arr == null) continue;
                    for (int j = 0; j < arr.length() && videos.length() < 60; j++) {
                        JSONObject item = arr.optJSONObject(j);
                        if (item != null) videos.put(normalize(item));
                    }
                }
            }
        } catch (Exception ignored) {
        }

        if (videos.length() == 0) {
            try {
                JSONArray arr = new JSONObject(categoryContent("2", "1", false, null)).optJSONArray("list");
                if (arr != null) {
                    for (int i = 0; i < arr.length(); i++) videos.put(arr.getJSONObject(i));
                }
            } catch (Exception ignored) {
            }
        }
        out.put("list", videos);
        return out.toString();
    }

    @Override
    public String homeVideoContent() throws Exception {
        return categoryContent("2", "1", false, null);
    }

    @Override
    public String categoryContent(String tid, String pg, boolean filter, HashMap<String, String> extend) throws Exception {
        if (tid == null || tid.isEmpty()) tid = "2";
        if (pg == null || pg.isEmpty()) pg = "1";

        JSONObject resp = call("videb", "tid", tid, "pg", pg, "token", token);
        JSONArray src = resp.optJSONArray("list");
        JSONArray list = new JSONArray();
        if (src != null) {
            for (int i = 0; i < src.length(); i++) {
                JSONObject item = src.optJSONObject(i);
                if (item != null) list.put(normalize(item));
            }
        }

        JSONObject out = new JSONObject();
        out.put("list", list);
        out.put("page", resp.optInt("page", parseInt(pg, 1)));
        out.put("pagecount", resp.optInt("pagecount", 1));
        out.put("total", resp.optInt("total", list.length()));
        out.put("limit", resp.optInt("limit", 21));
        return out.toString();
    }

    @Override
    public String detailContent(List<String> ids) throws Exception {
        JSONObject out = new JSONObject();
        JSONArray list = new JSONArray();
        if (ids == null || ids.isEmpty()) {
            out.put("list", list);
            return out.toString();
        }

        String id = ids.get(0);
        JSONObject resp = call("video_detail", "id", id, "token", token);
        JSONObject data = resp.optJSONObject("data");
        JSONObject vod = new JSONObject();
        vod.put("vod_id", id);
        if (resp.optInt("code", 0) != 1 && resp.has("msg")) {
            vod.put("vod_name", resp.optString("msg"));
        }
        if (data != null) {
            copy(data, vod, "vod_name", "vod_pic", "vod_pic_slide", "vod_remarks",
                    "vod_content", "vod_blurb", "vod_actor", "vod_director", "vod_class",
                    "vod_area", "vod_year", "vod_lang", "vod_score", "vod_hits",
                    "vod_pubdate", "vod_total", "vod_serial", "vod_time_add");
            if (!vod.has("vod_content") && vod.has("vod_blurb")) {
                vod.put("vod_content", vod.optString("vod_blurb"));
            }
            if (data.has("type_id")) {
                vod.put("type_id", String.valueOf(data.opt("type_id")));
                vod.put("type_name", typeName(data.optInt("type_id", 0)));
            }
            buildPlayFields(data, vod);
        }
        list.put(vod);
        out.put("list", list);
        return out.toString();
    }

    @Override
    public String searchContent(String key, boolean quickSearch) throws Exception {
        return searchContent(key, quickSearch, "1");
    }

    @Override
    public String searchContent(String key, boolean quickSearch, String pg) throws Exception {
        JSONObject out = new JSONObject();
        JSONArray list = new JSONArray();
        if (key == null || key.trim().isEmpty()) {
            out.put("list", list);
            return out.toString();
        }
        JSONObject resp = call("sousuo", "text", key.trim());
        JSONArray arr = resp.optJSONArray("list");
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                JSONObject item = arr.optJSONObject(i);
                if (item != null) list.put(normalize(item));
            }
        }
        out.put("list", list);
        return out.toString();
    }

    @Override
    public String playerContent(String flag, String id, List<String> vipFlags) throws Exception {
        String code = flag == null ? "" : flag.trim();
        String raw = id == null ? "" : id.trim();

        int bar = raw.indexOf('|');
        if (bar > 0) {
            code = raw.substring(0, bar);
            raw = raw.substring(bar + 1);
        }

        String url = raw;
        // Packed token of this episode, kept so the proxy can re-resolve the
        // link if the source expires it mid-session.
        String packed = "";
        int parse = 0;
        if (url.isEmpty()) {
            url = "";
        } else if (isHttp(url)) {
            // Web-page lines need an external parser; direct streams do not.
            parse = WEB_LINES.contains(code) || url.contains(".html") ? 1 : 0;
        } else {
            // Packed token: ask the source to translate it for this line code.
            packed = url;
            String resolved = resolvePlayUrl(code, url);
            if (resolved != null) {
                url = resolved;
                parse = 0;
            } else if (!parseTemplate.isEmpty()) {
                url = applyTemplate(parseTemplate, url);
                parse = 0;
            } else {
                parse = 1;
            }
        }

        // Route the source-resolved playlists through the in-app proxy. It
        // fixes three things the upstream gets wrong:
        //   1) the :8093 line issues one-shot playlists (200 then 410), so the
        //      probe pass would burn the URL before playback starts;
        //   2) BBA serves MP4 as image/jpeg and rose serves HLS as image/png,
        //      which makes clients hide the line — the proxy re-labels by
        //      sniffing the payload;
        //   3) resolved links expire within seconds, so the proxy re-runs
        //      parse_video with the packed token and retries instead of
        //      surfacing an error to the player.
        // Direct URLs (no packed token) are left alone: they are stable, and a
        // proxy hop would only cost latency. Progressive files are left alone
        // too — the host's proxy responses are chunked and therefore not
        // seekable, which breaks MP4 files whose moov atom sits at the end.
        if (parse == 0 && isHttp(url) && !packed.isEmpty()) {
            Proxy.prefetch(url, code, packed);
            String proxied = Proxy.wrap(url, code, packed);
            if (proxied != null) url = proxied;
        }

        JSONObject out = new JSONObject();
        out.put("parse", parse);
        out.put("playUrl", "");
        out.put("url", url);
        if (parse == 0 && isHttp(url)) {
            JSONObject header = new JSONObject();
            header.put("User-Agent", UA_PLAY);
            out.put("header", header);
        }
        android.util.Log.d("TV-Hudie", "playerContent flag=" + code
                + " packed=" + (packed.length() > 24 ? packed.substring(0, 24) + ".." : packed)
                + " parse=" + parse + " url=" + (url.length() > 100 ? url.substring(0, 100) + ".." : url));
        return out.toString();
    }

    /**
     * Translate a packed episode token into a real stream URL through
     * {@code parse_video?bm=<code>&url=<token>}.
     *
     * <p>The endpoint is flaky: the same token occasionally answers
     * {@code code:0} and then succeeds a moment later, and one failed answer is
     * enough for the client to drop the whole line from the source list. So a
     * few short retries are mandatory.</p>
     *
     * <p>Successful answers are memoised for a minute. The client asks for the
     * same episode more than once while probing, and each extra
     * {@code parse_video} call is both a wasted request and a chance to trip the
     * server's rate limit.</p>
     */
    private String resolvePlayUrl(String code, String raw) {
        if (code.isEmpty() || raw.isEmpty()) return null;
        String key = code + "\u0000" + raw;
        String cached = resolvedGet(key);
        if (cached != null) return cached;

        for (int attempt = 0; attempt < 3; attempt++) {
            if (attempt > 0) {
                try {
                    Thread.sleep(220L * attempt);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return null;
                }
            }
            try {
                JSONObject resp = call("parse_video", "bm", code, "url", raw);
                if (resp.optInt("code", 0) != 1) continue;
                JSONObject data = resp.optJSONObject("data");
                if (data == null) continue;
                String play = data.optString("play_url", "").trim();
                if (play.isEmpty()) continue;
                resolvedPut(key, play);
                return play;
            } catch (Exception ignored) {
            }
        }
        return null;
    }

    /** code+token -> resolved URL, kept only briefly. */
    private static final Map<String, Object[]> RESOLVED = new HashMap<String, Object[]>();
    private static final long RESOLVED_TTL_MS = 60 * 1000L;

    private static synchronized String resolvedGet(String key) {
        Object[] entry = RESOLVED.get(key);
        if (entry == null) return null;
        if (System.currentTimeMillis() > (Long) entry[1]) {
            RESOLVED.remove(key);
            return null;
        }
        return (String) entry[0];
    }

    private static synchronized void resolvedPut(String key, String url) {
        if (RESOLVED.size() > 200) RESOLVED.clear();
        RESOLVED.put(key, new Object[]{url, System.currentTimeMillis() + RESOLVED_TTL_MS});
    }

    private static boolean isHttp(String url) {
        return url.startsWith("http://") || url.startsWith("https://");
    }

    // ------------------------------------------------------------------
    // Protocol helpers
    // ------------------------------------------------------------------

    private JSONArray classList() throws Exception {
        JSONArray classes = new JSONArray();
        try {
            JSONObject resp = call("nav");
            JSONArray arr = resp.optJSONArray("list");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject item = arr.optJSONObject(i);
                    if (item == null) continue;
                    JSONObject c = new JSONObject();
                    c.put("type_id", String.valueOf(item.opt("type_id")));
                    c.put("type_name", item.optString("type_name"));
                    classes.put(c);
                }
            }
        } catch (Exception ignored) {
        }
        if (classes.length() == 0) {
            for (String[] c : FALLBACK_CATS) {
                JSONObject o = new JSONObject();
                o.put("type_id", c[0]);
                o.put("type_name", c[1]);
                classes.put(o);
            }
        }
        return classes;
    }

    private void buildPlayFields(JSONObject data, JSONObject vod) throws Exception {
        Map<String, String> flags = new LinkedHashMap<String, String>();
        Set<String> added = new HashSet<String>();
        JSONArray players = data.optJSONArray("vod_url_with_player");
        if (players != null && players.length() > 0) {
            for (String good : PREFERRED_LINES) {
                for (int i = 0; i < players.length(); i++) {
                    JSONObject p = players.optJSONObject(i);
                    if (p == null || !good.equals(p.optString("code"))) continue;
                    if (added.add(good)) addPlayer(flags, p);
                }
            }
            for (int i = 0; i < players.length(); i++) {
                JSONObject p = players.optJSONObject(i);
                if (p == null) continue;
                if (added.add(p.optString("code"))) addPlayer(flags, p);
            }
        }

        if (!flags.isEmpty()) {
            StringBuilder fb = new StringBuilder();
            StringBuilder pb = new StringBuilder();
            for (Map.Entry<String, String> e : flags.entrySet()) {
                if (fb.length() > 0) fb.append("$$$");
                fb.append(e.getKey());
                if (pb.length() > 0) pb.append("$$$");
                pb.append(e.getValue());
            }
            vod.put("vod_play_from", fb.toString());
            vod.put("vod_play_url", pb.toString());
            return;
        }

        // Fallback to the upstream MACCMS-style fields if the structured array is absent.
        if (data.has("vod_play_from") && data.has("vod_play_url")) {
            vod.put("vod_play_from", data.optString("vod_play_from"));
            vod.put("vod_play_url", data.optString("vod_play_url"));
        }
    }

    private void addPlayer(Map<String, String> flags, JSONObject p) {
        String code = p.optString("code");
        String urls = p.optString("url");
        if (code.isEmpty() || urls.isEmpty()) return;

        // Flag = friendly line name (蝶影 / 蝶影一 ...); the raw code travels in
        // each episode id so playerContent still knows which bm to send.
        String name = p.optString("name", "").trim();
        if (name.isEmpty()) name = code;
        if (flags.containsKey(name)) name = name + "(" + code + ")";

        StringBuilder sb = new StringBuilder();
        String[] eps = urls.split("#");
        for (String ep : eps) {
            if (ep.isEmpty()) continue;
            int cut = ep.lastIndexOf('$');
            String title = cut > 0 ? ep.substring(0, cut) : ep;
            String u = cut > 0 ? ep.substring(cut + 1) : ep;
            title = title.replace('$', ' ').replace('#', ' ').trim();
            u = u.trim();
            if (u.isEmpty()) continue;
            if (sb.length() > 0) sb.append('#');
            sb.append(title).append('$').append(code).append('|').append(u);
        }
        if (sb.length() > 0) flags.put(name, sb.toString());
    }

    private JSONObject normalize(JSONObject v) throws Exception {
        JSONObject o = new JSONObject();
        if (v.has("vod_id")) o.put("vod_id", String.valueOf(v.opt("vod_id")));
        copy(v, o, "vod_name", "vod_pic", "vod_pic_slide", "vod_remarks",
                "vod_score", "vod_year", "vod_class", "vod_actor", "vod_director",
                "type_id", "vod_time_add");
        return o;
    }

    private void copy(JSONObject from, JSONObject to, String... keys) {
        for (String k : keys) {
            if (!from.has(k)) continue;
            Object v = from.opt(k);
            if (v == null || v == JSONObject.NULL) continue;
            try {
                to.put(k, v);
            } catch (Exception ignored) {
            }
        }
    }

    private String typeName(int id) {
        for (String[] c : FALLBACK_CATS) if (c[0].equals(String.valueOf(id))) return c[1];
        return "";
    }

    private JSONObject call(String method, String... params) throws Exception {
        StringBuilder sb = new StringBuilder(host).append(PATH).append(method);
        if (params.length > 0) sb.append('?');
        for (int i = 0; i + 1 < params.length; i += 2) {
            if (i > 0) sb.append('&');
            String value = params[i + 1] == null ? "" : params[i + 1];
            sb.append(URLEncoder.encode(params[i], "UTF-8"))
                    .append('=')
                    .append(URLEncoder.encode(value, "UTF-8"));
        }

        HttpURLConnection conn = (HttpURLConnection) new URL(sb.toString()).openConnection();
        conn.setRequestMethod("GET");
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(20000);
        conn.setInstanceFollowRedirects(true);
        conn.setRequestProperty("User-Agent", UA);
        conn.setRequestProperty("Accept", "application/json, text/plain, */*");
        conn.setRequestProperty("Accept-Encoding", "gzip");
        conn.setRequestProperty("Referer", host + "/");

        int status = conn.getResponseCode();
        InputStream in = status >= 400 ? conn.getErrorStream() : conn.getInputStream();
        if (in == null) throw new IOException("HTTP " + status);
        if ("gzip".equalsIgnoreCase(conn.getContentEncoding())) in = new GZIPInputStream(in);
        String body = new String(readAll(in), StandardCharsets.UTF_8);
        in.close();
        conn.disconnect();

        String trimmed = body.trim();
        if (trimmed.isEmpty()) throw new IOException("empty response from " + method);
        return new JSONObject(trimmed);
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
        return bo.toByteArray();
    }

    private void parseExt(String ext) throws Exception {
        if (ext == null || ext.trim().isEmpty()) return;
        String e = ext.trim();

        if (e.startsWith("{")) {
            JSONObject o = new JSONObject(e);
            host = normalizeHost(o.optString("host", o.optString("api", host)));
            token = o.optString("token", "").trim();
            parseTemplate = o.optString("parse", o.optString("parseApi", "")).trim();
            return;
        }

        if (e.contains("token=") || e.contains("host=")) {
            String[] parts = e.split(";");
            for (String part : parts) {
                int i = part.indexOf('=');
                if (i <= 0) continue;
                String k = part.substring(0, i).trim();
                String v = part.substring(i + 1).trim();
                if ("host".equals(k) || "api".equals(k)) host = normalizeHost(v);
                else if ("token".equals(k)) token = v;
                else if ("parse".equals(k) || "parseApi".equals(k)) parseTemplate = v;
            }
            return;
        }

        String[] parts = e.split("[;|]", 2);
        host = normalizeHost(parts[0]);
        if (parts.length > 1) token = parts[1].trim();
    }

    private static String normalizeHost(String s) {
        String h = s == null ? "" : s.trim();
        if (h.isEmpty()) return DEFAULT_HOST;
        if (h.indexOf("://") < 0) h = "http://" + h;
        while (h.endsWith("/")) h = h.substring(0, h.length() - 1);
        return h;
    }

    private static String applyTemplate(String template, String raw) {
        if (template.contains("%s")) return template.replace("%s", raw);
        if (template.contains("{url}")) return template.replace("{url}", raw);
        return template + raw;
    }

    private static int parseInt(String s, int def) {
        try {
            return Integer.parseInt(s);
        } catch (Exception e) {
            return def;
        }
    }
}
