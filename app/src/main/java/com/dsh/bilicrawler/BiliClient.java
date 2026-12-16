package com.dsh.bilicrawler;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;

/**
 * Pure Java Bilibili API client (WBI signing, parsing, QR login, subtitle/danmaku).
 */
public final class BiliClient {
    public static final String UA_PC =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36";
    public static final String UA_MB =
            "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36";

    private static final Pattern BV_RE = Pattern.compile("(BV[0-9A-Za-z]{10})");
    private static final Pattern AV_RE = Pattern.compile("(?:^|[/?=&])av(\\d+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern URL_RE = Pattern.compile("https?://[^\\s\\u4e00-\\u9fff\"'<>]+", Pattern.CASE_INSENSITIVE);
    private static final Pattern P_RE = Pattern.compile("[?&]p=(\\d+)");

    private static final String[] SHORT_HOSTS = {
            "b23.tv", "bili2233.cn", "bili22.cn", "bili33.cn", "bili2233.com", "b23.wtf"
    };

    private static final int[] MIXIN_TAB = {
            46, 47, 18, 2, 53, 8, 23, 32, 15, 50, 10, 31, 58, 3, 45, 35, 27, 43, 5, 49,
            33, 9, 42, 19, 29, 28, 14, 39, 12, 38, 41, 13, 37, 48, 7, 16, 24, 55, 40, 61,
            26, 17, 0, 1, 60, 51, 30, 4, 22, 25, 54, 21, 56, 59, 6, 63, 57, 62, 11, 36,
            20, 34, 44, 52
    };

    private static final int[] QN_ORDER = {127, 126, 125, 120, 116, 112, 80, 74, 64, 32, 16, 6};

    public static String qnLabel(int qn, String fallback) {
        switch (qn) {
            case 127: return "8K";
            case 126: return "杜比";
            case 125: return "HDR";
            case 120: return "4K";
            case 116: return "1080P60";
            case 112: return "1080P+";
            case 80: return "1080P";
            case 74: return "720P60";
            case 64: return "720P";
            case 32: return "480P";
            case 24:
            case 16: return "360P";
            case 6: return "240P";
            default: return (fallback != null && !fallback.isEmpty()) ? fallback : String.valueOf(qn);
        }
    }

    public static final class BiliException extends Exception {
        public final int code;
        public BiliException(int code, String message) {
            super(message);
            this.code = code;
        }
    }

    private static final class CacheEntry<T> {
        final long ts;
        final T value;
        CacheEntry(long ts, T value) {
            this.ts = ts;
            this.value = value;
        }
    }

    private final SettingsStore store;
    private String buvidCache = "";
    private String wbiImg = "";
    private String wbiSub = "";
    private long wbiTs = 0L;

    private final Map<String, CacheEntry<JSONObject>> infoCache = lruMap(40);
    private final Map<String, CacheEntry<JSONObject>> playCache = lruMap(40);
    private final Map<String, CacheEntry<String>> previewCache = lruMap(40);
    private final Map<String, CacheEntry<String>> qrCache = lruMap(20);

    public BiliClient(SettingsStore store) {
        this.store = store;
    }

    private static <T> Map<String, CacheEntry<T>> lruMap(final int maxSize) {
        return Collections.synchronizedMap(new LinkedHashMap<String, CacheEntry<T>>(maxSize, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, CacheEntry<T>> eldest) {
                return size() > maxSize;
            }
        });
    }

    public synchronized String buvid3() {
        if (buvidCache.isEmpty()) {
            String h = md5(new Random().nextDouble() + ":" + System.currentTimeMillis()).toUpperCase(Locale.ROOT);
            buvidCache = h.substring(0, 8) + "-" + h.substring(8, 12) + "-"
                    + h.substring(12, 16) + "-" + h.substring(16, 20) + "-"
                    + h.substring(20, 32) + "infoc";
        }
        return buvidCache;
    }

    private Map<String, String> apiHeaders(String cookieOverride) {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("User-Agent", UA_PC);
        h.put("Referer", "https://www.bilibili.com/");
        h.put("Origin", "https://www.bilibili.com");
        h.put("Accept", "application/json, text/plain, */*");
        h.put("Accept-Language", "zh-CN,zh;q=0.9");
        String c = cookieOverride != null ? cookieOverride : store.getCookie();
        List<String> parts = new ArrayList<>();
        if (c != null && !c.isEmpty()) parts.add(c);
        if (c == null || !c.contains("buvid3=")) parts.add("buvid3=" + buvid3());
        h.put("Cookie", join("; ", parts));
        return h;
    }

    public JSONObject httpJson(String url, Map<String, String> params, String cookieOverride) throws Exception {
        if (params != null && !params.isEmpty()) {
            StringBuilder sb = new StringBuilder(url);
            sb.append(url.contains("?") ? "&" : "?");
            boolean first = true;
            for (Map.Entry<String, String> e : params.entrySet()) {
                if (!first) sb.append("&");
                first = false;
                sb.append(URLEncoder.encode(e.getKey(), "UTF-8"))
                  .append("=")
                  .append(URLEncoder.encode(e.getValue() == null ? "" : e.getValue(), "UTF-8"));
            }
            url = sb.toString();
        }
        byte[] raw = httpGetBytes(url, apiHeaders(cookieOverride), 25000, 2);
        try {
            return new JSONObject(new String(raw, StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new BiliException(-1, "接口返回不是 JSON（可能被风控拦截）");
        }
    }

    public static byte[] httpGetBytes(String urlStr, Map<String, String> headers, int timeoutMs, int retries) throws Exception {
        Exception last = null;
        for (int i = 0; i <= retries; i++) {
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(urlStr).openConnection();
                conn.setRequestMethod("GET");
                conn.setConnectTimeout(timeoutMs);
                conn.setReadTimeout(timeoutMs);
                conn.setInstanceFollowRedirects(true);
                if (headers != null) {
                    for (Map.Entry<String, String> e : headers.entrySet()) {
                        conn.setRequestProperty(e.getKey(), e.getValue());
                    }
                }
                int code = conn.getResponseCode();
                if ((code == 403 || code == 412 || code == 429 || code == 500 || code == 502 || code == 503) && i < retries) {
                    Thread.sleep(1000L * (i + 1));
                    continue;
                }
                InputStream is = (code >= 400) ? conn.getErrorStream() : conn.getInputStream();
                byte[] body = readAll(is);
                String enc = conn.getContentEncoding();
                return decompress(body, enc);
            } catch (Exception e) {
                last = e;
                if (i < retries) {
                    Thread.sleep(800L * (i + 1));
                    continue;
                }
            } finally {
                if (conn != null) conn.disconnect();
            }
        }
        throw last != null ? last : new BiliException(-1, "网络请求失败");
    }

    public static byte[] decompress(byte[] raw, String encoding) {
        if (raw == null || raw.length == 0) return new byte[0];
        String enc = encoding == null ? "" : encoding.toLowerCase(Locale.ROOT);
        if ((raw.length >= 2 && raw[0] == 0x1f && raw[1] == (byte) 0x8b) || enc.contains("gzip")) {
            try (GZIPInputStream gis = new GZIPInputStream(new ByteArrayInputStream(raw))) {
                return readAll(gis);
            } catch (Exception ignored) {}
        }
        if ((raw.length >= 1 && raw[0] == 0x78) || enc.contains("deflate")) {
            for (boolean nowrap : new boolean[]{false, true}) {
                try (InflaterInputStream iis = new InflaterInputStream(
                        new ByteArrayInputStream(raw), new Inflater(nowrap))) {
                    return readAll(iis);
                } catch (Exception ignored) {}
            }
        }
        return raw;
    }

    public static byte[] readAll(InputStream is) throws Exception {
        if (is == null) return new byte[0];
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int n;
        while ((n = is.read(buf)) > 0) {
            bos.write(buf, 0, n);
        }
        return bos.toByteArray();
    }

    private synchronized String[] wbiKeys() throws Exception {
        long now = System.currentTimeMillis();
        if (!wbiImg.isEmpty() && !wbiSub.isEmpty() && (now - wbiTs) < 3600_000L) {
            return new String[]{wbiImg, wbiSub};
        }
        JSONObject d = httpJson("https://api.bilibili.com/x/web-interface/nav", null, "");
        JSONObject data = d.optJSONObject("data");
        JSONObject wbi = data != null ? data.optJSONObject("wbi_img") : null;
        String imgUrl = wbi != null ? wbi.optString("img_url", "") : "";
        String subUrl = wbi != null ? wbi.optString("sub_url", "") : "";
        String img = fileStem(imgUrl);
        String sub = fileStem(subUrl);
        if (img.isEmpty() || sub.isEmpty()) {
            throw new BiliException(-1, "取不到 wbi 签名密钥，可能被风控");
        }
        wbiImg = img;
        wbiSub = sub;
        wbiTs = now;
        return new String[]{img, sub};
    }

    private static String fileStem(String url) {
        if (url == null) return "";
        int slash = url.lastIndexOf('/');
        String base = slash >= 0 ? url.substring(slash + 1) : url;
        int dot = base.indexOf('.');
        return dot >= 0 ? base.substring(0, dot) : base;
    }

    private Map<String, String> wbiSign(Map<String, String> params) throws Exception {
        String[] keys = wbiKeys();
        String origin = keys[0] + keys[1];
        StringBuilder mixin = new StringBuilder();
        for (int idx : MIXIN_TAB) {
            if (idx < origin.length()) {
                mixin.append(origin.charAt(idx));
            }
            if (mixin.length() >= 32) break;
        }
        TreeMap<String, String> sorted = new TreeMap<>(params);
        sorted.put("wts", String.valueOf(System.currentTimeMillis() / 1000L));
        StringBuilder q = new StringBuilder();
        boolean first = true;
        for (Map.Entry<String, String> e : sorted.entrySet()) {
            if (!first) q.append("&");
            first = false;
            q.append(quoteRfc3986(e.getKey())).append("=").append(quoteRfc3986(e.getValue()));
        }
        sorted.put("w_rid", md5(q.toString() + mixin.toString()));
        return sorted;
    }

    private static String quoteRfc3986(String s) {
        if (s == null) return "";
        byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
        StringBuilder out = new StringBuilder(bytes.length);
        for (byte b : bytes) {
            int c = b & 0xFF;
            if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
                    || c == '-' || c == '.' || c == '_' || c == '~') {
                out.append((char) c);
            } else {
                out.append(String.format(Locale.ROOT, "%%%02X", c));
            }
        }
        return out.toString();
    }

    public static String resolveInput(String raw) {
        if (raw == null) return "";
        raw = raw.trim();
        Matcher m = URL_RE.matcher(raw);
        if (m.find()) {
            return m.group(0).replaceAll("[)。，,、）】\\]>\"']+$", "");
        }
        if (BV_RE.matcher(raw).find() || AV_RE.matcher(raw).find()) {
            return raw;
        }
        return raw;
    }

    private String expandShort(String url) {
        for (int i = 0; i < 5; i++) {
            String host = "";
            try {
                host = new URL(url).getHost();
                if (host != null) host = host.toLowerCase(Locale.ROOT);
            } catch (Exception ignored) {
                return url;
            }
            boolean isShort = false;
            if (host != null) {
                for (String sh : SHORT_HOSTS) {
                    if (host.endsWith(sh)) {
                        isShort = true;
                        break;
                    }
                }
            }
            if (!isShort) return url;
            String loc = fetchRedirectLocation(url);
            if (loc == null || loc.isEmpty()) return url;
            try {
                url = new URL(new URL(url), loc).toString();
            } catch (Exception e) {
                return url;
            }
        }
        return url;
    }

    private static String fetchRedirectLocation(String url) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(15000);
            conn.setRequestProperty("User-Agent", UA_MB);
            conn.setRequestProperty("Referer", "https://www.bilibili.com/");
            conn.connect();
            return conn.getHeaderField("Location");
        } catch (Exception e) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    public JSONObject apiView(String bvid, Long aid) throws Exception {
        String key = "view:" + (bvid != null ? bvid : String.valueOf(aid));
        CacheEntry<JSONObject> ce = infoCache.get(key);
        if (ce != null && (System.currentTimeMillis() - ce.ts) < 300_000L) {
            return ce.value;
        }
        Map<String, String> params = new LinkedHashMap<>();
        if (bvid != null && !bvid.isEmpty()) params.put("bvid", bvid);
        else params.put("aid", String.valueOf(aid));
        JSONObject d = httpJson("https://api.bilibili.com/x/web-interface/view", params, null);
        if (d.optInt("code", -1) != 0) {
            throw new BiliException(d.optInt("code", -1), d.optString("message", "取视频信息失败"));
        }
        JSONObject data = d.getJSONObject("data");
        infoCache.put(key, new CacheEntry<>(System.currentTimeMillis(), data));
        return data;
    }

    public JSONObject apiPlayurl(String bvid, long cid, int qn) throws Exception {
        String cookie = store.getCookie();
        String ckHash = cookie.isEmpty() ? "anon" : md5(cookie).substring(0, 8);
        String key = "play:" + bvid + ":" + cid + ":" + ckHash;
        CacheEntry<JSONObject> ce = playCache.get(key);
        if (ce != null && (System.currentTimeMillis() - ce.ts) < 180_000L) {
            return ce.value;
        }
        Map<String, String> base = new LinkedHashMap<>();
        base.put("bvid", bvid);
        base.put("cid", String.valueOf(cid));
        base.put("qn", String.valueOf(qn));
        base.put("fnval", "4048");
        base.put("fnver", "0");
        base.put("fourk", "1");
        base.put("platform", "pc");

        Exception firstErr = null;
        try {
            Map<String, String> signed = wbiSign(base);
            JSONObject d = httpJson("https://api.bilibili.com/x/player/wbi/playurl", signed, cookie);
            if (d.optInt("code", -1) == 0 && d.optJSONObject("data") != null) {
                JSONObject data = d.getJSONObject("data");
                playCache.put(key, new CacheEntry<>(System.currentTimeMillis(), data));
                return data;
            }
            firstErr = new BiliException(d.optInt("code", -1), d.optString("message", "wbi playurl 失败"));
        } catch (Exception e) {
            firstErr = e;
        }

        JSONObject d = httpJson("https://api.bilibili.com/x/player/playurl", base, cookie);
        if (d.optInt("code", -1) == 0 && d.optJSONObject("data") != null) {
            JSONObject data = d.getJSONObject("data");
            playCache.put(key, new CacheEntry<>(System.currentTimeMillis(), data));
            return data;
        }
        String msg = d.optString("message", "");
        if (msg.isEmpty() && firstErr != null) msg = firstErr.getMessage();
        throw new BiliException(d.optInt("code", -1), msg != null && !msg.isEmpty() ? msg : "取播放地址失败（可能需要 Cookie）");
    }

    public String apiPreviewUrl(String bvid, long cid) throws Exception {
        String cookie = store.getCookie();
        String ckHash = cookie.isEmpty() ? "anon" : md5(cookie).substring(0, 8);
        String key = "prev:" + bvid + ":" + cid + ":" + ckHash;
        CacheEntry<String> ce = previewCache.get(key);
        if (ce != null && (System.currentTimeMillis() - ce.ts) < 180_000L) {
            return ce.value;
        }
        Map<String, String> base = new LinkedHashMap<>();
        base.put("bvid", bvid);
        base.put("cid", String.valueOf(cid));
        base.put("qn", "64");
        base.put("fnval", "1");
        base.put("fnver", "0");
        base.put("fourk", "0");
        base.put("platform", "html5");
        base.put("high_quality", "1");

        JSONObject data = null;
        try {
            JSONObject d = httpJson("https://api.bilibili.com/x/player/wbi/playurl", wbiSign(base), cookie);
            if (d.optInt("code", -1) == 0) data = d.optJSONObject("data");
        } catch (Exception ignored) {}
        if (data == null) {
            try {
                JSONObject d = httpJson("https://api.bilibili.com/x/player/playurl", base, cookie);
                if (d.optInt("code", -1) == 0) data = d.optJSONObject("data");
            } catch (Exception ignored) {}
        }
        String found = null;
        if (data != null && data.optJSONArray("durl") != null && data.getJSONArray("durl").length() > 0) {
            found = data.getJSONArray("durl").getJSONObject(0).optString("url", "");
        }
        if (found == null || found.isEmpty()) {
            JSONObject dashPlay = apiPlayurl(bvid, cid, 64);
            JSONObject[] streams = pickStreams(dashPlay, 64, "avc");
            if (streams[0] != null) {
                found = streams[0].optString("baseUrl", streams[0].optString("base_url", ""));
            }
        }
        if (found == null || found.isEmpty()) {
            throw new BiliException(-1, "没有可用的在线预览流");
        }
        previewCache.put(key, new CacheEntry<>(System.currentTimeMillis(), found));
        return found;
    }

    public JSONObject parse(String raw, Integer pageNo) throws Exception {
        String url = resolveInput(raw);
        if (url.isEmpty()) throw new BiliException(-1, "没有找到链接");
        String full = expandShort(url);
        Matcher bvm = BV_RE.matcher(full);
        Matcher avm = AV_RE.matcher(full);
        Matcher pm = P_RE.matcher(full);
        String bvid = bvm.find() ? bvm.group(1) : null;
        Long aid = (bvid == null && avm.find()) ? Long.parseLong(avm.group(1)) : null;
        if (bvid == null && aid == null) {
            throw new BiliException(-1, "这不是 B 站视频链接（支持 BV 号 / av 号 / b23.tv 短链）");
        }
        Integer urlPage = pm.find() ? Integer.parseInt(pm.group(1)) : null;

        JSONObject info = apiView(bvid, aid);
        String bv = info.getString("bvid");
        JSONArray pages = info.optJSONArray("pages");
        if (pages == null || pages.length() == 0) {
            pages = new JSONArray();
            JSONObject p0 = new JSONObject();
            p0.put("cid", info.optLong("cid"));
            p0.put("page", 1);
            p0.put("part", info.optString("title", ""));
            p0.put("duration", info.optInt("duration", 0));
            pages.put(p0);
        }

        int targetP = (pageNo != null ? pageNo : (urlPage != null ? urlPage : 1));
        int idx = Math.max(0, Math.min(targetP - 1, pages.length() - 1));
        JSONObject pg = pages.getJSONObject(idx);
        long cid = pg.getLong("cid");

        JSONObject play = apiPlayurl(bv, cid, 127);
        JSONArray quals = buildQualities(play);
        JSONObject defQual = null;
        for (int i = 0; i < quals.length(); i++) {
            JSONObject q = quals.getJSONObject(i);
            if (q.optBoolean("available")) {
                defQual = q;
                break;
            }
        }
        if (defQual == null) {
            defQual = quals.length() > 0 ? quals.getJSONObject(0) : new JSONObject().put("qn", 32).put("label", "480P");
        }

        boolean multi = pages.length() > 1;
        String rawTitle = info.optString("title", "未命名");
        String title = multi ? (rawTitle + "　P" + (idx + 1) + " · " + pg.optString("part", "")) : rawTitle;
        String cover = info.optString("pic", "");
        int[] wh = whOf(pg);
        int dur = pg.optInt("duration", info.optInt("duration", 0));

        JSONArray pagesBrief = new JSONArray();
        for (int i = 0; i < pages.length(); i++) {
            JSONObject x = pages.getJSONObject(i);
            int[] xwh = whOf(x);
            JSONObject b = new JSONObject();
            b.put("page", x.optInt("page", i + 1));
            b.put("part", x.optString("part", ""));
            b.put("duration", x.optInt("duration", 0));
            b.put("width", xwh[0]);
            b.put("height", xwh[1]);
            pagesBrief.put(b);
        }

        boolean needLogin = true;
        for (int i = 0; i < quals.length(); i++) {
            JSONObject q = quals.getJSONObject(i);
            if (q.optInt("qn") >= 80 && q.optBoolean("available")) {
                needLogin = false;
                break;
            }
        }

        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("engine", "android-native");
        out.put("platform", new JSONObject().put("id", "BL").put("name", "哔哩哔哩").put("poster", "#243044"));
        out.put("url", url);
        out.put("full_url", full);
        out.put("bvid", bv);
        out.put("aid", info.optLong("aid"));
        out.put("cid", cid);
        out.put("page", idx + 1);
        out.put("pages", pagesBrief);
        out.put("width", wh[0]);
        out.put("height", wh[1]);
        out.put("title", title);
        out.put("raw_title", rawTitle);
        JSONObject owner = info.optJSONObject("owner");
        out.put("author", owner != null ? owner.optString("name", "未知 UP") : "未知 UP");
        out.put("duration", dur);
        out.put("tc", hms(dur));
        out.put("cover", cover);
        out.put("cover_url", cover.isEmpty() ? "" : "/api/img?u=" + URLEncoder.encode(cover, "UTF-8"));
        out.put("preview_url", "/api/preview?bvid=" + URLEncoder.encode(bv, "UTF-8") + "&cid=" + cid);
        out.put("quality", defQual.optString("label", "480P"));
        out.put("quality_label", defQual.optString("label", "480P"));
        out.put("default_qn", defQual.optInt("qn", 32));
        out.put("qualities", quals);
        out.put("need_login", needLogin);
        String desc = info.optString("desc", "");
        out.put("desc", desc.length() > 200 ? desc.substring(0, 200) : desc);
        return out;
    }

    private static JSONArray buildQualities(JSONObject play) throws Exception {
        JSONObject dash = play.optJSONObject("dash");
        List<Integer> have = new ArrayList<>();
        if (dash != null && dash.optJSONArray("video") != null) {
            JSONArray vids = dash.getJSONArray("video");
            for (int i = 0; i < vids.length(); i++) {
                have.add(vids.getJSONObject(i).optInt("id"));
            }
        }
        boolean hasDurl = play.optJSONArray("durl") != null && play.getJSONArray("durl").length() > 0;
        JSONArray accept = play.optJSONArray("accept_quality");
        JSONArray desc = play.optJSONArray("accept_description");

        List<JSONObject> list = new ArrayList<>();
        if (accept != null && accept.length() > 0) {
            for (int i = 0; i < accept.length(); i++) {
                int q = accept.getInt(i);
                String name = (desc != null && i < desc.length()) ? desc.optString(i, "") : "";
                String label = qnLabel(q, name);
                JSONObject o = new JSONObject();
                o.put("qn", q);
                o.put("label", label);
                o.put("desc", name.isEmpty() ? label : name);
                o.put("available", have.contains(q) || hasDurl);
                list.add(o);
            }
        } else {
            Collections.sort(have, Collections.reverseOrder());
            List<Integer> seen = new ArrayList<>();
            for (int q : have) {
                if (seen.contains(q)) continue;
                seen.add(q);
                String label = qnLabel(q, "");
                list.add(new JSONObject().put("qn", q).put("label", label).put("desc", label).put("available", true));
            }
        }
        Collections.sort(list, (a, b) -> Integer.compare(qnRank(a.optInt("qn")), qnRank(b.optInt("qn"))));
        boolean anyAvail = false;
        for (JSONObject o : list) {
            if (o.optBoolean("available")) {
                anyAvail = true;
                break;
            }
        }
        if (!anyAvail && !list.isEmpty()) {
            list.get(0).put("available", true);
        }
        return new JSONArray(list);
    }

    private static int qnRank(int qn) {
        for (int i = 0; i < QN_ORDER.length; i++) {
            if (QN_ORDER[i] == qn) return i;
        }
        return 99;
    }

    private static int[] whOf(JSONObject pg) {
        JSONObject dim = pg != null ? pg.optJSONObject("dimension") : null;
        if (dim == null) return new int[]{0, 0};
        int w = dim.optInt("width", 0);
        int h = dim.optInt("height", 0);
        int rot = dim.optInt("rotate", 0);
        if (rot == 1) return new int[]{h, w};
        return new int[]{w, h};
    }

    public static String hms(int sec) {
        sec = Math.max(0, sec);
        if (sec < 3600) {
            return String.format(Locale.ROOT, "%02d:%02d", sec / 60, sec % 60);
        }
        return String.format(Locale.ROOT, "%d:%02d:%02d", sec / 3600, (sec % 3600) / 60, sec % 60);
    }

    /**
     * Picks best matching video & audio streams from DASH.
     * Prefers H.264 (codecid 7) by default for maximum Android MediaMuxer & WebView compatibility.
     */
    public static JSONObject[] pickStreams(JSONObject play, int wantQn, String codecPref) {
        JSONObject dash = play.optJSONObject("dash");
        if (dash == null) return new JSONObject[]{null, null};
        JSONArray vids = dash.optJSONArray("video");
        if (vids == null || vids.length() == 0) return new JSONObject[]{null, null};

        List<JSONObject> all = new ArrayList<>();
        List<JSONObject> exact = new ArrayList<>();
        List<JSONObject> lower = new ArrayList<>();
        for (int i = 0; i < vids.length(); i++) {
            JSONObject v = vids.optJSONObject(i);
            if (v == null) continue;
            all.add(v);
            int id = v.optInt("id", 0);
            if (id == wantQn) exact.add(v);
            else if (id <= wantQn) lower.add(v);
        }
        List<JSONObject> pool = !exact.isEmpty() ? exact : (!lower.isEmpty() ? lower : all);
        int maxQn = -1;
        for (JSONObject v : pool) {
            maxQn = Math.max(maxQn, v.optInt("id", 0));
        }
        final int targetQn = maxQn;
        List<JSONObject> bestQnPool = new ArrayList<>();
        for (JSONObject v : pool) {
            if (v.optInt("id", 0) == targetQn) bestQnPool.add(v);
        }

        JSONObject bestVideo = Collections.max(bestQnPool, (a, b) -> {
            int ra = codecRank(a.optInt("codecid", 7), codecPref);
            int rb = codecRank(b.optInt("codecid", 7), codecPref);
            if (ra != rb) return Integer.compare(ra, rb);
            return Long.compare(a.optLong("bandwidth", 0), b.optLong("bandwidth", 0));
        });

        JSONArray auds = dash.optJSONArray("audio");
        JSONObject bestAudio = null;
        if (auds != null && auds.length() > 0) {
            List<JSONObject> audioPool = new ArrayList<>();
            for (int i = 0; i < auds.length(); i++) {
                JSONObject a = auds.optJSONObject(i);
                if (a != null) audioPool.add(a);
            }
            if (!audioPool.isEmpty()) {
                bestAudio = Collections.max(audioPool, (a, b) -> {
                    // Prefer standard AAC (30280/30232/30216) over Dolby/FLAC for MediaMuxer reliability
                    int pa = (a.optInt("id", 0) == 30250 || a.optInt("id", 0) == 30251) ? 0 : 1;
                    int pb = (b.optInt("id", 0) == 30250 || b.optInt("id", 0) == 30251) ? 0 : 1;
                    if (pa != pb) return Integer.compare(pa, pb);
                    return Long.compare(a.optLong("bandwidth", 0), b.optLong("bandwidth", 0));
                });
            }
        }
        return new JSONObject[]{bestVideo, bestAudio};
    }

    private static int codecRank(int codecid, String pref) {
        if ("hevc".equalsIgnoreCase(pref)) {
            if (codecid == 12) return 3;
            if (codecid == 7) return 2;
            return 1;
        }
        if ("auto".equalsIgnoreCase(pref)) {
            return 1;
        }
        // Default "avc": H.264 first (7), then HEVC (12), then AV1 (13)
        if (codecid == 7) return 3;
        if (codecid == 12) return 2;
        return 1;
    }

    public JSONObject loginState() {
        String cookie = store.getCookie();
        JSONObject out = new JSONObject();
        try {
            if (cookie.isEmpty()) {
                return out.put("isLogin", false).put("uname", "").put("vip", false).put("reason", "未设置 Cookie");
            }
            JSONObject d = httpJson("https://api.bilibili.com/x/web-interface/nav", null, cookie);
            JSONObject data = d.optJSONObject("data");
            if (data == null) data = new JSONObject();
            boolean isLogin = data.optBoolean("isLogin", false);
            out.put("isLogin", isLogin);
            out.put("uname", data.optString("uname", ""));
            out.put("vip", data.optInt("vipStatus", 0) == 1);
            if (data.has("mid")) out.put("mid", data.optLong("mid"));
            out.put("reason", isLogin ? "" : "Cookie 无效或已过期");
            return out;
        } catch (Exception e) {
            try {
                String msg = e.getMessage() == null ? "网络错误" : e.getMessage();
                if (msg.length() > 80) msg = msg.substring(0, 80);
                out.put("isLogin", false).put("uname", "").put("vip", false).put("reason", "检测失败：" + msg);
            } catch (Exception ignored) {}
            return out;
        }
    }

    public JSONObject qrGenerate() throws Exception {
        Map<String, String> params = Collections.singletonMap("source", "main-fe-header");
        JSONObject d = httpJson("https://passport.bilibili.com/x/passport-login/web/qrcode/generate", params, "");
        if (d.optInt("code", -1) != 0) {
            throw new BiliException(d.optInt("code", -1), d.optString("message", "生成登录二维码失败"));
        }
        JSONObject data = d.optJSONObject("data");
        String key = data != null ? data.optString("qrcode_key", "") : "";
        String url = data != null ? data.optString("url", "") : "";
        if (key.isEmpty() || url.isEmpty()) {
            throw new BiliException(-1, "登录接口没返回二维码");
        }
        qrCache.put(key, new CacheEntry<>(System.currentTimeMillis(), url));
        return new JSONObject()
                .put("ok", true)
                .put("key", key)
                .put("url", url)
                .put("svg", "/api/login/qr.svg?key=" + URLEncoder.encode(key, "UTF-8"));
    }

    public String getQrUrl(String key) {
        CacheEntry<String> ce = qrCache.get(key);
        if (ce == null) return null;
        if ((System.currentTimeMillis() - ce.ts) > 600_000L) {
            qrCache.remove(key);
            return null;
        }
        return ce.value;
    }

    public JSONObject qrPoll(String key) throws Exception {
        if (key == null || key.isEmpty()) {
            return new JSONObject().put("ok", false).put("error", "缺少 key");
        }
        String pollUrl = "https://passport.bilibili.com/x/passport-login/web/qrcode/poll?qrcode_key="
                + URLEncoder.encode(key, "UTF-8") + "&source=main-fe-header";
        HttpURLConnection conn = null;
        byte[] raw;
        List<String> setCookies = new ArrayList<>();
        try {
            conn = (HttpURLConnection) new URL(pollUrl).openConnection();
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(15000);
            for (Map.Entry<String, String> e : apiHeaders("").entrySet()) {
                conn.setRequestProperty(e.getKey(), e.getValue());
            }
            int code = conn.getResponseCode();
            InputStream is = (code >= 400) ? conn.getErrorStream() : conn.getInputStream();
            raw = decompress(readAll(is), conn.getContentEncoding());
            for (Map.Entry<String, List<String>> h : conn.getHeaderFields().entrySet()) {
                if ("Set-Cookie".equalsIgnoreCase(h.getKey()) && h.getValue() != null) {
                    setCookies.addAll(h.getValue());
                }
            }
        } finally {
            if (conn != null) conn.disconnect();
        }

        JSONObject d = new JSONObject(new String(raw, StandardCharsets.UTF_8));
        JSONObject data = d.optJSONObject("data");
        if (data == null) data = new JSONObject();
        int code = data.optInt("code", 86101);
        String status;
        switch (code) {
            case 0: status = "confirmed"; break;
            case 86038: status = "expired"; break;
            case 86090: status = "scanned"; break;
            default: status = "waiting"; break;
        }
        JSONObject out = new JSONObject()
                .put("ok", true)
                .put("status", status)
                .put("code", code)
                .put("message", data.optString("message", ""));
        if ("confirmed".equals(status)) {
            List<String> pairs = new ArrayList<>();
            for (String sc : setCookies) {
                String nv = sc.split(";", 2)[0].trim();
                if (nv.contains("=")) pairs.add(nv);
            }
            String cookie = join("; ", pairs);
            if (!cookie.contains("SESSDATA=")) {
                out.put("ok", false);
                out.put("error", "登录成功但没拿到 SESSDATA，可能被风控");
                return out;
            }
            store.saveSettings(new JSONObject().put("cookie", cookie));
            playCache.clear();
            out.put("login", loginState());
            out.put("saved", true);
            qrCache.remove(key);
        }
        return out;
    }

    public JSONObject logout() {
        try {
            store.saveSettings(new JSONObject().put("cookie", ""));
            playCache.clear();
        } catch (Exception ignored) {}
        return loginState();
    }

    public String fetchSubtitleSrt(String bvid, long cid, long aid) throws Exception {
        Map<String, String> params = new LinkedHashMap<>();
        params.put("bvid", bvid);
        params.put("cid", String.valueOf(cid));
        if (aid > 0) params.put("aid", String.valueOf(aid));
        JSONObject data = httpJson("https://api.bilibili.com/x/player/v2", params, null);
        JSONObject d = data.optJSONObject("data");
        JSONObject sub = d != null ? d.optJSONObject("subtitle") : null;
        JSONArray items = sub != null ? sub.optJSONArray("subtitles") : null;
        if (items == null || items.length() == 0) {
            throw new BiliException(-1, "这个视频没有可用字幕（B 站字幕多数需要登录 Cookie）");
        }
        JSONObject chosen = items.getJSONObject(0);
        for (int i = 0; i < items.length(); i++) {
            JSONObject it = items.getJSONObject(i);
            if (it.optString("lan", "").startsWith("zh")) {
                chosen = it;
                break;
            }
        }
        String subUrl = chosen.optString("subtitle_url", "");
        if (subUrl.startsWith("//")) subUrl = "https:" + subUrl;
        if (!subUrl.startsWith("http")) throw new BiliException(-1, "字幕地址无效");
        byte[] raw = httpGetBytes(subUrl, apiHeaders(null), 25000, 2);
        JSONObject body = new JSONObject(new String(raw, StandardCharsets.UTF_8));
        JSONArray cues = body.optJSONArray("body");
        if (cues == null || cues.length() == 0) throw new BiliException(-1, "字幕内容为空");

        StringBuilder sb = new StringBuilder();
        int idx = 1;
        for (int i = 0; i < cues.length(); i++) {
            JSONObject cue = cues.getJSONObject(i);
            double start = cue.optDouble("from", 0);
            double end = cue.optDouble("to", start + 2);
            String text = cue.optString("content", "").replace("-->", "→").trim();
            if (text.isEmpty()) continue;
            if (sb.length() > 0) sb.append("\n\n");
            sb.append(idx++).append("\n")
              .append(srtStamp(start)).append(" --> ").append(srtStamp(end)).append("\n")
              .append(text);
        }
        if (sb.length() == 0) throw new BiliException(-1, "字幕内容为空");
        return sb.append("\n").toString();
    }

    private static String srtStamp(double seconds) {
        long ms = Math.max(0L, (long) (seconds * 1000.0));
        long hh = ms / 3600000L; ms %= 3600000L;
        long mm = ms / 60000L; ms %= 60000L;
        long ss = ms / 1000L; ms %= 1000L;
        return String.format(Locale.ROOT, "%02d:%02d:%02d,%03d", hh, mm, ss, ms);
    }

    public static String md5(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] dig = md.digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(32);
            for (byte b : dig) {
                sb.append(String.format(Locale.ROOT, "%02x", b & 0xFF));
            }
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    private static String join(String sep, List<String> items) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < items.size(); i++) {
            if (i > 0) sb.append(sep);
            sb.append(items.get(i));
        }
        return sb.toString();
    }
}
