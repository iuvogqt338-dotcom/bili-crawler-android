package com.dsh.bilicrawler;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.DocumentsContract;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Lightweight embedded HTTP/1.1 server on 127.0.0.1 serving the UI, Bilibili APIs,
 * QR login page, image proxy, and HTTP Range local media streaming.
 */
public final class LocalServer {
    public static final String VERSION = "1.0.0";

    private final Context ctx;
    private final SettingsStore store;
    private final BiliClient bili;
    private final PlatformExtractor extractor;
    private final DownloadManager dm;

    private volatile boolean running = false;
    private ServerSocket serverSocket;
    private int port = 8787;
    private final ExecutorService pool = Executors.newCachedThreadPool();

    private String cachedHtml = null;

    public LocalServer(Context ctx, SettingsStore store, BiliClient bili,
                       PlatformExtractor extractor, DownloadManager dm) {
        this.ctx = ctx.getApplicationContext();
        this.store = store;
        this.bili = bili;
        this.extractor = extractor;
        this.dm = dm;
    }

    public synchronized int start() throws IOException {
        if (running && serverSocket != null) return port;
        IOException last = null;
        for (int p = 8787; p < 8795; p++) {
            try {
                serverSocket = new ServerSocket(p, 50, InetAddress.getByName("127.0.0.1"));
                port = p;
                last = null;
                break;
            } catch (IOException e) {
                last = e;
            }
        }
        if (serverSocket == null) {
            serverSocket = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
            port = serverSocket.getLocalPort();
        }
        running = true;
        Thread acceptThread = new Thread(this::acceptLoop, "local-http-accept");
        acceptThread.setDaemon(true);
        acceptThread.start();
        return port;
    }

    public int getPort() {
        return port;
    }

    public synchronized void stop() {
        running = false;
        if (serverSocket != null) {
            try { serverSocket.close(); } catch (IOException ignored) {}
            serverSocket = null;
        }
    }

    private void acceptLoop() {
        while (running && serverSocket != null && !serverSocket.isClosed()) {
            try {
                Socket s = serverSocket.accept();
                pool.execute(() -> handleClient(s));
            } catch (IOException e) {
                if (running) {
                    try { Thread.sleep(100); } catch (InterruptedException ignored) {}
                }
            }
        }
    }

    private void handleClient(Socket sock) {
        try {
            sock.setSoTimeout(30000);
            BufferedInputStream in = new BufferedInputStream(sock.getInputStream());
            OutputStream out = sock.getOutputStream();

            String requestLine = readLine(in);
            if (requestLine == null || requestLine.isEmpty()) return;
            String[] parts = requestLine.split(" ");
            if (parts.length < 2) return;
            String method = parts[0].toUpperCase(Locale.ROOT);
            String fullTarget = parts[1];

            Map<String, String> headers = new LinkedHashMap<>();
            String line;
            while ((line = readLine(in)) != null && !line.isEmpty()) {
                int colon = line.indexOf(':');
                if (colon > 0) {
                    String k = line.substring(0, colon).trim().toLowerCase(Locale.ROOT);
                    String v = line.substring(colon + 1).trim();
                    headers.put(k, v);
                }
            }

            int contentLen = 0;
            if (headers.containsKey("content-length")) {
                try { contentLen = Integer.parseInt(headers.get("content-length")); } catch (NumberFormatException ignored) {}
            }
            byte[] bodyBytes = new byte[0];
            if (contentLen > 0 && contentLen <= 4 * 1024 * 1024) {
                bodyBytes = new byte[contentLen];
                int read = 0;
                while (read < contentLen) {
                    int n = in.read(bodyBytes, read, contentLen - read);
                    if (n < 0) break;
                    read += n;
                }
            }

            String path = fullTarget;
            String query = "";
            int qIdx = fullTarget.indexOf('?');
            if (qIdx >= 0) {
                path = fullTarget.substring(0, qIdx);
                query = fullTarget.substring(qIdx + 1);
            }
            Map<String, String> qs = parseQuery(query);

            if ("OPTIONS".equals(method)) {
                sendResponse(out, method, 204, "text/plain", new byte[0], null);
            } else if ("GET".equals(method) || "HEAD".equals(method)) {
                routeGet(out, method, path, qs, headers);
            } else if ("POST".equals(method)) {
                JSONObject jsonBody = parseJsonBody(bodyBytes);
                routePost(out, path, jsonBody);
            } else {
                sendError(out, method, "Method not allowed", 405);
            }
        } catch (Exception ignored) {
        } finally {
            try { sock.close(); } catch (IOException ignored) {}
        }
    }

    private void routeGet(OutputStream out, String method, String path,
                          Map<String, String> qs, Map<String, String> reqHeaders) throws Exception {
        if ("/".equals(path) || "/index.html".equals(path)) {
            byte[] html = getHtml().getBytes(StandardCharsets.UTF_8);
            sendResponse(out, method, 200, "text/html; charset=utf-8", html, null);
            return;
        }
        if ("/hero.jpg".equals(path)) {
            byte[] img = readAsset("hero.jpg");
            if (img.length == 0) {
                sendResponse(out, method, 404, "text/plain", new byte[0], null);
            } else {
                sendResponse(out, method, 200, "image/jpeg", img,
                        Collections.singletonMap("Cache-Control", "public, max-age=86400"));
            }
            return;
        }
        if ("/official-login.js".equals(path)) {
            sendResponse(out, method, 200, "application/javascript; charset=utf-8",
                    OFFICIAL_LOGIN_JS.getBytes(StandardCharsets.UTF_8), null);
            return;
        }
        if ("/favicon.ico".equals(path)) {
            sendResponse(out, method, 204, "image/x-icon", new byte[0], null);
            return;
        }
        if ("/login".equals(path)) {
            sendResponse(out, method, 200, "text/html; charset=utf-8",
                    LOGIN_HTML.getBytes(StandardCharsets.UTF_8), null);
            return;
        }
        if ("/api/health".equals(path)) {
            JSONObject s = store.loadSettings();
            JSONObject res = new JSONObject();
            res.put("ok", true);
            res.put("version", VERSION);
            res.put("engine", "android-native");
            res.put("ffmpeg", true);
            res.put("ffmpeg_path", "Android MediaMuxer (内置无损混流)");
            res.put("cookie", !store.getCookie().isEmpty());
            res.put("python", "Java/Android " + Build.VERSION.RELEASE);
            res.put("platform", "Android " + Build.SUPPORTED_ABIS[0]);
            res.put("default_dir", store.getEffectiveDir());
            res.put("jobs", dm.listJobs().length());
            res.put("concurrency", s.optInt("concurrency", 3));
            res.put("qrcode", true);
            sendJson(out, method, res, 200);
            return;
        }
        if ("/api/parse".equals(path)) {
            String url = qs.getOrDefault("url", "");
            Integer page = parseIntOrNull(qs.get("page"));
            try {
                JSONObject data = unifiedParse(url, page);
                sendJson(out, method, new JSONObject().put("ok", true).put("data", data), 200);
            } catch (Exception e) {
                sendError(out, method, e.getMessage(), 200);
            }
            return;
        }
        if ("/api/job".equals(path)) {
            String id = qs.getOrDefault("id", "");
            DownloadManager.Job job = dm.getJob(id);
            if (job == null) sendError(out, method, "任务不存在", 200);
            else sendJson(out, method, new JSONObject().put("ok", true).put("job", job.snapshot()), 200);
            return;
        }
        if ("/api/jobs".equals(path)) {
            sendJson(out, method, new JSONObject().put("ok", true).put("jobs", dm.listJobs()), 200);
            return;
        }
        if ("/api/settings".equals(path)) {
            JSONObject st = store.loadSettings();
            for (String ck : new String[]{"cookie", "dy_cookie", "xhs_cookie", "ks_cookie", "wb_cookie", "yt_cookie"}) {
                st.remove(ck);
            }
            st.put("yt_cookie_set", !store.getPlatformCookie("YT").isEmpty());
            st.put("dir", store.getEffectiveDir());
            sendJson(out, method, new JSONObject()
                    .put("ok", true)
                    .put("settings", st)
                    .put("accounts", accountsState())
                    .put("login", bili.loginState()), 200);
            return;
        }
        if ("/api/login".equals(path)) {
            sendJson(out, method, new JSONObject().put("ok", true).put("login", bili.loginState()), 200);
            return;
        }
        if ("/api/login/qr".equals(path)) {
            try {
                sendJson(out, method, bili.qrGenerate(), 200);
            } catch (Exception e) {
                sendError(out, method, "生成二维码失败：" + e.getMessage(), 200);
            }
            return;
        }
        if ("/api/login/qr.png".equals(path)) {
            String key = qs.getOrDefault("key", "");
            String qrUrl = bili.getQrUrl(key);
            byte[] png = qrUrl != null ? QrUtil.toPng(qrUrl, 440) : new byte[0];
            sendResponse(out, method, png.length > 0 ? 200 : 404, "image/png", png, null);
            return;
        }
        if ("/api/login/qr.svg".equals(path)) {
            String key = qs.getOrDefault("key", "");
            String qrUrl = bili.getQrUrl(key);
            byte[] svg = qrUrl != null ? QrUtil.toSvg(qrUrl) : new byte[0];
            sendResponse(out, method, svg.length > 0 ? 200 : 404, "image/svg+xml", svg, null);
            return;
        }
        if ("/api/login/qr/poll".equals(path)) {
            String key = qs.getOrDefault("key", "");
            try {
                sendJson(out, method, bili.qrPoll(key), 200);
            } catch (Exception e) {
                sendError(out, method, "查询扫码状态失败：" + e.getMessage(), 200);
            }
            return;
        }
        if ("/api/history".equals(path)) {
            sendJson(out, method, new JSONObject().put("ok", true).put("items", store.readHistory()), 200);
            return;
        }
        if ("/api/list".equals(path)) {
            String dirPath = qs.getOrDefault("dir", "");
            if (dirPath.isEmpty()) dirPath = store.getEffectiveDir();
            File dir = new File(dirPath);
            if (!dir.isDirectory()) {
                sendError(out, method, "目录不存在：" + dirPath, 200);
                return;
            }
            File[] files = dir.listFiles();
            if (files == null) files = new File[0];
            Arrays.sort(files, Comparator.comparingLong(File::lastModified).reversed());
            JSONArray items = new JSONArray();
            for (File f : files) {
                if (f.getName().startsWith(".") || !f.isFile()) continue;
                JSONObject it = new JSONObject();
                it.put("name", f.getName());
                it.put("path", f.getAbsolutePath());
                it.put("size", f.length());
                it.put("mtime", f.lastModified() / 1000.0);
                items.put(it);
            }
            sendJson(out, method, new JSONObject().put("ok", true).put("dir", dirPath).put("items", items), 200);
            return;
        }
        if ("/api/img".equals(path)) {
            proxyImage(out, method, qs.getOrDefault("u", ""), qs.getOrDefault("ref", ""));
            return;
        }
        if ("/api/preview".equals(path)) {
            proxyPreview(out, method, qs.getOrDefault("key", ""),
                    qs.getOrDefault("bvid", ""), qs.getOrDefault("cid", ""), reqHeaders.get("range"));
            return;
        }
        if ("/api/file".equals(path)) {
            serveFile(out, method, qs.getOrDefault("path", ""), reqHeaders.get("range"));
            return;
        }
        sendError(out, method, "未知接口：" + path, 404);
    }

    private void routePost(OutputStream out, String path, JSONObject body) throws Exception {
        if ("/api/parse".equals(path)) {
            String url = body.optString("url", "");
            if (url.isEmpty()) url = body.optString("bvid", "");
            Integer page = (body.has("page") && !body.isNull("page") && body.optInt("page", 0) > 0)
                    ? body.optInt("page") : null;
            try {
                JSONObject data = unifiedParse(url, page);
                sendJson(out, "POST", new JSONObject().put("ok", true).put("data", data), 200);
            } catch (Exception e) {
                sendError(out, "POST", e.getMessage(), 200);
            }
            return;
        }
        if ("/api/settings".equals(path)) {
            JSONObject saved = store.saveSettings(body);
            JSONObject clean = new JSONObject(saved.toString());
            for (String ck : new String[]{"cookie", "dy_cookie", "xhs_cookie", "ks_cookie", "wb_cookie", "yt_cookie"}) {
                clean.remove(ck);
            }
            clean.put("yt_cookie_set", !store.getPlatformCookie("YT").isEmpty());
            clean.put("dir", store.getEffectiveDir());
            sendJson(out, "POST", new JSONObject()
                    .put("ok", true)
                    .put("settings", clean)
                    .put("accounts", accountsState())
                    .put("login", bili.loginState()), 200);
            return;
        }
        if ("/api/logout".equals(path)) {
            sendJson(out, "POST", new JSONObject().put("ok", true).put("login", bili.logout()), 200);
            return;
        }
        if ("/api/download".equals(path)) {
            String url = body.optString("url", "").trim();
            if (url.isEmpty()) {
                sendError(out, "POST", "缺少 url", 200);
                return;
            }
            DownloadManager.Job job = dm.submit(body);
            sendJson(out, "POST", new JSONObject().put("ok", true).put("job", job.snapshot()), 200);
            return;
        }
        if ("/api/cancel".equals(path)) {
            String id = body.optString("id", "");
            if (dm.cancel(id)) sendJson(out, "POST", new JSONObject().put("ok", true), 200);
            else sendError(out, "POST", "任务不存在", 200);
            return;
        }
        if ("/api/history/clear".equals(path)) {
            store.clearHistory();
            sendJson(out, "POST", new JSONObject().put("ok", true), 200);
            return;
        }
        if ("/api/history/delete".equals(path)) {
            String target = body.optString("path", "");
            if (target.isEmpty()) {
                sendError(out, "POST", "缺少 path", 200);
                return;
            }
            sendJson(out, "POST", new JSONObject().put("ok", true).put("removed", store.deleteHistory(target)), 200);
            return;
        }
        if ("/api/file/delete".equals(path)) {
            String target = body.optString("path", "");
            if (target.isEmpty()) {
                sendError(out, "POST", "缺少 path", 200);
                return;
            }
            File f = new File(target);
            boolean deleted = f.isFile() && f.delete();
            if (deleted) store.deleteHistory(target);
            sendJson(out, "POST", new JSONObject().put("ok", deleted).put("error", deleted ? "" : "删除失败或文件不存在"), 200);
            return;
        }
        if ("/api/reveal".equals(path)) {
            String dir = body.optString("dir", "");
            if (dir.isEmpty()) dir = store.getEffectiveDir();
            boolean opened = openFolder(dir);
            JSONObject res = new JSONObject().put("ok", opened).put("dir", dir);
            if (!opened) res.put("error", "打不开系统文件管理器，文件已保存在：" + dir);
            sendJson(out, "POST", res, 200);
            return;
        }
        sendError(out, "POST", "未知接口：" + path, 404);
    }

    private boolean openFolder(String dirPath) {
        try {
            File d = new File(dirPath);
            if (!d.isDirectory() && d.getParentFile() != null) d = d.getParentFile();
            String abs = d.getAbsolutePath();
            String rel = null;
            for (String pre : new String[]{"/sdcard/", "/storage/emulated/0/", "/storage/self/primary/"}) {
                if (abs.startsWith(pre)) {
                    rel = "primary:" + abs.substring(pre.length());
                    break;
                }
            }
            if (rel != null) {
                Uri uri = DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", rel);
                Intent i = new Intent(Intent.ACTION_VIEW);
                i.setDataAndType(uri, "vnd.android.document/directory");
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_GRANT_READ_URI_PERMISSION);
                ctx.startActivity(i);
                return true;
            }
        } catch (Exception ignored) {}
        try {
            Intent dl = new Intent(android.app.DownloadManager.ACTION_VIEW_DOWNLOADS);
            dl.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(dl);
            return true;
        } catch (Exception ignored) {}
        return false;
    }

    private JSONObject accountsState() {
        JSONObject a = new JSONObject();
        try {
            a.put("BL", !store.getCookie().isEmpty());
            a.put("DY", !store.getPlatformCookie("DY").isEmpty());
            a.put("XHS", !store.getPlatformCookie("XHS").isEmpty());
            a.put("KS", !store.getPlatformCookie("KS").isEmpty());
            a.put("WB", !store.getPlatformCookie("WB").isEmpty());
            a.put("YT", !store.getPlatformCookie("YT").isEmpty());
        } catch (Exception ignored) {}
        return a;
    }

    private JSONObject unifiedParse(String rawUrl, Integer page) throws Exception {
        String plat = PlatformExtractor.detectPlatform(rawUrl);
        if (plat == null || "BL".equals(plat)) {
            return bili.parse(rawUrl, page);
        }
        return extractor.parse(rawUrl).toApiJson();
    }

    private void proxyImage(OutputStream out, String method, String target, String customRef) throws IOException {
        if (target.isEmpty()) {
            sendResponse(out, method, 400, "text/plain", new byte[0], null);
            return;
        }
        if (target.startsWith("//")) target = "https:" + target;
        if (!target.toLowerCase(Locale.ROOT).startsWith("http")) {
            sendResponse(out, method, 400, "text/plain", new byte[0], null);
            return;
        }
        try {
            Map<String, String> h = new LinkedHashMap<>();
            h.put("User-Agent", BiliClient.UA_PC);
            h.put("Referer", (customRef != null && !customRef.isEmpty()) ? customRef : "https://www.bilibili.com/");
            h.put("Accept", "image/avif,image/webp,image/*,*/*;q=0.8");
            byte[] data = BiliClient.httpGetBytes(target, h, 20000, 1);
            String ctype = target.toLowerCase(Locale.ROOT).contains(".png") ? "image/png" : "image/jpeg";
            sendResponse(out, method, 200, ctype, data,
                    Collections.singletonMap("Cache-Control", "public, max-age=86400"));
        } catch (Exception e) {
            sendResponse(out, method, 502, "text/plain", new byte[0], null);
        }
    }

    private void proxyPreview(OutputStream out, String method, String mediaKey,
                              String bvid, String cidStr, String rangeHeader) throws IOException {
        HttpURLConnection conn = null;
        try {
            String streamUrl;
            Map<String, String> upstreamHeaders = new LinkedHashMap<>();
            if (mediaKey != null && !mediaKey.isEmpty()) {
                PlatformExtractor.ParsedMedia pm = extractor.getCached(mediaKey);
                if (pm == null || pm.previewUrl.isEmpty()) {
                    sendResponse(out, method, 404, "text/plain", new byte[0], null);
                    return;
                }
                streamUrl = pm.previewUrl;
                upstreamHeaders.putAll(pm.downloadHeaders);
            } else {
                if (bvid.isEmpty() || cidStr.isEmpty()) {
                    sendResponse(out, method, 400, "text/plain", new byte[0], null);
                    return;
                }
                long cid = Long.parseLong(cidStr);
                streamUrl = bili.apiPreviewUrl(bvid, cid);
                upstreamHeaders.put("User-Agent", BiliClient.UA_PC);
                upstreamHeaders.put("Referer", "https://www.bilibili.com/");
                upstreamHeaders.put("Origin", "https://www.bilibili.com");
                String ck = store.getCookie();
                if (!ck.isEmpty()) upstreamHeaders.put("Cookie", ck);
            }

            conn = (HttpURLConnection) new URL(streamUrl).openConnection();
            conn.setRequestMethod("HEAD".equals(method) ? "HEAD" : "GET");
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(30000);
            conn.setInstanceFollowRedirects(true);
            for (Map.Entry<String, String> e : upstreamHeaders.entrySet()) {
                conn.setRequestProperty(e.getKey(), e.getValue());
            }
            if (rangeHeader != null && !rangeHeader.isEmpty()) {
                conn.setRequestProperty("Range", rangeHeader);
            }

            int code = conn.getResponseCode();
            if (code >= 400) {
                sendResponse(out, method, code, "text/plain", new byte[0], null);
                return;
            }
            String ctype = conn.getContentType();
            if (ctype == null || ctype.isEmpty()) ctype = "video/mp4";
            long clen = conn.getContentLengthLong();
            String crange = conn.getHeaderField("Content-Range");
            String aranges = conn.getHeaderField("Accept-Ranges");

            StringBuilder hdr = new StringBuilder();
            hdr.append("HTTP/1.1 ").append(code).append(code == 206 ? " Partial Content\r\n" : " OK\r\n");
            hdr.append("Content-Type: ").append(ctype).append("\r\n");
            hdr.append("Accept-Ranges: ").append(aranges != null ? aranges : "bytes").append("\r\n");
            if (clen >= 0) hdr.append("Content-Length: ").append(clen).append("\r\n");
            if (crange != null && !crange.isEmpty()) hdr.append("Content-Range: ").append(crange).append("\r\n");
            hdr.append("Access-Control-Allow-Origin: *\r\n");
            hdr.append("Connection: close\r\n\r\n");
            out.write(hdr.toString().getBytes(StandardCharsets.UTF_8));
            if ("HEAD".equals(method)) {
                out.flush();
                return;
            }
            try (InputStream is = conn.getInputStream()) {
                byte[] buf = new byte[131072];
                int n;
                while ((n = is.read(buf)) > 0) {
                    out.write(buf, 0, n);
                }
                out.flush();
            } catch (IOException ignored) {
                // Client disconnected or seeked
            }
        } catch (Exception e) {
            try { sendResponse(out, method, 502, "text/plain", new byte[0], null); } catch (IOException ignored) {}
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private void serveFile(OutputStream out, String method, String rawPath, String rangeHeader) throws IOException {
        File f = new File(rawPath);
        if (rawPath.isEmpty() || !f.isFile()) {
            sendResponse(out, method, 404, "text/plain", "not found".getBytes(StandardCharsets.UTF_8), null);
            return;
        }
        long size = f.length();
        String ctype = guessMime(f.getName());
        long start = 0L;
        long end = Math.max(0L, size - 1);
        int status = 200;

        if (rangeHeader != null && size > 0) {
            Matcher m = Pattern.compile("bytes=(\\d*)-(\\d*)").matcher(rangeHeader);
            if (m.find()) {
                String g1 = m.group(1);
                String g2 = m.group(2);
                if (g1 != null && !g1.isEmpty()) {
                    start = Long.parseLong(g1);
                    if (g2 != null && !g2.isEmpty()) {
                        end = Math.min(Long.parseLong(g2), size - 1);
                    }
                } else if (g2 != null && !g2.isEmpty()) {
                    start = Math.max(0L, size - Long.parseLong(g2));
                }
                status = 206;
            }
        }
        long length = Math.max(0L, end - start + 1);
        StringBuilder hdr = new StringBuilder();
        hdr.append("HTTP/1.1 ").append(status).append(status == 206 ? " Partial Content\r\n" : " OK\r\n");
        hdr.append("Content-Type: ").append(ctype).append("\r\n");
        hdr.append("Accept-Ranges: bytes\r\n");
        hdr.append("Content-Length: ").append(length).append("\r\n");
        if (status == 206) {
            hdr.append("Content-Range: bytes ").append(start).append("-").append(end).append("/").append(size).append("\r\n");
        }
        hdr.append("Access-Control-Allow-Origin: *\r\n");
        hdr.append("Connection: close\r\n\r\n");
        out.write(hdr.toString().getBytes(StandardCharsets.UTF_8));
        if ("HEAD".equals(method)) {
            out.flush();
            return;
        }
        try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
            raf.seek(start);
            byte[] buf = new byte[131072];
            long left = length;
            while (left > 0) {
                int toRead = (int) Math.min(buf.length, left);
                int n = raf.read(buf, 0, toRead);
                if (n <= 0) break;
                out.write(buf, 0, n);
                left -= n;
            }
            out.flush();
        }
    }

    private static String guessMime(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".mp4") || lower.endsWith(".m4s")) return "video/mp4";
        if (lower.endsWith(".m4a")) return "audio/mp4";
        if (lower.endsWith(".flv")) return "video/x-flv";
        if (lower.endsWith(".mkv")) return "video/x-matroska";
        if (lower.endsWith(".webm")) return "video/webm";
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) return "image/jpeg";
        if (lower.endsWith(".png")) return "image/png";
        if (lower.endsWith(".webp")) return "image/webp";
        return "application/octet-stream";
    }

    private synchronized String getHtml() {
        if (cachedHtml == null) {
            cachedHtml = new String(readAsset("video-crawler-ui.html"), StandardCharsets.UTF_8);
        }
        return cachedHtml;
    }

    private byte[] readAsset(String name) {
        try (InputStream is = ctx.getAssets().open(name)) {
            return BiliClient.readAll(is);
        } catch (Exception e) {
            return new byte[0];
        }
    }

    private void sendJson(OutputStream out, String method, JSONObject obj, int code) throws IOException {
        sendResponse(out, method, code, "application/json; charset=utf-8",
                obj.toString().getBytes(StandardCharsets.UTF_8), null);
    }

    private void sendError(OutputStream out, String method, String msg, int code) throws IOException {
        JSONObject o = new JSONObject();
        try {
            o.put("ok", false);
            o.put("error", msg == null ? "未知错误" : msg);
        } catch (Exception ignored) {}
        sendJson(out, method, o, code);
    }

    private void sendResponse(OutputStream out, String method, int code, String ctype,
                              byte[] body, Map<String, String> extra) throws IOException {
        String reason = code == 200 ? "OK" : (code == 204 ? "No Content" : (code == 404 ? "Not Found" : "Error"));
        StringBuilder sb = new StringBuilder();
        sb.append("HTTP/1.1 ").append(code).append(" ").append(reason).append("\r\n");
        sb.append("Content-Type: ").append(ctype).append("\r\n");
        sb.append("Content-Length: ").append(body.length).append("\r\n");
        sb.append("Access-Control-Allow-Origin: *\r\n");
        sb.append("Access-Control-Allow-Headers: *\r\n");
        if (extra == null || !extra.containsKey("Cache-Control")) {
            sb.append("Cache-Control: no-store\r\n");
        }
        if (extra != null) {
            for (Map.Entry<String, String> e : extra.entrySet()) {
                sb.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
            }
        }
        sb.append("Connection: close\r\n\r\n");
        out.write(sb.toString().getBytes(StandardCharsets.UTF_8));
        if (body.length > 0 && !"HEAD".equals(method)) {
            out.write(body);
        }
        out.flush();
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        int prev = -1;
        while (true) {
            int b = in.read();
            if (b < 0) {
                if (bos.size() == 0) return null;
                break;
            }
            if (b == '\n') break;
            if (prev == '\r') bos.write('\r');
            if (b != '\r') bos.write(b);
            prev = b;
        }
        return new String(bos.toByteArray(), StandardCharsets.UTF_8);
    }

    private static Map<String, String> parseQuery(String q) {
        Map<String, String> map = new LinkedHashMap<>();
        if (q == null || q.isEmpty()) return map;
        for (String pair : q.split("&")) {
            int eq = pair.indexOf('=');
            try {
                if (eq >= 0) {
                    String k = URLDecoder.decode(pair.substring(0, eq), "UTF-8");
                    String v = URLDecoder.decode(pair.substring(eq + 1), "UTF-8");
                    map.put(k, v);
                } else if (!pair.isEmpty()) {
                    map.put(URLDecoder.decode(pair, "UTF-8"), "");
                }
            } catch (Exception ignored) {}
        }
        return map;
    }

    private static JSONObject parseJsonBody(byte[] raw) {
        if (raw == null || raw.length == 0) return new JSONObject();
        try {
            return new JSONObject(new String(raw, StandardCharsets.UTF_8));
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    private static Integer parseIntOrNull(String s) {
        if (s == null || s.trim().isEmpty()) return null;
        try { return Integer.parseInt(s.trim()); } catch (NumberFormatException e) { return null; }
    }

    private static final String OFFICIAL_LOGIN_JS =
            "(function(){\"use strict\";var $=function(s){return document.querySelector(s);};"
            + "function openDrawer(){var s=$(\"#settings-sheet\");if(s){s.hidden=false;s.classList.add(\"show\");}}"
            + "function bind(){var btn=$(\"#web-login-start\");if(btn&&!btn.dataset.offBound){btn.dataset.offBound=\"1\";"
            + "var relabel=function(){if(btn.textContent.trim()===\"前往 B 站官方网页登录\"){btn.textContent=\"扫码登录 B 站账号\";}};"
            + "relabel();if(window.MutationObserver){new MutationObserver(relabel).observe(btn,{childList:true,subtree:true,characterData:true});}"
            + "btn.addEventListener(\"click\",function(e){e.preventDefault();if(btn.textContent&&btn.textContent.indexOf(\"已完成\")>=0){"
            + "openDrawer();var r=$(\"#login-refresh\");if(r)r.click();return;}window.location.href=\"/login\";});}"
            + "if(/[?&]login=ok\\b/.test(window.location.search)){openDrawer();var rf=$(\"#login-refresh\");"
            + "if(rf)setTimeout(function(){rf.click();},300);try{window.history.replaceState(null,\"\",window.location.pathname);}catch(e){}}}"
            + "if(document.readyState===\"loading\"){document.addEventListener(\"DOMContentLoaded\",bind);}else{bind();}})();";

    private static final String LOGIN_HTML =
            "<!DOCTYPE html><html lang=\"zh-Hans\"><head><meta charset=\"utf-8\">"
            + "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">"
            + "<title>B 站扫码登录 · 片匣</title><style>"
            + ":root{--bg:#fafafa;--card:#ffffff;--raised:#f4f4f5;--ink:#171717;--sub:#525252;--line:rgba(23,23,23,.08);--line-strong:rgba(23,23,23,.14);--pri:#171717;--pri-ink:#ffffff;--ok:#15803d;--sans:\"Noto Sans SC\",\"PingFang SC\",system-ui,sans-serif}"
            + "@media(prefers-color-scheme:dark){:root{--bg:#141415;--card:#19191b;--raised:#232325;--ink:#ededed;--sub:#a1a1a6;--line:rgba(237,237,237,.08);--line-strong:rgba(237,237,237,.15);--pri:#ededed;--pri-ink:#141415;--ok:#4cc38a}}"
            + "*{box-sizing:border-box}body{margin:0;min-height:100vh;background:var(--bg);color:var(--ink);line-break:strict;"
            + "font:14px/1.5 var(--sans);display:flex;align-items:center;justify-content:center;padding:24px}"
            + ".card{width:min(400px,100%);background:var(--card);border:1px solid var(--line);border-radius:16px;padding:24px;text-align:center}"
            + "h1{margin:0 0 8px;font-size:18px;font-weight:600;line-height:1.3}p{margin:0;color:var(--sub);font-size:13px}"
            + ".qr{margin:20px auto 12px;width:208px;height:208px;border-radius:12px;background:#ffffff;border:1px solid var(--line-strong);display:flex;"
            + "align-items:center;justify-content:center;overflow:hidden}.qr img{width:100%;height:100%;display:block}"
            + ".qr .ph{color:#525252;font-size:12px}.st{margin-top:12px;color:var(--sub);font-size:13px;min-height:20px}"
            + ".st.ok{color:var(--ok);font-weight:500}.acts{margin-top:16px;display:flex;gap:8px;justify-content:center}"
            + "button{height:36px;padding:0 16px;border-radius:8px;border:1px solid var(--line);background:var(--raised);color:var(--ink);font:inherit;font-weight:500;cursor:pointer}"
            + "button.pri{background:var(--pri);color:var(--pri-ink);border-color:transparent}"
            + ".tip{margin-top:16px;color:var(--sub);font-size:12px;line-height:1.5}</style></head><body>"
            + "<div class=\"card\"><h1>B 站扫码登录</h1><p>用 B 站手机客户端扫描下方二维码</p>"
            + "<div class=\"qr\" id=\"qr\"><span class=\"ph\">二维码生成中</span></div><div class=\"st\" id=\"st\"></div>"
            + "<div class=\"acts\"><button class=\"pri\" id=\"again\">重新生成</button><button id=\"back\">返回片匣</button></div>"
            + "<div class=\"tip\">Cookie 仅保存在本机应用内。若当前只有一台手机，可截图后在 B 站客户端相册扫码，或返回设置手动填写 Cookie。</div></div>"
            + "<script>(function(){var key=\"\",timer=null,done=false;var qr=document.getElementById(\"qr\"),st=document.getElementById(\"st\");"
            + "function say(t,ok){st.textContent=t;st.className=\"st\"+(ok?\" ok\":\"\");}"
            + "function stop(){if(timer){clearInterval(timer);timer=null;}}"
            + "function poll(){if(!key||done)return;fetch(\"/api/login/qr/poll?key=\"+encodeURIComponent(key)).then(function(r){return r.json()}).then(function(d){"
            + "if(!d||!d.ok)return;if(d.status===\"waiting\")say(\"等待扫码\");"
            + "else if(d.status===\"scanned\")say(\"已扫码，请在手机上确认登录\");"
            + "else if(d.status===\"expired\"){stop();say(\"二维码已过期，请点击重新生成\");}"
            + "else if(d.status===\"confirmed\"){done=true;stop();say(\"登录成功\"+(d.login&&d.login.uname?\" · \"+d.login.uname:\"\")+\"，正在返回\",true);"
            + "setTimeout(function(){location.href=\"/?login=ok\";},900);}}).catch(function(){});}"
            + "function start(){stop();done=false;say(\"正在获取二维码\");qr.innerHTML='<span class=\"ph\">二维码生成中</span>';"
            + "fetch(\"/api/login/qr\").then(function(r){return r.json()}).then(function(d){if(!d||!d.ok)throw new Error((d&&d.error)||\"生成失败\");"
            + "key=d.key;qr.innerHTML='<img alt=\"B 站登录二维码\" src=\"/api/login/qr.png?key='+encodeURIComponent(key)+'&t='+Date.now()+'\">';"
            + "say(\"等待扫码\");timer=setInterval(poll,2000);poll();}).catch(function(e){"
            + "qr.innerHTML='<span class=\"ph\">生成失败</span>';say((e&&e.message)||\"生成二维码失败\");});}"
            + "document.getElementById(\"again\").addEventListener(\"click\",start);"
            + "document.getElementById(\"back\").addEventListener(\"click\",function(){location.href=\"/\";});start();})();</script></body></html>";
}
