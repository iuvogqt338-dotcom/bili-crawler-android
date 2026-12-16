package com.dsh.bilicrawler;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Manages concurrent download tasks, Range resume, MediaMuxer merging, and history logging.
 */
public final class DownloadManager {

    public interface QueueListener {
        void onQueueUpdated(int activeCount, String summary);
    }

    public static final class CancelledException extends Exception {}

    public static final class Job {
        public final String id = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        public final JSONObject payload;
        public final AtomicBoolean cancelled = new AtomicBoolean(false);
        public final long createdMs = System.currentTimeMillis();

        public String status = "pending";
        public String stage = "排队";
        public long total = 0L;
        public long downloaded = 0L;
        public double speed = 0.0;
        public String path = "";
        public final List<String> files = new ArrayList<>();
        public String note = "";
        public String error = "";
        public String title;
        public final Deque<String> logs = new ArrayDeque<>();
        public long updatedMs = createdMs;

        private long lastBytes = 0L;
        private long lastSpeedTs = createdMs;

        Job(JSONObject payload) {
            this.payload = payload != null ? payload : new JSONObject();
            this.title = this.payload.optString("title", "");
        }

        synchronized void log(String msg) {
            if (logs.size() >= 200) logs.removeFirst();
            String ts = new SimpleDateFormat("HH:mm:ss", Locale.ROOT).format(new Date());
            logs.addLast(ts + " " + msg);
            updatedMs = System.currentTimeMillis();
        }

        synchronized void addBytes(long n) {
            long now = System.currentTimeMillis();
            downloaded += n;
            long dt = now - lastSpeedTs;
            if (dt >= 500L) {
                speed = (downloaded - lastBytes) * 1000.0 / dt;
                lastBytes = downloaded;
                lastSpeedTs = now;
            }
            updatedMs = now;
        }

        public synchronized JSONObject snapshot() {
            JSONObject o = new JSONObject();
            try {
                double prog = total > 0
                        ? (downloaded * 100.0 / total)
                        : ("done".equals(status) ? 100.0 : 0.0);
                if (!"done".equals(status)) {
                    prog = Math.min(prog, 99.0);
                }
                double eta = (speed > 1024.0 && total > downloaded)
                        ? (total - downloaded) / speed
                        : 0.0;
                o.put("id", id);
                o.put("status", status);
                o.put("stage", stage);
                o.put("progress", Math.round(prog * 10.0) / 10.0);
                o.put("total", total);
                o.put("downloaded", downloaded);
                o.put("speed", Math.round(speed * 10.0) / 10.0);
                o.put("eta", Math.round(eta * 10.0) / 10.0);
                o.put("path", path);
                o.put("files", new JSONArray(files));
                o.put("note", note);
                o.put("error", error);
                o.put("title", title);
                o.put("url", payload.optString("url", ""));
                if (payload.has("qn")) o.put("qn", payload.optInt("qn"));
                o.put("quality", payload.optString("quality", ""));
                o.put("kind", payload.optString("kind", "video"));
                if (payload.has("page") && !payload.isNull("page")) o.put("page", payload.optInt("page"));
                o.put("dir", payload.optString("dir", ""));
                o.put("fname", payload.optString("fname", ""));
                JSONArray logArr = new JSONArray();
                int skip = Math.max(0, logs.size() - 40);
                int idx = 0;
                for (String line : logs) {
                    if (idx++ >= skip) logArr.put(line);
                }
                o.put("logs", logArr);
                o.put("created", createdMs / 1000.0);
                o.put("updated", updatedMs / 1000.0);
            } catch (Exception ignored) {}
            return o;
        }
    }

    private final Context ctx;
    private final SettingsStore store;
    private final BiliClient bili;
    private final PlatformExtractor extractor;
    private final QueueListener listener;

    private final Map<String, Job> jobs = Collections.synchronizedMap(new LinkedHashMap<>());
    private final ExecutorService executor = Executors.newCachedThreadPool();
    private final Object gate = new Object();
    private int activeWorkers = 0;

    public DownloadManager(Context ctx, SettingsStore store, BiliClient bili,
                           PlatformExtractor extractor, QueueListener listener) {
        this.ctx = ctx.getApplicationContext();
        this.store = store;
        this.bili = bili;
        this.extractor = extractor;
        this.listener = listener;
    }

    public Job submit(JSONObject payload) {
        Job job = new Job(payload);
        synchronized (jobs) {
            jobs.put(job.id, job);
            while (jobs.size() > 80) {
                String victim = null;
                for (Map.Entry<String, Job> e : jobs.entrySet()) {
                    String st = e.getValue().status;
                    if ("done".equals(st) || "error".equals(st) || "cancelled".equals(st)) {
                        victim = e.getKey();
                        break;
                    }
                }
                if (victim != null) jobs.remove(victim);
                else break;
            }
        }
        notifyListener();
        executor.execute(() -> runJob(job));
        return job;
    }

    public Job getJob(String id) {
        return jobs.get(id);
    }

    public JSONArray listJobs() {
        List<Job> list;
        synchronized (jobs) {
            list = new ArrayList<>(jobs.values());
        }
        Collections.sort(list, (a, b) -> Long.compare(b.createdMs, a.createdMs));
        JSONArray arr = new JSONArray();
        for (int i = 0; i < Math.min(40, list.size()); i++) {
            arr.put(list.get(i).snapshot());
        }
        return arr;
    }

    public boolean cancel(String id) {
        Job j = jobs.get(id);
        if (j == null) return false;
        j.cancelled.set(true);
        notifyListener();
        return true;
    }

    private void acquireGate() throws InterruptedException {
        synchronized (gate) {
            int limit = Math.max(1, Math.min(5, store.loadSettings().optInt("concurrency", 3)));
            while (activeWorkers >= limit) {
                gate.wait(500L);
                limit = Math.max(1, Math.min(5, store.loadSettings().optInt("concurrency", 3)));
            }
            activeWorkers++;
        }
    }

    private void releaseGate() {
        synchronized (gate) {
            activeWorkers = Math.max(0, activeWorkers - 1);
            gate.notifyAll();
        }
    }

    private void notifyListener() {
        if (listener == null) return;
        int active = 0;
        String firstTitle = "";
        synchronized (jobs) {
            for (Job j : jobs.values()) {
                if ("pending".equals(j.status) || "running".equals(j.status)) {
                    active++;
                    if (firstTitle.isEmpty()) firstTitle = j.title;
                }
            }
        }
        String summary = active > 0
                ? ("正在处理 " + active + " 个任务" + (firstTitle.isEmpty() ? "" : (" · " + firstTitle)))
                : "本地服务运行中";
        listener.onQueueUpdated(active, summary);
    }

    private void runJob(Job job) {
        File tmpDir = null;
        boolean acquired = false;
        try {
            acquireGate();
            acquired = true;
            if (job.cancelled.get()) throw new CancelledException();

            synchronized (job) {
                job.status = "running";
                job.stage = "解析链接";
            }
            notifyListener();

            JSONObject p = job.payload;
            Integer pageNo = (p.has("page") && !p.isNull("page") && p.optInt("page", 0) > 0)
                    ? p.optInt("page") : null;
            String rawUrl = p.optString("url", "");
            if (rawUrl.isEmpty()) rawUrl = p.optString("bvid", "");

            String plat = PlatformExtractor.detectPlatform(rawUrl);
            boolean isBili = (plat == null || "BL".equals(plat));

            JSONObject info;
            PlatformExtractor.ParsedMedia extMedia = null;
            if (isBili) {
                info = bili.parse(rawUrl, pageNo);
            } else {
                extMedia = extractor.parse(rawUrl);
                info = extMedia.toApiJson();
            }

            synchronized (job) {
                job.title = info.optString("title", "视频");
            }
            job.log("标题：" + job.title);
            notifyListener();

            String kind = p.optString("kind", "video").toLowerCase(Locale.ROOT);
            if (!"video".equals(kind) && !"audio".equals(kind) && !"cover".equals(kind)
                    && !"danmaku".equals(kind) && !"subtitle".equals(kind)) {
                kind = "video";
            }
            int wantQn = p.optInt("qn", 0);
            if (wantQn <= 0) wantQn = info.optInt("default_qn", 80);

            String customDir = p.optString("dir", "").trim();
            File outDir = customDir.isEmpty() ? new File(store.getEffectiveDir()) : new File(customDir);
            if (!SettingsStore.isWritableDir(outDir)) {
                outDir = new File(store.getEffectiveDir());
                if (!SettingsStore.isWritableDir(outDir)) {
                    outDir = new File(store.defaultDir());
                }
            }

            String ext = kindExt(kind);
            String fname = p.optString("fname", "").trim();
            if (fname.isEmpty()) {
                String pid = info.optJSONObject("platform") != null
                        ? info.getJSONObject("platform").optString("id", "DL") : "DL";
                fname = pid + "_" + safeName(info.optString("raw_title", info.optString("bvid", "video")), 48)
                        + "_" + info.optString("bvid", "") + "_" + BiliClient.qnLabel(wantQn, "") + ext;
            }
            fname = safeName(new File(fname).getName(), 110);
            int dot = fname.lastIndexOf('.');
            String stem = (dot > 0 ? fname.substring(0, dot) : fname);
            if (stem.isEmpty()) stem = info.optString("bvid", "video");
            fname = stem + ext;

            File outFile = uniquePath(new File(outDir, fname));
            tmpDir = new File(outDir, ".part_" + job.id);
            //noinspection ResultOfMethodCallIgnored
            tmpDir.mkdirs();

            Map<String, String> dlHeaders = new LinkedHashMap<>();
            if (isBili) {
                dlHeaders.put("User-Agent", BiliClient.UA_PC);
                dlHeaders.put("Referer", "https://www.bilibili.com/");
                dlHeaders.put("Origin", "https://www.bilibili.com");
                dlHeaders.put("Accept", "*/*");
                dlHeaders.put("Accept-Language", "zh-CN,zh;q=0.9");
                String ck = store.getCookie();
                if (!ck.isEmpty()) dlHeaders.put("Cookie", ck);
            } else {
                dlHeaders.putAll(extMedia.downloadHeaders);
            }

            String bvid = info.optString("bvid", "");
            long cid = info.optLong("cid", 0);
            long aid = info.optLong("aid", 0);

            if ("cover".equals(kind)) {
                String coverUrl = info.optString("cover", "");
                if (coverUrl.isEmpty()) throw new BiliClient.BiliException(-1, "视频没有封面地址");
                if (coverUrl.startsWith("//")) coverUrl = "https:" + coverUrl;
                downloadSingleBytes(coverUrl, outFile, job, dlHeaders, "下载封面");
                finishFile(job, outFile);
            } else if (!isBili) {
                if ("danmaku".equals(kind) || "subtitle".equals(kind)) {
                    throw new BiliClient.BiliException(-1, "当前仅哔哩哔哩支持下载弹幕或字幕");
                }
                PlatformExtractor.StreamOption choice = extMedia.pick(wantQn);
                if (choice == null || choice.videoUrl.isEmpty()) {
                    throw new BiliClient.BiliException(-1, "没有可用的媒体流");
                }
                if ("audio".equals(kind)) {
                    String srcUrl = !choice.audioUrl.isEmpty() ? choice.audioUrl : choice.videoUrl;
                    File tmpAudio = new File(tmpDir, "audio_src.mp4");
                    synchronized (job) { job.stage = "下载音频"; }
                    downloadUrls(Collections.singletonList(srcUrl), tmpAudio, job, dlHeaders, "音频", false);
                    synchronized (job) { job.stage = "封装音频"; }
                    try {
                        MuxerUtil.remuxAudio(tmpAudio.getAbsolutePath(), outFile.getAbsolutePath());
                        finishFile(job, outFile);
                    } catch (Exception muxErr) {
                        File rawOut = replaceExt(outFile, ".m4a");
                        moveFile(tmpAudio, rawOut);
                        finishFile(job, rawOut);
                    }
                } else if (!choice.audioUrl.isEmpty()) {
                    // Split video + audio streams (e.g. YouTube adaptiveFormats)
                    List<String> vUrls = Collections.singletonList(choice.videoUrl);
                    List<String> aUrls = Collections.singletonList(choice.audioUrl);
                    long vEst = probeSize(vUrls, dlHeaders);
                    long aEst = probeSize(aUrls, dlHeaders);
                    if (vEst > 0 && aEst > 0) synchronized (job) { job.total = vEst + aEst; }
                    synchronized (job) { job.stage = "下载视频流"; }
                    File vtmp = new File(tmpDir, "video.mp4");
                    downloadUrls(vUrls, vtmp, job, dlHeaders, "视频", vEst > 0 && aEst > 0);
                    synchronized (job) { job.stage = "下载音频流"; }
                    File atmp = new File(tmpDir, "audio.m4a");
                    downloadUrls(aUrls, atmp, job, dlHeaders, "音频", vEst > 0 && aEst > 0);
                    synchronized (job) { job.stage = "合并音视频"; }
                    try {
                        MuxerUtil.mergeAv(vtmp.getAbsolutePath(), atmp.getAbsolutePath(), outFile.getAbsolutePath());
                        finishFile(job, outFile);
                    } catch (Exception muxErr) {
                        File vOut = replaceExt(outFile, ".video.mp4");
                        File aOut = replaceExt(outFile, ".audio.m4a");
                        moveFile(vtmp, vOut);
                        moveFile(atmp, aOut);
                        synchronized (job) {
                            job.path = vOut.getAbsolutePath();
                            job.files.clear();
                            job.files.add(vOut.getAbsolutePath());
                            job.files.add(aOut.getAbsolutePath());
                            job.note = "已分离保存画面与音轨";
                        }
                    }
                } else {
                    synchronized (job) { job.stage = "下载视频"; }
                    File vtmp = new File(tmpDir, "video.mp4");
                    downloadUrls(Collections.singletonList(choice.videoUrl), vtmp, job, dlHeaders, "视频", false);
                    moveFile(vtmp, outFile);
                    finishFile(job, outFile);
                }
            } else if ("danmaku".equals(kind)) {
                synchronized (job) { job.stage = "获取弹幕"; }
                String dmUrl = "https://api.bilibili.com/x/v1/dm/list.so?oid=" + cid + "&type=1";
                byte[] body = BiliClient.httpGetBytes(dmUrl, dlHeaders, 30000, 2);
                String preview = new String(body, 0, Math.min(body.length, 2000), StandardCharsets.UTF_8);
                if (preview.trim().isEmpty()) throw new BiliClient.BiliException(-1, "弹幕内容为空");
                if (!preview.contains("<d ") && !preview.contains("<?xml")) {
                    throw new BiliClient.BiliException(-1, "弹幕返回不是 XML（可能被风控）");
                }
                try (FileOutputStream fos = new FileOutputStream(outFile)) {
                    fos.write(body);
                }
                synchronized (job) {
                    job.total = body.length;
                    job.downloaded = body.length;
                }
                finishFile(job, outFile);
            } else if ("subtitle".equals(kind)) {
                synchronized (job) { job.stage = "生成字幕"; }
                String srt = bili.fetchSubtitleSrt(bvid, cid, aid);
                byte[] bytes = srt.getBytes(StandardCharsets.UTF_8);
                try (FileOutputStream fos = new FileOutputStream(outFile)) {
                    // UTF-8 BOM for Android players compatibility
                    fos.write(new byte[]{(byte) 0xEF, (byte) 0xBB, (byte) 0xBF});
                    fos.write(bytes);
                }
                synchronized (job) {
                    job.total = bytes.length + 3L;
                    job.downloaded = bytes.length + 3L;
                }
                finishFile(job, outFile);
            } else {
                JSONObject play = bili.apiPlayurl(bvid, cid, 127);
                JSONArray durl = play.optJSONArray("durl");
                if (durl != null && durl.length() > 0) {
                    synchronized (job) { job.stage = "下载整段视频"; }
                    JSONObject d0 = durl.getJSONObject(0);
                    long sz = d0.optLong("size", 0);
                    if (sz > 0) synchronized (job) { job.total = sz; }
                    List<String> urls = collectUrls(d0.optString("url", ""),
                            d0.optJSONArray("backup_url"), d0.optJSONArray("backupUrl"));
                    File tmpSingle = new File(tmpDir, "single.flv");
                    downloadUrls(urls, tmpSingle, job, dlHeaders, "整段", false);

                    synchronized (job) { job.stage = "封装"; }
                    if ("audio".equals(kind)) {
                        MuxerUtil.remuxAudio(tmpSingle.getAbsolutePath(), outFile.getAbsolutePath());
                        finishFile(job, outFile);
                    } else {
                        try {
                            MuxerUtil.mergeAv(tmpSingle.getAbsolutePath(), tmpSingle.getAbsolutePath(), outFile.getAbsolutePath());
                            finishFile(job, outFile);
                        } catch (Exception muxErr) {
                            File flvOut = replaceExt(outFile, ".flv");
                            moveFile(tmpSingle, flvOut);
                            synchronized (job) {
                                job.note = "原格式直出（容器不支持内置重封装）";
                            }
                            finishFile(job, flvOut);
                        }
                    }
                } else {
                    String codecPref = store.loadSettings().optString("codec", "avc");
                    JSONObject[] streams = BiliClient.pickStreams(play, wantQn, codecPref);
                    JSONObject video = streams[0];
                    JSONObject audio = streams[1];

                    if ("audio".equals(kind)) {
                        if (audio == null) throw new BiliClient.BiliException(-1, "没有可用的独立音轨");
                        List<String> aUrls = collectUrls(
                                optFirstString(audio, "baseUrl", "base_url"),
                                audio.optJSONArray("backupUrl"), audio.optJSONArray("backup_url"));
                        File atmp = new File(tmpDir, "audio.m4s");
                        downloadUrls(aUrls, atmp, job, dlHeaders, "音频", false);
                        synchronized (job) { job.stage = "封装音频"; }
                        try {
                            MuxerUtil.remuxAudio(atmp.getAbsolutePath(), outFile.getAbsolutePath());
                            finishFile(job, outFile);
                        } catch (Exception muxErr) {
                            File rawOut = replaceExt(outFile, ".m4s");
                            moveFile(atmp, rawOut);
                            synchronized (job) { job.note = "已保存原始音轨：" + shortMsg(muxErr); }
                            finishFile(job, rawOut);
                        }
                    } else {
                        if (video == null) {
                            throw new BiliClient.BiliException(-1, "没有可用的视频流：可能是充电专属 / 需登录 / 地区限制");
                        }
                        List<String> vUrls = collectUrls(
                                optFirstString(video, "baseUrl", "base_url"),
                                video.optJSONArray("backupUrl"), video.optJSONArray("backup_url"));
                        List<String> aUrls = audio != null ? collectUrls(
                                optFirstString(audio, "baseUrl", "base_url"),
                                audio.optJSONArray("backupUrl"), audio.optJSONArray("backup_url")) : Collections.emptyList();

                        // Pre-probe combined total size so the progress bar never jumps backwards
                        long vEst = probeSize(vUrls, dlHeaders);
                        long aEst = !aUrls.isEmpty() ? probeSize(aUrls, dlHeaders) : 0L;
                        if (vEst > 0 && aEst > 0) {
                            synchronized (job) { job.total = vEst + aEst; }
                        }

                        synchronized (job) { job.stage = "下载视频流"; }
                        File vtmp = new File(tmpDir, "video.m4s");
                        downloadUrls(vUrls, vtmp, job, dlHeaders, "视频", vEst > 0 && aEst > 0);

                        File atmp = null;
                        if (!aUrls.isEmpty()) {
                            synchronized (job) { job.stage = "下载音频流"; }
                            atmp = new File(tmpDir, "audio.m4s");
                            downloadUrls(aUrls, atmp, job, dlHeaders, "音频", vEst > 0 && aEst > 0);
                        }

                        if (atmp != null) {
                            synchronized (job) { job.stage = "合并音视频"; }
                            try {
                                MuxerUtil.mergeAv(vtmp.getAbsolutePath(), atmp.getAbsolutePath(), outFile.getAbsolutePath());
                                finishFile(job, outFile);
                            } catch (Exception muxErr) {
                                job.log("MediaMuxer 合并失败：" + shortMsg(muxErr));
                                File vOut = replaceExt(outFile, ".video.mp4");
                                File aOut = replaceExt(outFile, ".audio.m4a");
                                moveFile(vtmp, vOut);
                                moveFile(atmp, aOut);
                                synchronized (job) {
                                    job.path = vOut.getAbsolutePath();
                                    job.files.clear();
                                    job.files.add(vOut.getAbsolutePath());
                                    job.files.add(aOut.getAbsolutePath());
                                    job.note = "流格式不支持硬合并，已分离保存画面与音轨";
                                }
                            }
                        } else {
                            moveFile(vtmp, outFile);
                            finishFile(job, outFile);
                        }
                    }
                }
            }

            File finalFile = new File(job.path);
            long size = finalFile.isFile() ? finalFile.length() : 0L;
            synchronized (job) {
                job.status = "done";
                job.stage = "完成";
                job.total = job.downloaded > 0 ? job.downloaded : size;
                if (job.note.isEmpty()) {
                    job.note = String.format(Locale.ROOT, "%s · %.1f MB",
                            BiliClient.qnLabel(wantQn, ""), size / 1048576.0);
                }
            }
            job.log("完成：" + job.path);

            for (String fp : job.files) {
                MediaScannerConnection.scanFile(ctx, new String[]{fp}, null, null);
                publishToSystemDownloadsIfPrivate(fp);
            }

            JSONObject rec = new JSONObject();
            rec.put("ts", System.currentTimeMillis() / 1000.0);
            rec.put("title", info.optString("title", ""));
            rec.put("url", info.optString("url", ""));
            rec.put("bvid", bvid);
            rec.put("path", job.path);
            rec.put("size", size);
            rec.put("qn", wantQn);
            rec.put("quality", BiliClient.qnLabel(wantQn, ""));
            store.addHistory(rec);
        } catch (CancelledException ce) {
            synchronized (job) {
                job.status = "cancelled";
                job.stage = "已取消";
            }
            job.log("任务已取消");
        } catch (BiliClient.BiliException be) {
            synchronized (job) {
                job.status = "error";
                job.error = "接口错误（" + be.code + "）：" + be.getMessage();
            }
            job.log(job.error);
        } catch (Exception e) {
            synchronized (job) {
                job.status = "error";
                job.error = e.getClass().getSimpleName() + ": " + shortMsg(e);
            }
            job.log(job.error);
        } finally {
            if (acquired) releaseGate();
            deleteRecursive(tmpDir);
            notifyListener();
        }
    }

    private static void finishFile(Job job, File outFile) {
        synchronized (job) {
            job.path = outFile.getAbsolutePath();
            job.files.clear();
            job.files.add(job.path);
        }
    }

    private long probeSize(List<String> urls, Map<String, String> headers) {
        if (urls == null || urls.isEmpty()) return -1L;
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(urls.get(0)).openConnection();
            conn.setRequestMethod("HEAD");
            conn.setConnectTimeout(6000);
            conn.setReadTimeout(6000);
            for (Map.Entry<String, String> e : headers.entrySet()) {
                conn.setRequestProperty(e.getKey(), e.getValue());
            }
            int code = conn.getResponseCode();
            if (code >= 200 && code < 400) {
                long len = conn.getContentLengthLong();
                if (len > 0) return len;
            }
        } catch (Exception ignored) {
        } finally {
            if (conn != null) conn.disconnect();
        }
        return -1L;
    }

    private void downloadSingleBytes(String urlStr, File dest, Job job, Map<String, String> headers, String phase) throws Exception {
        if (job.cancelled.get()) throw new CancelledException();
        synchronized (job) { job.stage = phase; }
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(urlStr).openConnection();
            conn.setConnectTimeout(30000);
            conn.setReadTimeout(30000);
            for (Map.Entry<String, String> e : headers.entrySet()) {
                conn.setRequestProperty(e.getKey(), e.getValue());
            }
            long total = conn.getContentLengthLong();
            if (total > 0) synchronized (job) { job.total = total; }
            try (InputStream is = conn.getInputStream(); FileOutputStream fos = new FileOutputStream(dest)) {
                byte[] buf = new byte[65536];
                int n;
                while ((n = is.read(buf)) > 0) {
                    if (job.cancelled.get()) throw new CancelledException();
                    fos.write(buf, 0, n);
                    job.addBytes(n);
                }
            }
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private void downloadUrls(List<String> urls, File dest, Job job, Map<String, String> headers,
                              String phase, boolean totalPreProbed) throws Exception {
        if (urls.isEmpty()) throw new IllegalStateException("没有可用的 CDN 地址");
        Exception last = null;
        for (String u : urls) {
            for (int attempt = 0; attempt < 3; attempt++) {
                if (job.cancelled.get()) throw new CancelledException();
                HttpURLConnection conn = null;
                try {
                    long done = dest.isFile() ? dest.length() : 0L;
                    conn = (HttpURLConnection) new URL(u).openConnection();
                    conn.setConnectTimeout(30000);
                    conn.setReadTimeout(45000);
                    for (Map.Entry<String, String> e : headers.entrySet()) {
                        conn.setRequestProperty(e.getKey(), e.getValue());
                    }
                    if (done > 0) {
                        conn.setRequestProperty("Range", "bytes=" + done + "-");
                    }
                    int code = conn.getResponseCode();
                    if (code >= 400) {
                        throw new IllegalStateException("CDN HTTP " + code);
                    }
                    long clen = conn.getContentLengthLong();
                    boolean append = (code == 206);
                    long partTotal = append ? (done + Math.max(0L, clen)) : Math.max(0L, clen);
                    if (!append) done = 0L;
                    if (!totalPreProbed && partTotal > 0) {
                        synchronized (job) {
                            job.total = Math.max(job.total, job.downloaded + Math.max(0L, partTotal - done));
                        }
                    }

                    try (InputStream is = conn.getInputStream();
                         RandomAccessFile raf = new RandomAccessFile(dest, "rw")) {
                        if (append) {
                            raf.seek(done);
                        } else {
                            raf.setLength(0L);
                            raf.seek(0L);
                        }
                        byte[] buf = new byte[131072];
                        int n;
                        while ((n = is.read(buf)) > 0) {
                            if (job.cancelled.get()) throw new CancelledException();
                            raf.write(buf, 0, n);
                            job.addBytes(n);
                        }
                    }
                    return;
                } catch (CancelledException ce) {
                    throw ce;
                } catch (Exception e) {
                    last = e;
                    job.log(phase + "分片重试(" + (attempt + 1) + ")：" + shortMsg(e));
                    Thread.sleep(1000L * (attempt + 1));
                } finally {
                    if (conn != null) conn.disconnect();
                }
            }
        }
        throw new IllegalStateException("下载失败：" + (last != null ? shortMsg(last) : "未知"));
    }

    private static List<String> collectUrls(String primary, JSONArray b1, JSONArray b2) {
        List<String> out = new ArrayList<>();
        if (primary != null && !primary.isEmpty()) out.add(primary);
        for (JSONArray arr : new JSONArray[]{b1, b2}) {
            if (arr == null) continue;
            for (int i = 0; i < arr.length(); i++) {
                String u = arr.optString(i, "");
                if (!u.isEmpty() && !out.contains(u)) out.add(u);
            }
        }
        return out;
    }

    private static String optFirstString(JSONObject o, String k1, String k2) {
        String s = o.optString(k1, "");
        return !s.isEmpty() ? s : o.optString(k2, "");
    }

    private static String kindExt(String kind) {
        switch (kind) {
            case "audio": return ".m4a";
            case "cover": return ".jpg";
            case "danmaku": return ".xml";
            case "subtitle": return ".srt";
            default: return ".mp4";
        }
    }

    public static String safeName(String s, int limit) {
        if (s == null) return "video";
        String cleaned = s.replaceAll("[\\\\/:*?\"<>|\\x00-\\x1f]", "_")
                .replaceAll("\\s+", " ")
                .trim();
        while (cleaned.startsWith(".")) cleaned = cleaned.substring(1);
        while (cleaned.endsWith(".")) cleaned = cleaned.substring(0, cleaned.length() - 1);
        if (cleaned.length() > limit) cleaned = cleaned.substring(0, limit);
        return cleaned.isEmpty() ? "video" : cleaned;
    }

    private static File uniquePath(File f) {
        if (!f.exists()) return f;
        String name = f.getName();
        int dot = name.lastIndexOf('.');
        String stem = dot >= 0 ? name.substring(0, dot) : name;
        String ext = dot >= 0 ? name.substring(dot) : "";
        File parent = f.getParentFile();
        for (int i = 1; i < 999; i++) {
            File cand = new File(parent, stem + "_" + i + ext);
            if (!cand.exists()) return cand;
        }
        return new File(parent, stem + "_" + (System.currentTimeMillis() / 1000L) + ext);
    }

    private static File replaceExt(File f, String newExt) {
        String name = f.getName();
        int dot = name.lastIndexOf('.');
        String stem = dot >= 0 ? name.substring(0, dot) : name;
        return uniquePath(new File(f.getParentFile(), stem + newExt));
    }

    private static void moveFile(File src, File dst) throws Exception {
        if (src.renameTo(dst)) return;
        try (java.io.FileInputStream fis = new java.io.FileInputStream(src);
             FileOutputStream fos = new FileOutputStream(dst)) {
            byte[] buf = new byte[131072];
            int n;
            while ((n = fis.read(buf)) > 0) fos.write(buf, 0, n);
        }
        //noinspection ResultOfMethodCallIgnored
        src.delete();
    }

    private void publishToSystemDownloadsIfPrivate(String filePath) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return;
        try {
            File src = new File(filePath);
            if (!src.isFile()) return;
            File pubDl = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
            if (pubDl != null && src.getAbsolutePath().startsWith(pubDl.getAbsolutePath())) {
                return; // Already saved directly inside system Download folder
            }
            ContentResolver cr = ctx.getContentResolver();
            ContentValues cv = new ContentValues();
            cv.put(MediaStore.Downloads.DISPLAY_NAME, src.getName());
            String lower = src.getName().toLowerCase(Locale.ROOT);
            String mime = lower.endsWith(".mp4") ? "video/mp4"
                    : (lower.endsWith(".m4a") ? "audio/mp4"
                    : (lower.endsWith(".jpg") ? "image/jpeg" : "application/octet-stream"));
            cv.put(MediaStore.Downloads.MIME_TYPE, mime);
            cv.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
            cv.put(MediaStore.Downloads.IS_PENDING, 1);
            Uri uri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
            if (uri == null) return;
            try (java.io.FileInputStream fis = new java.io.FileInputStream(src);
                 java.io.OutputStream os = cr.openOutputStream(uri)) {
                if (os != null) {
                    byte[] buf = new byte[131072];
                    int n;
                    while ((n = fis.read(buf)) > 0) os.write(buf, 0, n);
                }
            }
            cv.clear();
            cv.put(MediaStore.Downloads.IS_PENDING, 0);
            cr.update(uri, cv, null, null);
        } catch (Exception ignored) {}
    }

    private static void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) {
                for (File c : children) deleteRecursive(c);
            }
        }
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }

    private static String shortMsg(Throwable t) {
        if (t == null || t.getMessage() == null) return "未知错误";
        String m = t.getMessage();
        return m.length() > 160 ? m.substring(0, 160) : m;
    }
}
