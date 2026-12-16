package com.dsh.bilicrawler;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Multi-platform video extractor for Douyin (DY), Xiaohongshu (XHS),
 * Kuaishou (KS), Weibo (WB), and YouTube (YT), using pure Java HTTP/JSON.
 */
public final class PlatformExtractor {

    public static final class StreamOption {
        public final int qn;
        public final String label;
        public final String videoUrl;
        public final String audioUrl;
        public final int width;
        public final int height;

        public StreamOption(int qn, String label, String videoUrl, String audioUrl, int width, int height) {
            this.qn = qn;
            this.label = label;
            this.videoUrl = videoUrl;
            this.audioUrl = audioUrl;
            this.width = width;
            this.height = height;
        }
    }

    public static final class ParsedMedia {
        public final String key;
        public final String platId;
        public final String platName;
        public final String mediaId;
        public final String url;
        public final String title;
        public final String author;
        public final int duration;
        public final String cover;
        public final String desc;
        public final String previewUrl;
        public final List<StreamOption> streams;
        public final Map<String, String> downloadHeaders;
        public final long ts = System.currentTimeMillis();

        public ParsedMedia(String key, String platId, String platName, String mediaId,
                           String url, String title, String author, int duration,
                           String cover, String desc, String previewUrl,
                           List<StreamOption> streams, Map<String, String> downloadHeaders) {
            this.key = key;
            this.platId = platId;
            this.platName = platName;
            this.mediaId = mediaId;
            this.url = url;
            this.title = title;
            this.author = author;
            this.duration = duration;
            this.cover = cover;
            this.desc = desc;
            this.previewUrl = previewUrl;
            this.streams = streams;
            this.downloadHeaders = downloadHeaders;
        }

        public StreamOption pick(int wantQn) {
            if (streams == null || streams.isEmpty()) return null;
            for (StreamOption s : streams) {
                if (s.qn == wantQn) return s;
            }
            for (StreamOption s : streams) {
                if (s.qn <= wantQn) return s;
            }
            return streams.get(0);
        }

        public JSONObject toApiJson() throws Exception {
            StreamOption def = streams.isEmpty() ? null : streams.get(0);
            JSONArray quals = new JSONArray();
            for (StreamOption s : streams) {
                quals.put(new JSONObject()
                        .put("qn", s.qn)
                        .put("label", s.label)
                        .put("desc", s.label)
                        .put("available", true));
            }
            JSONObject out = new JSONObject();
            out.put("ok", true);
            out.put("engine", "multi-extractor");
            out.put("media_key", key);
            out.put("platform", new JSONObject().put("id", platId).put("name", platName).put("poster", "#1e293b"));
            out.put("url", url);
            out.put("full_url", url);
            out.put("bvid", mediaId);
            out.put("page", 1);
            out.put("pages", new JSONArray());
            out.put("width", def != null ? def.width : 0);
            out.put("height", def != null ? def.height : 0);
            out.put("title", title);
            out.put("raw_title", title);
            out.put("author", author.isEmpty() ? platName + " 作者" : author);
            out.put("duration", duration);
            out.put("tc", BiliClient.hms(duration));
            out.put("cover", cover);
            out.put("cover_url", cover.isEmpty() ? "" : "/api/img?u=" + URLEncoder.encode(cover, "UTF-8")
                    + "&ref=" + URLEncoder.encode(downloadHeaders.getOrDefault("Referer", ""), "UTF-8"));
            out.put("preview_url", "/api/preview?key=" + URLEncoder.encode(key, "UTF-8"));
            out.put("quality", def != null ? def.label : "高清");
            out.put("quality_label", def != null ? def.label : "高清");
            out.put("default_qn", def != null ? def.qn : 80);
            out.put("qualities", quals);
            out.put("need_login", false);
            out.put("desc", desc.length() > 200 ? desc.substring(0, 200) : desc);
            return out;
        }
    }

    private static final Pattern URL_RE = Pattern.compile("https?://[^\\s\\u4e00-\\u9fff\"'<>]+", Pattern.CASE_INSENSITIVE);
    private static final Pattern BV_RE = Pattern.compile("(BV[0-9A-Za-z]{10})");
    private static final Pattern AV_RE = Pattern.compile("(?:^|[/?=&])av(\\d+)", Pattern.CASE_INSENSITIVE);

    private final SettingsStore store;
    private final Map<String, ParsedMedia> cache = Collections.synchronizedMap(
            new LinkedHashMap<String, ParsedMedia>(40, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, ParsedMedia> eldest) {
                    return size() > 40;
                }
            });

    public PlatformExtractor(SettingsStore store) {
        this.store = store;
    }

    public static String extractUrl(String raw) {
        if (raw == null) return "";
        Matcher m = URL_RE.matcher(raw.trim());
        if (m.find()) {
            return m.group(0).replaceAll("[)。，,、）】\\]>\"']+$", "");
        }
        if (BV_RE.matcher(raw).find() || AV_RE.matcher(raw).find()) {
            return raw.trim();
        }
        return "";
    }

    public static String detectPlatform(String urlOrRaw) {
        if (urlOrRaw == null) return null;
        String lower = urlOrRaw.toLowerCase(Locale.ROOT);
        if (BV_RE.matcher(urlOrRaw).find() || AV_RE.matcher(urlOrRaw).find()
                || lower.contains("bilibili.com") || lower.contains("b23.tv") || lower.contains("bili2233")) {
            return "BL";
        }
        if (lower.contains("douyin.com") || lower.contains("iesdouyin.com")) return "DY";
        if (lower.contains("xiaohongshu.com") || lower.contains("xhslink.com")) return "XHS";
        if (lower.contains("kuaishou.com") || lower.contains("gifshow.com") || lower.contains("chenzhongtech.com")) return "KS";
        if (lower.contains("weibo.com") || lower.contains("weibo.cn") || lower.contains("t.cn")) return "WB";
        if (lower.contains("youtube.com") || lower.contains("youtu.be")) return "YT";
        return null;
    }

    public ParsedMedia getCached(String key) {
        if (key == null || key.isEmpty()) return null;
        ParsedMedia pm = cache.get(key);
        if (pm == null) return null;
        if ((System.currentTimeMillis() - pm.ts) > 600_000L) {
            cache.remove(key);
            return null;
        }
        return pm;
    }

    public ParsedMedia parse(String raw) throws Exception {
        String url = extractUrl(raw);
        if (url.isEmpty()) throw new BiliClient.BiliException(-1, "没有找到有效链接");
        String plat = detectPlatform(url);
        if (plat == null) throw new BiliClient.BiliException(-1, "暂不支持该链接所在平台");

        ParsedMedia pm;
        switch (plat) {
            case "DY": pm = parseDouyin(url); break;
            case "XHS": pm = parseXhs(url); break;
            case "KS": pm = parseKuaishou(url); break;
            case "WB": pm = parseWeibo(url); break;
            case "YT": pm = parseYoutube(url); break;
            default: throw new BiliClient.BiliException(-1, "不支持的平台：" + plat);
        }
        cache.put(pm.key, pm);
        return pm;
    }

    // ───────────────────────── Douyin ─────────────────────────
    private ParsedMedia parseDouyin(String url) throws Exception {
        String finalUrl = followRedirects(url, BiliClient.UA_MB, store.getPlatformCookie("DY"));
        String awemeId = firstGroup(finalUrl, "(?:/video/|/note/|modal_id=|aweme_id=)(\\d+)");
        if (awemeId.isEmpty()) {
            awemeId = firstGroup(url, "(?:/video/|/note/)(\\d+)");
        }

        String shareHtml = "";
        if (!awemeId.isEmpty()) {
            try {
                Map<String, String> h = headers(BiliClient.UA_MB, "https://www.iesdouyin.com/", store.getPlatformCookie("DY"));
                shareHtml = httpGetText("https://www.iesdouyin.com/share/video/" + awemeId + "/", h);
            } catch (Exception ignored) {}
        }
        if (shareHtml.isEmpty() || (!shareHtml.contains("_ROUTER_DATA") && !shareHtml.contains("RENDER_DATA"))) {
            Map<String, String> h = headers(BiliClient.UA_MB, "https://www.douyin.com/", store.getPlatformCookie("DY"));
            shareHtml = httpGetText(finalUrl, h);
        }

        JSONObject root = extractDouyinJson(shareHtml);
        JSONObject item = findDouyinItem(root);
        if (item == null) {
            throw new BiliClient.BiliException(-1, "未能从抖音页面解析出视频数据（可能触发了验证码或作品已删除）");
        }

        String id = item.optString("aweme_id", awemeId.isEmpty() ? "dy" : awemeId);
        String title = item.optString("desc", "").trim();
        if (title.isEmpty()) title = "抖音视频 " + id;
        JSONObject authorObj = item.optJSONObject("author");
        String author = authorObj != null ? authorObj.optString("nickname", "") : "";
        JSONObject video = item.optJSONObject("video");
        if (video == null) {
            throw new BiliClient.BiliException(-1, "该抖音作品不是视频类型（可能是纯图文）");
        }

        String cover = firstUrlFromObj(video.optJSONObject("cover"));
        if (cover.isEmpty()) cover = firstUrlFromObj(video.optJSONObject("origin_cover"));
        int dur = Math.max(0, video.optInt("duration", 0) / 1000);
        int vw = video.optInt("width", 0);
        int vh = video.optInt("height", 0);

        List<StreamOption> streams = new ArrayList<>();
        JSONArray bitRates = video.optJSONArray("bit_rate");
        if (bitRates != null) {
            List<JSONObject> sorted = new ArrayList<>();
            for (int i = 0; i < bitRates.length(); i++) {
                JSONObject br = bitRates.optJSONObject(i);
                if (br != null) sorted.add(br);
            }
            Collections.sort(sorted, (a, b) -> Long.compare(b.optLong("bit_rate", 0), a.optLong("bit_rate", 0)));
            for (int i = 0; i < sorted.size(); i++) {
                JSONObject br = sorted.get(i);
                JSONObject pa = br.optJSONObject("play_addr");
                String u = cleanDouyinUrl(firstUrlFromObj(pa));
                if (u.isEmpty()) continue;
                int h = pa != null ? pa.optInt("height", vh) : vh;
                int w = pa != null ? pa.optInt("width", vw) : vw;
                String gear = br.optString("gear_name", "");
                int qn = mapHeightToQn(Math.min(w > 0 ? w : 1080, h > 0 ? h : 1080));
                String lbl = labelFromHeight(w, h, gear);
                if (!hasLabel(streams, lbl)) {
                    streams.add(new StreamOption(qn, lbl, u, "", w, h));
                }
            }
        }
        String fallbackPlay = cleanDouyinUrl(firstUrlFromObj(video.optJSONObject("play_addr")));
        if (streams.isEmpty() && !fallbackPlay.isEmpty()) {
            streams.add(new StreamOption(80, "无水印原画", fallbackPlay, "", vw, vh));
        }
        if (streams.isEmpty()) {
            throw new BiliClient.BiliException(-1, "未找到可用的抖音无水印播放地址");
        }

        Map<String, String> dlHeaders = headers(BiliClient.UA_MB, "https://www.iesdouyin.com/", "");
        return new ParsedMedia("DY:" + id, "DY", "抖音", id, url, title, author, dur,
                cover, title, streams.get(0).videoUrl, streams, dlHeaders);
    }

    private static JSONObject extractDouyinJson(String html) throws Exception {
        String raw = firstGroup(html, "window\\._ROUTER_DATA\\s*=\\s*(\\{.*?\\})\\s*;?\\s*</script>");
        if (!raw.isEmpty()) return new JSONObject(raw);
        String render = firstGroup(html, "<script\\s+id=\"RENDER_DATA\"[^>]*>(.*?)</script>");
        if (!render.isEmpty()) {
            return new JSONObject(URLDecoder.decode(render, "UTF-8"));
        }
        throw new BiliClient.BiliException(-1, "抖音页面结构未匹配到视频数据");
    }

    private static JSONObject findDouyinItem(JSONObject root) {
        if (root == null) return null;
        JSONObject loader = root.optJSONObject("loaderData");
        if (loader != null) {
            Iterator<String> keys = loader.keys();
            while (keys.hasNext()) {
                JSONObject val = loader.optJSONObject(keys.next());
                if (val == null) continue;
                JSONObject res = val.optJSONObject("videoInfoRes");
                JSONArray items = res != null ? res.optJSONArray("item_list") : null;
                if (items != null && items.length() > 0) {
                    return items.optJSONObject(0);
                }
            }
        }
        JSONObject app = root.optJSONObject("app");
        JSONObject appRes = app != null ? app.optJSONObject("videoInfoRes") : null;
        if (appRes != null) {
            JSONArray list = appRes.optJSONArray("item_list");
            if (list != null && list.length() > 0) return list.optJSONObject(0);
        }
        return null;
    }

    private static String cleanDouyinUrl(String u) {
        if (u == null) return "";
        return u.replace("/playwm/", "/play/");
    }

    // ───────────────────────── Xiaohongshu ─────────────────────────
    private ParsedMedia parseXhs(String url) throws Exception {
        String cookie = store.getPlatformCookie("XHS");
        String finalUrl = followRedirects(url, BiliClient.UA_MB, cookie);
        String noteId = firstGroup(finalUrl, "/(?:explore|discovery/item|item)/([a-zA-Z0-9]+)");

        JSONObject note = null;
        // 1. Mobile UA returns noteData.data.noteData on /discovery/item/... without needing login
        try {
            Map<String, String> mh = headers(BiliClient.UA_MB, "https://www.xiaohongshu.com/", cookie);
            String mHtml = httpGetText(finalUrl, mh);
            note = extractXhsNoteFromHtml(mHtml, noteId);
        } catch (Exception ignored) {}

        // 2. Fallback: PC UA on /explore/<id> (with optional xhs_cookie)
        if (note == null) {
            try {
                String pcUrl = finalUrl.contains("/discovery/item/")
                        ? finalUrl.replace("/discovery/item/", "/explore/")
                        : finalUrl;
                Map<String, String> ph = headers(BiliClient.UA_PC, "https://www.xiaohongshu.com/", cookie);
                String pHtml = httpGetText(pcUrl, ph);
                note = extractXhsNoteFromHtml(pHtml, noteId);
            } catch (Exception ignored) {}
        }

        if (note == null) {
            throw new BiliClient.BiliException(-1, "未能读取小红书笔记详情（可尝试在设置填入小红书 Cookie）");
        }

        String id = note.optString("noteId", noteId.isEmpty() ? "xhs" : noteId);
        String title = note.optString("title", "").trim();
        String desc = note.optString("desc", "").trim();
        if (title.isEmpty()) title = desc.isEmpty() ? ("小红书视频 " + id) : desc;
        JSONObject user = note.optJSONObject("user");
        String author = user != null ? user.optString("nickName", user.optString("nickname", "")) : "";

        String cover = "";
        JSONArray imgs = note.optJSONArray("imageList");
        if (imgs != null && imgs.length() > 0) {
            JSONObject img0 = imgs.optJSONObject(0);
            if (img0 != null) {
                cover = img0.optString("urlDefault", img0.optString("url", ""));
                if (cover.isEmpty() && img0.optJSONArray("infoList") != null && img0.getJSONArray("infoList").length() > 0) {
                    cover = img0.getJSONArray("infoList").getJSONObject(0).optString("url", "");
                }
            }
        }
        if (cover.isEmpty() && note.optJSONObject("cover") != null) {
            cover = note.getJSONObject("cover").optString("url", "");
        }
        cover = forceHttps(cover);

        JSONObject video = note.optJSONObject("video");
        if (video == null) {
            throw new BiliClient.BiliException(-1, "该小红书笔记为图文笔记，不包含视频流");
        }
        JSONObject media = video.optJSONObject("media");
        JSONObject stream = media != null ? media.optJSONObject("stream") : null;
        int dur = 0;
        if (media != null && media.optJSONObject("video") != null) {
            dur = media.getJSONObject("video").optInt("duration", 0);
        }
        if (dur <= 0 && video.optJSONObject("capa") != null) {
            dur = video.getJSONObject("capa").optInt("duration", 0);
        }

        List<StreamOption> streams = new ArrayList<>();
        if (stream != null) {
            for (String codec : new String[]{"h264", "h265", "av1"}) {
                JSONArray arr = stream.optJSONArray(codec);
                if (arr == null) continue;
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject s = arr.optJSONObject(i);
                    if (s == null) continue;
                    String u = forceHttps(s.optString("masterUrl", ""));
                    if (u.isEmpty() && s.optJSONArray("backupUrls") != null && s.getJSONArray("backupUrls").length() > 0) {
                        u = forceHttps(s.getJSONArray("backupUrls").optString(0, ""));
                    }
                    if (u.isEmpty()) continue;
                    int vw = s.optInt("width", 0);
                    int vh = s.optInt("height", 0);
                    String lbl = labelFromHeight(vw, vh, codec.toUpperCase(Locale.ROOT));
                    int qn = mapHeightToQn(Math.min(vw > 0 ? vw : 1080, vh > 0 ? vh : 1080));
                    if (!hasLabel(streams, lbl)) {
                        streams.add(new StreamOption(qn, lbl, u, "", vw, vh));
                    }
                }
            }
        }
        if (streams.isEmpty()) {
            throw new BiliClient.BiliException(-1, "未能从小红书笔记提取出视频直链");
        }
        Map<String, String> dlHeaders = headers(BiliClient.UA_MB, "https://www.xiaohongshu.com/", "");
        return new ParsedMedia("XHS:" + id, "XHS", "小红书", id, url, title, author, dur,
                cover, desc, streams.get(0).videoUrl, streams, dlHeaders);
    }

    private static JSONObject extractXhsNoteFromHtml(String html, String noteId) {
        try {
            String rawState = firstGroup(html, "window\\.__INITIAL_STATE__\\s*=\\s*(\\{.*?\\})\\s*</script>");
            if (rawState.isEmpty()) rawState = firstGroup(html, "window\\.__INITIAL_STATE__\\s*=\\s*(\\{.*\\})");
            if (rawState.isEmpty()) return null;
            rawState = rawState.replaceAll("\\bundefined\\b", "null");
            JSONObject root = new JSONObject(rawState);

            // Mobile SSR path: noteData.data.noteData
            JSONObject ndWrap = root.optJSONObject("noteData");
            if (ndWrap != null) {
                JSONObject ndData = ndWrap.optJSONObject("data");
                JSONObject nd = ndData != null ? ndData.optJSONObject("noteData") : null;
                if (nd != null && (nd.has("noteId") || nd.has("video") || nd.has("imageList"))) {
                    return nd;
                }
            }

            // PC SSR path: note.noteDetailMap[id].note
            JSONObject noteSection = root.optJSONObject("note");
            JSONObject map = noteSection != null ? noteSection.optJSONObject("noteDetailMap") : null;
            if (map != null) {
                if (!noteId.isEmpty() && map.optJSONObject(noteId) != null) {
                    JSONObject n = map.getJSONObject(noteId).optJSONObject("note");
                    if (n != null) return n;
                }
                Iterator<String> it = map.keys();
                while (it.hasNext()) {
                    JSONObject entry = map.optJSONObject(it.next());
                    if (entry != null && entry.optJSONObject("note") != null) {
                        return entry.getJSONObject("note");
                    }
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    // ───────────────────────── Kuaishou ─────────────────────────
    private ParsedMedia parseKuaishou(String url) throws Exception {
        String cookie = store.getPlatformCookie("KS");
        String finalUrl = followRedirects(url, BiliClient.UA_PC, cookie);
        String photoId = firstGroup(finalUrl, "(?:/short-video/|/fw/photo/|photoId=)([a-zA-Z0-9_-]+)");
        if (photoId.isEmpty()) {
            photoId = firstGroup(url, "(?:/short-video/|/fw/photo/)([a-zA-Z0-9_-]+)");
        }

        JSONObject photo = null;
        String author = "";
        if (!photoId.isEmpty()) {
            try {
                JSONObject vars = new JSONObject()
                        .put("photoId", photoId)
                        .put("page", "detail")
                        .put("webPageArea", "profilexxnull");
                JSONObject payload = new JSONObject()
                        .put("operationName", "visionVideoDetail")
                        .put("variables", vars)
                        .put("query", "query visionVideoDetail($photoId: String, $type: String, $page: String, $webPageArea: String) "
                                + "{ visionVideoDetail(photoId: $photoId, type: $type, page: $page, webPageArea: $webPageArea) "
                                + "{ status type author { id name } photo { id duration caption coverUrl photoUrl mainMvUrls { url } } } }");
                String ksCookie = cookie.isEmpty() ? "kpf=PC_WEB; kpn=KUAISHOU_VISION; clientid=3" : cookie;
                Map<String, String> h = headers(BiliClient.UA_PC, "https://video.kuaishou.com/", ksCookie);
                String resp = httpPostJson("https://video.kuaishou.com/graphql", payload.toString(), h);
                JSONObject resJson = new JSONObject(resp);
                JSONObject detail = resJson.optJSONObject("data") != null
                        ? resJson.getJSONObject("data").optJSONObject("visionVideoDetail") : null;
                if (detail != null && detail.optJSONObject("photo") != null) {
                    photo = detail.getJSONObject("photo");
                    if (detail.optJSONObject("author") != null) {
                        author = detail.getJSONObject("author").optString("name", "");
                    }
                }
            } catch (Exception ignored) {}
        }

        if (photo == null) {
            Map<String, String> h = headers(BiliClient.UA_PC, "https://www.kuaishou.com/", cookie);
            String html = httpGetText(finalUrl, h);
            String apollo = firstGroup(html, "window\\.__APOLLO_STATE__\\s*=\\s*(\\{.*?\\})\\s*;?\\s*</script>");
            if (!apollo.isEmpty()) {
                JSONObject root = new JSONObject(apollo);
                JSONObject defaultClient = root.optJSONObject("defaultClient");
                if (defaultClient != null) {
                    Iterator<String> it = defaultClient.keys();
                    while (it.hasNext()) {
                        String k = it.next();
                        if (k.startsWith("VisionVideoDetailPhoto:") || k.startsWith("PhotoEntity:")) {
                            photo = defaultClient.optJSONObject(k);
                            break;
                        }
                    }
                }
            }
        }

        if (photo == null) {
            throw new BiliClient.BiliException(-1, "未能从快手页面提取视频（可能触发了滑块验证，可在设置填入快手 Cookie）");
        }

        String id = photo.optString("id", photoId.isEmpty() ? "ks" : photoId);
        String title = photo.optString("caption", "").trim();
        if (title.isEmpty()) title = "快手视频 " + id;
        String cover = forceHttps(photo.optString("coverUrl", ""));
        int dur = Math.max(0, photo.optInt("duration", 0) / 1000);

        List<StreamOption> streams = new ArrayList<>();
        String pUrl = forceHttps(photo.optString("photoUrl", ""));
        if (!pUrl.isEmpty()) {
            streams.add(new StreamOption(80, "无水印原画", pUrl, "", 0, 0));
        }
        JSONArray mv = photo.optJSONArray("mainMvUrls");
        if (mv != null && mv.length() > 0 && streams.isEmpty()) {
            String u = forceHttps(mv.getJSONObject(0).optString("url", ""));
            if (!u.isEmpty()) streams.add(new StreamOption(80, "高清", u, "", 0, 0));
        }
        if (streams.isEmpty()) {
            throw new BiliClient.BiliException(-1, "快手响应中未包含播放地址");
        }
        Map<String, String> dlHeaders = headers(BiliClient.UA_PC, "https://www.kuaishou.com/", "");
        return new ParsedMedia("KS:" + id, "KS", "快手", id, url, title, author, dur,
                cover, title, streams.get(0).videoUrl, streams, dlHeaders);
    }

    // ───────────────────────── Weibo ─────────────────────────
    private ParsedMedia parseWeibo(String url) throws Exception {
        String cookie = store.getPlatformCookie("WB");
        String finalUrl = followRedirects(url, BiliClient.UA_PC, cookie);
        String fid = firstGroup(finalUrl, "(?:fid=|/show/|object_id=)(1034:\\d+)");

        if (!fid.isEmpty()) {
            try {
                String compUrl = "https://h5.video.weibo.com/api/component?page=" + URLEncoder.encode("/show/" + fid, "UTF-8");
                String dataParam = new JSONObject()
                        .put("Component_Play_Playinfo", new JSONObject().put("oid", fid))
                        .toString();
                Map<String, String> h = headers(BiliClient.UA_PC, "https://h5.video.weibo.com/show/" + fid, cookie);
                h.put("X-Requested-With", "XMLHttpRequest");
                String resp = httpPostForm(compUrl, Collections.singletonMap("data", dataParam), h);
                JSONObject root = new JSONObject(resp);
                JSONObject info = root.optJSONObject("data") != null
                        ? root.getJSONObject("data").optJSONObject("Component_Play_Playinfo") : null;
                if (info != null && info.optJSONObject("urls") != null) {
                    String title = info.optString("title", "微博视频 " + fid).trim();
                    String author = info.optString("author", "");
                    String cover = forceHttps(info.optString("cover_image", ""));
                    int dur = info.optInt("duration", 0);
                    JSONObject urls = info.getJSONObject("urls");
                    List<StreamOption> streams = new ArrayList<>();
                    Iterator<String> it = urls.keys();
                    while (it.hasNext()) {
                        String lbl = it.next();
                        String u = forceHttps(urls.optString(lbl, ""));
                        if (u.isEmpty()) continue;
                        int qn = lbl.contains("1080") ? 80 : (lbl.contains("720") ? 64 : (lbl.contains("480") ? 32 : 16));
                        streams.add(new StreamOption(qn, lbl, u, "", 0, 0));
                    }
                    Collections.sort(streams, (a, b) -> Integer.compare(b.qn, a.qn));
                    if (!streams.isEmpty()) {
                        Map<String, String> dlH = headers(BiliClient.UA_PC, "https://weibo.com/", "");
                        return new ParsedMedia("WB:" + fid, "WB", "微博", fid.replace(":", "_"),
                                url, title, author, dur, cover, title, streams.get(0).videoUrl, streams, dlH);
                    }
                }
            } catch (Exception ignored) {}
        }

        String mid = firstGroup(finalUrl, "(?:/detail/|/status/|weibo\\.com/\\d+/)([A-Za-z0-9]+)");
        if (mid.isEmpty()) mid = firstGroup(url, "(?:/detail/|/status/|weibo\\.com/\\d+/)([A-Za-z0-9]+)");
        if (mid.isEmpty()) {
            throw new BiliClient.BiliException(-1, "未从链接中识别出微博视频 ID");
        }

        JSONObject status = null;
        try {
            Map<String, String> h = headers(BiliClient.UA_MB, "https://m.weibo.cn/", cookie);
            h.put("X-Requested-With", "XMLHttpRequest");
            JSONObject r = new JSONObject(httpGetText("https://m.weibo.cn/statuses/show?id=" + mid, h));
            if (r.optInt("ok", 0) == 1) status = r.optJSONObject("data");
        } catch (Exception ignored) {}

        if (status == null) {
            try {
                Map<String, String> h = headers(BiliClient.UA_PC, "https://weibo.com/", cookie);
                h.put("X-Requested-With", "XMLHttpRequest");
                JSONObject r = new JSONObject(httpGetText("https://weibo.com/ajax/statuses/show?id=" + mid, h));
                if (r.has("page_info") || r.has("text_raw")) status = r;
            } catch (Exception ignored) {}
        }

        if (status == null || status.optJSONObject("page_info") == null) {
            throw new BiliClient.BiliException(-1, "未能读取微博视频信息（可能需要填写微博 Cookie）");
        }

        JSONObject pageInfo = status.getJSONObject("page_info");
        JSONObject mediaInfo = pageInfo.optJSONObject("media_info");
        if (mediaInfo == null) {
            throw new BiliClient.BiliException(-1, "该条微博不包含视频内容");
        }
        String title = status.optString("text_raw", "").replaceAll("<[^>]+>", " ").replaceAll("\\s+", " ").trim();
        if (title.isEmpty()) title = pageInfo.optString("title", "微博视频 " + mid);
        if (title.length() > 80) title = title.substring(0, 80);
        JSONObject user = status.optJSONObject("user");
        String author = user != null ? user.optString("screen_name", "") : "";
        String cover = "";
        if (pageInfo.optJSONObject("page_pic") != null) {
            cover = forceHttps(pageInfo.getJSONObject("page_pic").optString("url", ""));
        }
        int dur = mediaInfo.optInt("duration", 0);

        List<StreamOption> streams = new ArrayList<>();
        JSONArray playback = mediaInfo.optJSONArray("playback_list");
        if (playback != null) {
            for (int i = 0; i < playback.length(); i++) {
                JSONObject pb = playback.optJSONObject(i);
                JSONObject pi = pb != null ? pb.optJSONObject("play_info") : null;
                if (pi == null) continue;
                String u = forceHttps(pi.optString("url", ""));
                if (u.isEmpty()) continue;
                String lbl = pi.optString("quality_desc", pi.optString("quality_label", "高清"));
                int qn = pi.optInt("quality_index", 64);
                streams.add(new StreamOption(qn, lbl, u, "", pi.optInt("width", 0), pi.optInt("height", 0)));
            }
        }
        if (streams.isEmpty()) {
            for (String[] pair : new String[][]{
                    {"mp4_720p_mp4", "720P"}, {"mp4_hd_url", "高清"},
                    {"stream_url_hd", "高清"}, {"mp4_sd_url", "标清"}, {"stream_url", "流畅"}
            }) {
                String u = forceHttps(mediaInfo.optString(pair[0], ""));
                if (!u.isEmpty()) {
                    streams.add(new StreamOption(64, pair[1], u, "", 0, 0));
                    break;
                }
            }
        }
        if (streams.isEmpty()) {
            throw new BiliClient.BiliException(-1, "未找到可用的微博 MP4 播放地址");
        }
        Map<String, String> dlH = headers(BiliClient.UA_PC, "https://weibo.com/", "");
        return new ParsedMedia("WB:" + mid, "WB", "微博", mid, url, title, author, dur,
                cover, title, streams.get(0).videoUrl, streams, dlH);
    }

    // ───────────────────────── YouTube ─────────────────────────
    private ParsedMedia parseYoutube(String url) throws Exception {
        String vid = firstGroup(url, "(?:v=|youtu\\.be/|/shorts/|/embed/|/live/)([A-Za-z0-9_-]{11})");
        if (vid.isEmpty()) {
            throw new BiliClient.BiliException(-1, "未从链接中识别出 YouTube 视频 ID");
        }

        String ytCookie = store.getPlatformCookie("YT");
        String watchHtml = "";
        String apiKey = "";
        String visitorData = "";
        JSONObject player = null;
        String lastReason = "";
        try {
            Map<String, String> h = headers(BiliClient.UA_PC, "https://www.youtube.com/", ytCookie);
            watchHtml = httpGetText("https://www.youtube.com/watch?v=" + vid + "&hl=zh-CN", h);
            apiKey = firstGroup(watchHtml, "\"INNERTUBE_API_KEY\"\\s*:\\s*\"([^\"]+)\"");
            visitorData = firstGroup(watchHtml, "\"VISITOR_DATA\"\\s*:\\s*\"([^\"]+)\"");
        } catch (Exception ignored) {}

        String sapisidHash = computeSapisidHash(ytCookie, "https://www.youtube.com");

        String[][] clients = {
                {"ANDROID_VR", "1.71.26", "32", "com.google.android.apps.youtube.vr.oculus/1.71.26 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip"},
                {"IOS", "21.26.4", "", "com.google.ios.youtube/21.26.4 (iPhone16,2; U; CPU iOS 18_3 like Mac OS X;)"},
                {"TVHTML5", "7.20250212.16.00", "", "Mozilla/5.0 (ChromiumStylePlatform) Cobalt/Version"},
                {"WEB", "2.20250212.01.00", "", BiliClient.UA_PC}
        };

        if (!apiKey.isEmpty()) {
            for (String[] cli : clients) {
                try {
                    JSONObject clientObj = new JSONObject()
                            .put("clientName", cli[0])
                            .put("clientVersion", cli[1])
                            .put("hl", "zh-CN")
                            .put("gl", "US");
                    if (!cli[2].isEmpty()) clientObj.put("androidSdkVersion", Integer.parseInt(cli[2]));
                    if (!visitorData.isEmpty()) clientObj.put("visitorData", visitorData);
                    JSONObject body = new JSONObject()
                            .put("context", new JSONObject().put("client", clientObj))
                            .put("videoId", vid)
                            .put("contentCheckOk", true)
                            .put("racyCheckOk", true);
                    Map<String, String> h = headers(cli[3], "https://www.youtube.com/", ytCookie);
                    if (!visitorData.isEmpty()) h.put("X-Goog-Visitor-Id", visitorData);
                    if (!sapisidHash.isEmpty()) {
                        h.put("Origin", "https://www.youtube.com");
                        h.put("X-Origin", "https://www.youtube.com");
                        h.put("Authorization", "SAPISIDHASH " + sapisidHash);
                    }
                    String resp = httpPostJson("https://www.youtube.com/youtubei/v1/player?key=" + apiKey, body.toString(), h);
                    JSONObject candidate = new JSONObject(resp);
                    if (hasDirectYtUrls(candidate)) {
                        player = candidate;
                        break;
                    }
                    JSONObject ps = candidate.optJSONObject("playabilityStatus");
                    if (ps != null && !ps.optString("reason", "").isEmpty()) {
                        lastReason = ps.optString("reason", "");
                    }
                } catch (Exception ignored) {}
            }
        }

        if (player == null && !watchHtml.isEmpty()) {
            String rawPlayer = firstGroup(watchHtml, "ytInitialPlayerResponse\\s*=\\s*(\\{.*?\\});\\s*(?:var|</script>)");
            if (!rawPlayer.isEmpty()) {
                try {
                    JSONObject candidate = new JSONObject(rawPlayer);
                    if (hasDirectYtUrls(candidate)) player = candidate;
                    else if (lastReason.isEmpty() && candidate.optJSONObject("playabilityStatus") != null) {
                        lastReason = candidate.getJSONObject("playabilityStatus").optString("reason", "");
                    }
                } catch (Exception ignored) {}
            }
        }

        if (player == null || player.optJSONObject("streamingData") == null) {
            if (!lastReason.isEmpty() && (lastReason.contains("登录") || lastReason.contains("bot") || lastReason.contains("Sign in"))) {
                throw new BiliClient.BiliException(-1, "YouTube 风控拦截（" + lastReason + "）：请在「设置 → YouTube 登录/验证」点登录一次即可解锁");
            }
            throw new BiliClient.BiliException(-1, lastReason.isEmpty()
                    ? "YouTube 解析失败（若当前节点被风控，请在「设置」里登录一次 YouTube 账号）"
                    : ("YouTube 返回：" + lastReason));
        }

        JSONObject vd = player.optJSONObject("videoDetails");
        String title = vd != null ? vd.optString("title", "YouTube " + vid) : ("YouTube " + vid);
        String author = vd != null ? vd.optString("author", "") : "";
        int dur = vd != null ? Integer.parseInt(vd.optString("lengthSeconds", "0")) : 0;
        String cover = "";
        JSONArray thumbs = vd != null && vd.optJSONObject("thumbnail") != null
                ? vd.getJSONObject("thumbnail").optJSONArray("thumbnails") : null;
        if (thumbs != null && thumbs.length() > 0) {
            cover = thumbs.getJSONObject(thumbs.length() - 1).optString("url", "");
        }

        JSONObject sd = player.getJSONObject("streamingData");
        JSONArray formats = sd.optJSONArray("formats");
        JSONArray adaptive = sd.optJSONArray("adaptiveFormats");

        String bestAudioUrl = "";
        long bestAudioBitrate = -1;
        String previewUrl = "";
        List<StreamOption> progressiveList = new ArrayList<>();

        if (formats != null) {
            for (int i = 0; i < formats.length(); i++) {
                JSONObject f = formats.optJSONObject(i);
                if (f == null) continue;
                String u = f.optString("url", "");
                if (u.isEmpty()) continue;
                int vw = f.optInt("width", 0);
                int vh = f.optInt("height", 0);
                String lbl = f.optString("qualityLabel", labelFromHeight(vw, vh, ""));
                progressiveList.add(new StreamOption(mapHeightToQn(vh > 0 ? vh : 360), lbl, u, "", vw, vh));
                previewUrl = u; // pick highest progressive format for smooth instant preview
            }
        }

        List<StreamOption> adaptiveVideos = new ArrayList<>();
        if (adaptive != null) {
            for (int i = 0; i < adaptive.length(); i++) {
                JSONObject f = adaptive.optJSONObject(i);
                if (f == null) continue;
                String u = f.optString("url", "");
                if (u.isEmpty()) continue;
                String mime = f.optString("mimeType", "");
                if (mime.startsWith("audio/mp4")) {
                    long br = f.optLong("bitrate", 0);
                    if (br > bestAudioBitrate) {
                        bestAudioBitrate = br;
                        bestAudioUrl = u;
                    }
                } else if (mime.startsWith("video/mp4") && mime.contains("avc1")) {
                    int vw = f.optInt("width", 0);
                    int vh = f.optInt("height", 0);
                    String lbl = f.optString("qualityLabel", labelFromHeight(vw, vh, ""));
                    int qn = mapHeightToQn(vh > 0 ? vh : 720);
                    if (!hasLabel(adaptiveVideos, lbl)) {
                        adaptiveVideos.add(new StreamOption(qn, lbl, u, "", vw, vh));
                    }
                }
            }
        }

        List<StreamOption> finalStreams = new ArrayList<>();
        if (!adaptiveVideos.isEmpty() && !bestAudioUrl.isEmpty()) {
            for (StreamOption av : adaptiveVideos) {
                finalStreams.add(new StreamOption(av.qn, av.label, av.videoUrl, bestAudioUrl, av.width, av.height));
            }
        }
        for (StreamOption p : progressiveList) {
            if (!hasLabel(finalStreams, p.label)) {
                finalStreams.add(p);
            }
        }
        Collections.sort(finalStreams, (a, b) -> Integer.compare(b.qn, a.qn));

        if (finalStreams.isEmpty()) {
            throw new BiliClient.BiliException(-1, "YouTube 未返回可直接下载的 MP4 视频流");
        }
        if (previewUrl.isEmpty()) previewUrl = finalStreams.get(0).videoUrl;

        Map<String, String> dlH = headers(BiliClient.UA_PC, "https://www.youtube.com/", "");
        return new ParsedMedia("YT:" + vid, "YT", "YouTube", vid, url, title, author, dur,
                cover, title, previewUrl, finalStreams, dlH);
    }

    private static boolean hasDirectYtUrls(JSONObject player) {
        JSONObject sd = player.optJSONObject("streamingData");
        if (sd == null) return false;
        for (String k : new String[]{"formats", "adaptiveFormats"}) {
            JSONArray arr = sd.optJSONArray(k);
            if (arr == null) continue;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject f = arr.optJSONObject(i);
                if (f != null && !f.optString("url", "").isEmpty()) return true;
            }
        }
        return false;
    }

    private static String computeSapisidHash(String cookie, String origin) {
        if (cookie == null || cookie.isEmpty()) return "";
        String sapisid = "";
        for (String part : cookie.split(";")) {
            String kv = part.trim();
            int eq = kv.indexOf('=');
            if (eq <= 0) continue;
            String k = kv.substring(0, eq).trim();
            if ("SAPISID".equals(k) || "__Secure-3PAPISID".equals(k)) {
                sapisid = kv.substring(eq + 1).trim();
                break;
            }
        }
        if (sapisid.isEmpty()) return "";
        try {
            long ts = System.currentTimeMillis() / 1000L;
            String raw = ts + " " + sapisid + " " + origin;
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            byte[] dig = md.digest(raw.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(40);
            for (byte b : dig) hex.append(String.format(Locale.ROOT, "%02x", b & 0xFF));
            return ts + "_" + hex;
        } catch (Exception e) {
            return "";
        }
    }

    // ───────────────────────── Shared HTTP & JSON Helpers ─────────────────────────
    public static String followRedirects(String urlStr, String ua, String cookie) {
        String cur = urlStr;
        for (int i = 0; i < 8; i++) {
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(cur).openConnection();
                conn.setInstanceFollowRedirects(false);
                conn.setConnectTimeout(15000);
                conn.setReadTimeout(15000);
                conn.setRequestProperty("User-Agent", ua);
                if (cookie != null && !cookie.isEmpty()) conn.setRequestProperty("Cookie", cookie);
                int code = conn.getResponseCode();
                if (code >= 300 && code < 400) {
                    String loc = conn.getHeaderField("Location");
                    if (loc == null || loc.isEmpty()) break;
                    cur = new URL(new URL(cur), loc).toString();
                    continue;
                }
                break;
            } catch (Exception e) {
                break;
            } finally {
                if (conn != null) conn.disconnect();
            }
        }
        return cur;
    }

    private static Map<String, String> headers(String ua, String referer, String cookie) {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("User-Agent", ua);
        if (referer != null && !referer.isEmpty()) h.put("Referer", referer);
        h.put("Accept", "*/*");
        h.put("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8");
        if (cookie != null && !cookie.isEmpty()) h.put("Cookie", cookie);
        return h;
    }

    private static String httpGetText(String urlStr, Map<String, String> headers) throws Exception {
        byte[] raw = BiliClient.httpGetBytes(urlStr, headers, 20000, 1);
        return new String(raw, StandardCharsets.UTF_8);
    }

    private static String httpPostJson(String urlStr, String jsonBody, Map<String, String> headers) throws Exception {
        return httpPost(urlStr, jsonBody.getBytes(StandardCharsets.UTF_8), "application/json; charset=utf-8", headers);
    }

    private static String httpPostForm(String urlStr, Map<String, String> form, Map<String, String> headers) throws Exception {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : form.entrySet()) {
            if (sb.length() > 0) sb.append("&");
            sb.append(URLEncoder.encode(e.getKey(), "UTF-8"))
              .append("=")
              .append(URLEncoder.encode(e.getValue(), "UTF-8"));
        }
        return httpPost(urlStr, sb.toString().getBytes(StandardCharsets.UTF_8),
                "application/x-www-form-urlencoded", headers);
    }

    private static String httpPost(String urlStr, byte[] body, String ctype, Map<String, String> headers) throws Exception {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(urlStr).openConnection();
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setConnectTimeout(20000);
            conn.setReadTimeout(20000);
            conn.setRequestProperty("Content-Type", ctype);
            if (headers != null) {
                for (Map.Entry<String, String> e : headers.entrySet()) {
                    conn.setRequestProperty(e.getKey(), e.getValue());
                }
            }
            try (OutputStream os = conn.getOutputStream()) {
                os.write(body);
            }
            int code = conn.getResponseCode();
            InputStream is = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
            byte[] raw = BiliClient.decompress(BiliClient.readAll(is), conn.getContentEncoding());
            return new String(raw, StandardCharsets.UTF_8);
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static String firstGroup(String text, String regex) {
        if (text == null || text.isEmpty()) return "";
        Matcher m = Pattern.compile(regex, Pattern.DOTALL).matcher(text);
        return m.find() ? (m.group(1) == null ? "" : m.group(1)) : "";
    }

    private static String firstUrlFromObj(JSONObject obj) {
        if (obj == null) return "";
        JSONArray arr = obj.optJSONArray("url_list");
        if (arr == null || arr.length() == 0) return "";
        return arr.optString(0, "");
    }

    private static String forceHttps(String u) {
        if (u == null) return "";
        if (u.startsWith("//")) return "https:" + u;
        if (u.startsWith("http://")) return "https://" + u.substring(7);
        return u;
    }

    private static int mapHeightToQn(int h) {
        if (h >= 2160) return 120;
        if (h >= 1080) return 80;
        if (h >= 720) return 64;
        if (h >= 480) return 32;
        return 16;
    }

    private static String labelFromHeight(int w, int h, String suffix) {
        int shortEdge = (w > 0 && h > 0) ? Math.min(w, h) : h;
        String base;
        if (shortEdge >= 2160) base = "4K";
        else if (shortEdge >= 1080) base = "1080P";
        else if (shortEdge >= 720) base = "720P";
        else if (shortEdge >= 480) base = "480P";
        else if (shortEdge > 0) base = shortEdge + "P";
        else base = "高清";
        return (suffix == null || suffix.isEmpty()) ? base : (base + " · " + suffix);
    }

    private static boolean hasLabel(List<StreamOption> list, String label) {
        for (StreamOption s : list) {
            if (s.label.equals(label)) return true;
        }
        return false;
    }

    private static String computeSapisidHash(String cookie, String origin) {
        if (cookie == null || cookie.isEmpty()) return "";
        String sapisid = "";
        for (String part : cookie.split(";")) {
            String kv = part.trim();
            int eq = kv.indexOf('=');
            if (eq <= 0) continue;
            String k = kv.substring(0, eq).trim();
            if ("SAPISID".equals(k) || "__Secure-3PAPISID".equals(k)) {
                sapisid = kv.substring(eq + 1).trim();
                break;
            }
        }
        if (sapisid.isEmpty()) return "";
        try {
            long ts = System.currentTimeMillis() / 1000L;
            String raw = ts + " " + sapisid + " " + origin;
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            byte[] dig = md.digest(raw.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(40);
            for (byte b : dig) hex.append(String.format(Locale.ROOT, "%02x", b & 0xFF));
            return ts + "_" + hex;
        } catch (Exception e) {
            return "";
        }
    }
}
