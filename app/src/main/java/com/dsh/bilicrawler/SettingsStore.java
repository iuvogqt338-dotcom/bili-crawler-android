package com.dsh.bilicrawler;

import android.content.Context;
import android.os.Environment;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Persists user settings and download history inside app-private storage,
 * and resolves a writable video output directory.
 */
public final class SettingsStore {
    private final Context ctx;
    private final File settingsFile;
    private final File historyFile;
    private final Object settingsLock = new Object();
    private final Object historyLock = new Object();

    public SettingsStore(Context ctx) {
        this.ctx = ctx.getApplicationContext();
        File cfgDir = new File(this.ctx.getFilesDir(), "bili-crawler");
        if (!cfgDir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            cfgDir.mkdirs();
        }
        this.settingsFile = new File(cfgDir, "settings.json");
        this.historyFile = new File(cfgDir, "history.json");
    }

    public String defaultDir() {
        List<File> candidates = new ArrayList<>();
        File pubDl = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
        if (pubDl != null) {
            candidates.add(new File(pubDl, "DSH-Go/videos"));
        }
        File extFiles = ctx.getExternalFilesDir(Environment.DIRECTORY_MOVIES);
        if (extFiles != null) {
            candidates.add(new File(extFiles, "videos"));
        }
        candidates.add(new File(ctx.getFilesDir(), "videos"));

        for (File dir : candidates) {
            if (isWritableDir(dir)) {
                return dir.getAbsolutePath();
            }
        }
        return new File(ctx.getFilesDir(), "videos").getAbsolutePath();
    }

    public static boolean isWritableDir(File dir) {
        if (dir == null) return false;
        try {
            if (!dir.exists() && !dir.mkdirs()) {
                return false;
            }
            if (!dir.isDirectory()) return false;
            File probe = new File(dir, ".write_test_" + System.nanoTime());
            try (FileOutputStream fos = new FileOutputStream(probe)) {
                fos.write(1);
            }
            //noinspection ResultOfMethodCallIgnored
            probe.delete();
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    public JSONObject loadSettings() {
        synchronized (settingsLock) {
            JSONObject def = defaultSettings();
            if (!settingsFile.isFile()) return def;
            try {
                String raw = readText(settingsFile);
                JSONObject obj = new JSONObject(raw);
                for (String key : new String[]{
                        "cookie", "dy_cookie", "xhs_cookie", "ks_cookie", "wb_cookie", "yt_cookie",
                        "dir", "quality", "kind", "codec", "name_tpl"
                }) {
                    if (obj.has(key)) {
                        def.put(key, obj.optString(key, def.optString(key)));
                    }
                }
                int conc = obj.optInt("concurrency", 3);
                def.put("concurrency", Math.max(1, Math.min(5, conc)));
            } catch (Exception ignored) {
            }
            return def;
        }
    }

    public JSONObject saveSettings(JSONObject patch) {
        synchronized (settingsLock) {
            JSONObject cur = loadSettings();
            if (patch != null) {
                try {
                    for (String key : new String[]{
                        "cookie", "dy_cookie", "xhs_cookie", "ks_cookie", "wb_cookie", "yt_cookie",
                        "dir", "quality", "kind", "codec", "name_tpl"
                }) {
                        if (patch.has(key)) {
                            cur.put(key, patch.optString(key, "").trim());
                        }
                    }
                    if (patch.has("concurrency")) {
                        int c = patch.optInt("concurrency", 3);
                        cur.put("concurrency", Math.max(1, Math.min(5, c)));
                    }
                } catch (Exception ignored) {
                }
            }
            writeTextAtomic(settingsFile, cur.toString());
            return cur;
        }
    }

    public String getCookie() {
        String c = loadSettings().optString("cookie", "").trim();
        if (c.isEmpty()) return "";
        return c.contains("=") ? c : ("SESSDATA=" + c);
    }

    public String getPlatformCookie(String platId) {
        if ("BL".equals(platId)) return getCookie();
        String key;
        switch (platId == null ? "" : platId) {
            case "DY": key = "dy_cookie"; break;
            case "XHS": key = "xhs_cookie"; break;
            case "KS": key = "ks_cookie"; break;
            case "WB": key = "wb_cookie"; break;
            case "YT": key = "yt_cookie"; break;
            default: return "";
        }
        return loadSettings().optString(key, "").trim();
    }

    public String getEffectiveDir() {
        String custom = loadSettings().optString("dir", "").trim();
        if (!custom.isEmpty() && isWritableDir(new File(custom))) {
            return custom;
        }
        return defaultDir();
    }

    public JSONArray readHistory() {
        synchronized (historyLock) {
            if (!historyFile.isFile()) return new JSONArray();
            try {
                return new JSONArray(readText(historyFile));
            } catch (Exception e) {
                return new JSONArray();
            }
        }
    }

    public void addHistory(JSONObject rec) {
        synchronized (historyLock) {
            String newPath = rec.optString("path", "");
            JSONArray old = readHistory();
            JSONArray next = new JSONArray();
            next.put(rec);
            for (int i = 0; i < old.length() && next.length() < 200; i++) {
                JSONObject item = old.optJSONObject(i);
                if (item != null && !newPath.equals(item.optString("path", ""))) {
                    next.put(item);
                }
            }
            writeTextAtomic(historyFile, next.toString());
        }
    }

    public boolean deleteHistory(String path) {
        synchronized (historyLock) {
            JSONArray old = readHistory();
            JSONArray next = new JSONArray();
            boolean removed = false;
            for (int i = 0; i < old.length(); i++) {
                JSONObject item = old.optJSONObject(i);
                if (item == null) continue;
                if (path.equals(item.optString("path", ""))) {
                    removed = true;
                } else {
                    next.put(item);
                }
            }
            if (removed) {
                writeTextAtomic(historyFile, next.toString());
            }
            return removed;
        }
    }

    public void clearHistory() {
        synchronized (historyLock) {
            writeTextAtomic(historyFile, "[]");
        }
    }

    private JSONObject defaultSettings() {
        JSONObject d = new JSONObject();
        try {
            d.put("cookie", "");
            d.put("dy_cookie", "");
            d.put("xhs_cookie", "");
            d.put("ks_cookie", "");
            d.put("wb_cookie", "");
            d.put("yt_cookie", "");
            d.put("dir", "");
            d.put("quality", "1080P");
            d.put("kind", "video");
            d.put("codec", "avc");
            d.put("name_tpl", "{title}_{bvid}_{quality}");
            d.put("concurrency", 3);
        } catch (Exception ignored) {
        }
        return d;
    }

    private static String readText(File f) throws Exception {
        try (FileInputStream fis = new FileInputStream(f);
             ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = fis.read(buf)) > 0) {
                bos.write(buf, 0, n);
            }
            return new String(bos.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private static void writeTextAtomic(File target, String content) {
        try {
            File tmp = new File(target.getParentFile(), target.getName() + ".tmp");
            try (FileOutputStream fos = new FileOutputStream(tmp)) {
                fos.write(content.getBytes(StandardCharsets.UTF_8));
                fos.getFD().sync();
            }
            if (!tmp.renameTo(target)) {
                try (FileOutputStream fos = new FileOutputStream(target)) {
                    fos.write(content.getBytes(StandardCharsets.UTF_8));
                }
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            }
        } catch (Exception ignored) {
        }
    }
}
