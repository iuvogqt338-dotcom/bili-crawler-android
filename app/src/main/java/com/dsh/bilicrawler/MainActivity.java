package com.dsh.bilicrawler;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.IBinder;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import org.json.JSONObject;

/**
 * Main host activity embedding the WebView UI, Android permission prompts,
 * Share-intent handler, fullscreen video, and clipboard bridge.
 */
public final class MainActivity extends Activity {
    private static final int REQ_PERMS = 101;

    private WebView webView;
    private FrameLayout rootLayout;
    private View customView;
    private WebChromeClient.CustomViewCallback customViewCallback;

    private boolean bound = false;
    private boolean pageLoaded = false;
    private String pendingShareText = null;
    private boolean promptedStorage = false;
    private String themeMode = "auto";

    private final ServiceConnection conn = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            bound = true;
            CrawlerService.LocalBinder binder = (CrawlerService.LocalBinder) service;
            int port = binder.getPort();
            if (port > 0 && webView != null && webView.getUrl() == null) {
                webView.loadUrl("http://127.0.0.1:" + port + "/");
            }
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            bound = false;
        }
    };

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        rootLayout = new FrameLayout(this);
        webView = new WebView(this);
        syncSystemBars();
        WebSettings ws = webView.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setDatabaseEnabled(true);
        ws.setMediaPlaybackRequiresUserGesture(false);
        ws.setAllowFileAccess(true);
        ws.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);

        webView.addJavascriptInterface(new AndroidBridge(), "AndroidApp");

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri uri = request.getUrl();
                String host = uri.getHost();
                if ("127.0.0.1".equals(host) || "localhost".equals(host)) {
                    return false;
                }
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, uri));
                } catch (Exception ignored) {}
                return true;
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                pageLoaded = true;
                deliverPendingShare();
            }
        });

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onShowCustomView(View view, CustomViewCallback callback) {
                if (customView != null) {
                    callback.onCustomViewHidden();
                    return;
                }
                customView = view;
                customViewCallback = callback;
                customView.setBackgroundColor(Color.BLACK);
                rootLayout.addView(customView, new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
                webView.setVisibility(View.GONE);
            }

            @Override
            public void onHideCustomView() {
                if (customView == null) return;
                rootLayout.removeView(customView);
                customView = null;
                if (customViewCallback != null) {
                    customViewCallback.onCustomViewHidden();
                    customViewCallback = null;
                }
                webView.setVisibility(View.VISIBLE);
            }
        });

        rootLayout.addView(webView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(rootLayout);

        extractShareIntent(getIntent());
        requestPermissionsIfNeeded();

        Intent svc = new Intent(this, CrawlerService.class);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(svc);
        } else {
            startService(svc);
        }
        bindService(svc, conn, Context.BIND_AUTO_CREATE);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        extractShareIntent(intent);
        deliverPendingShare();
    }

    @Override
    protected void onResume() {
        super.onResume();
        syncSystemBars();
        if (webView != null && pageLoaded) {
            webView.evaluateJavascript("if(window.__refreshDirAfterPerm)window.__refreshDirAfterPerm();", null);
        }
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        syncSystemBars();
    }

    private boolean isNightActive() {
        if ("dark".equals(themeMode)) return true;
        if ("light".equals(themeMode)) return false;
        return (getResources().getConfiguration().uiMode
                & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
    }

    private void syncSystemBars() {
        boolean isNight = isNightActive();
        int bg = Color.parseColor(isNight ? "#141415" : "#FAFAFA");
        int nav = Color.parseColor(isNight ? "#19191B" : "#FFFFFF");
        if (rootLayout != null) rootLayout.setBackgroundColor(bg);
        if (webView != null) webView.setBackgroundColor(bg);
        getWindow().setStatusBarColor(bg);
        getWindow().setNavigationBarColor(nav);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            View decor = getWindow().getDecorView();
            int flags = decor.getSystemUiVisibility();
            if (!isNight) {
                flags |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
            } else {
                flags &= ~View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                if (!isNight) {
                    flags |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
                } else {
                    flags &= ~View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
                }
            }
            decor.setSystemUiVisibility(flags);
        }
    }

    @Override
    protected void onDestroy() {
        if (bound) {
            try { unbindService(conn); } catch (Exception ignored) {}
            bound = false;
        }
        if (webView != null) {
            webView.destroy();
        }
        super.onDestroy();
    }

    @SuppressWarnings("deprecation")
    @Override
    public void onBackPressed() {
        if (customView != null) {
            rootLayout.removeView(customView);
            customView = null;
            if (customViewCallback != null) {
                customViewCallback.onCustomViewHidden();
                customViewCallback = null;
            }
            webView.setVisibility(View.VISIBLE);
            return;
        }
        if (webView != null && pageLoaded) {
            webView.evaluateJavascript("(function(){return window.__handleBack?window.__handleBack():false;})()", val -> {
                if ("true".equals(val)) return;
                runOnUiThread(() -> {
                    if (webView.canGoBack()) {
                        webView.goBack();
                    } else {
                        MainActivity.super.onBackPressed();
                    }
                });
            });
            return;
        }
        super.onBackPressed();
    }

    private void extractShareIntent(Intent intent) {
        if (intent == null) return;
        if (Intent.ACTION_SEND.equals(intent.getAction()) && "text/plain".equals(intent.getType())) {
            String text = intent.getStringExtra(Intent.EXTRA_TEXT);
            if (text != null && !text.trim().isEmpty()) {
                pendingShareText = text.trim();
            }
        }
    }

    private void deliverPendingShare() {
        if (!pageLoaded || pendingShareText == null || webView == null) return;
        String text = pendingShareText;
        pendingShareText = null;
        String quoted = JSONObject.quote(text);
        webView.evaluateJavascript(
                "if(window.__receiveSharedText){window.__receiveSharedText(" + quoted + ");}", null);
    }

    private void requestPermissionsIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_PERMS);
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (!Environment.isExternalStorageManager() && !promptedStorage) {
                promptedStorage = true;
                new AlertDialog.Builder(this)
                        .setTitle("存储权限说明")
                        .setMessage("为了把视频直接保存到手机系统的 Download 下载文件夹，请授予「所有文件访问权限」。\n\n如果暂不授予，视频仍会自动导出到系统的 Download 目录。")
                        .setPositiveButton("去开启", (d, w) -> {
                            try {
                                Intent i = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION);
                                i.setData(Uri.parse("package:" + getPackageName()));
                                startActivity(i);
                            } catch (Exception e) {
                                try {
                                    startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
                                } catch (Exception ignored) {}
                            }
                        })
                        .setNegativeButton("暂不", null)
                        .show();
            }
        } else if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.Q) {
            if (checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{
                        Manifest.permission.READ_EXTERNAL_STORAGE,
                        Manifest.permission.WRITE_EXTERNAL_STORAGE
                }, REQ_PERMS);
            }
        }
    }

    public final class AndroidBridge {
        @JavascriptInterface
        public boolean isApp() {
            return true;
        }

        @JavascriptInterface
        public String readClipboard() {
            try {
                ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null && cm.hasPrimaryClip() && cm.getPrimaryClip() != null
                        && cm.getPrimaryClip().getItemCount() > 0) {
                    CharSequence cs = cm.getPrimaryClip().getItemAt(0).coerceToText(MainActivity.this);
                    return cs != null ? cs.toString() : "";
                }
            } catch (Exception ignored) {}
            return "";
        }

        @JavascriptInterface
        public boolean copyText(String text) {
            try {
                ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null) {
                    cm.setPrimaryClip(ClipData.newPlainText("bili-crawler", text == null ? "" : text));
                    return true;
                }
            } catch (Exception ignored) {}
            return false;
        }

        @JavascriptInterface
        public void openYoutubeLogin() {
            openPlatformLogin("YT");
        }

        @JavascriptInterface
        public void openPlatformLogin(String platId) {
            runOnUiThread(() -> showPlatformLoginDialog(platId));
        }

        @JavascriptInterface
        public void syncTheme(String mode) {
            themeMode = ("light".equals(mode) || "dark".equals(mode)) ? mode : "auto";
            runOnUiThread(() -> syncSystemBars());
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private void showPlatformLoginDialog(String platId) {
        final String id = platId == null ? "BL" : platId.toUpperCase(java.util.Locale.ROOT);
        final String title;
        final String startUrl;
        final String ua;
        final String[] domains;

        switch (id) {
            case "DY":
                title = "登录抖音";
                startUrl = "https://www.douyin.com/";
                ua = BiliClient.UA_MB;
                domains = new String[]{"https://www.douyin.com", "https://iesdouyin.com", "https://sso.douyin.com"};
                break;
            case "XHS":
                title = "登录小红书";
                startUrl = "https://www.xiaohongshu.com/explore";
                ua = BiliClient.UA_MB;
                domains = new String[]{"https://www.xiaohongshu.com", "https://edith.xiaohongshu.com"};
                break;
            case "KS":
                title = "登录快手";
                startUrl = "https://www.kuaishou.com/";
                ua = BiliClient.UA_PC;
                domains = new String[]{"https://www.kuaishou.com", "https://video.kuaishou.com", "https://id.kuaishou.com"};
                break;
            case "WB":
                title = "登录微博";
                startUrl = "https://passport.weibo.cn/signin/login";
                ua = BiliClient.UA_MB;
                domains = new String[]{"https://weibo.com", "https://m.weibo.cn", "https://passport.weibo.cn"};
                break;
            case "YT":
                title = "登录 / 验证 YouTube";
                startUrl = "https://accounts.google.com/ServiceLogin?service=youtube&passive=true&continue=https%3A%2F%2Fm.youtube.com%2F";
                ua = BiliClient.UA_MB;
                domains = new String[]{"https://www.youtube.com", "https://m.youtube.com", "https://youtube.com"};
                break;
            default:
                title = "登录哔哩哔哩";
                startUrl = "https://passport.bilibili.com/h5-app/passport/login";
                ua = BiliClient.UA_MB;
                domains = new String[]{"https://www.bilibili.com", "https://passport.bilibili.com", "https://m.bilibili.com"};
                break;
        }

        boolean isNight = isNightActive();
        int bgColor = Color.parseColor(isNight ? "#141415" : "#FAFAFA");
        int barColor = Color.parseColor(isNight ? "#19191B" : "#FFFFFF");
        int lineColor = Color.parseColor(isNight ? "#14EDEDED" : "#14171717");
        int inkColor = Color.parseColor(isNight ? "#EDEDED" : "#171717");
        int subColor = Color.parseColor(isNight ? "#A1A1A6" : "#525252");
        int priBg = Color.parseColor(isNight ? "#EDEDED" : "#171717");
        int priInk = Color.parseColor(isNight ? "#141415" : "#FFFFFF");

        Dialog dialog = new Dialog(this, isNight
                ? android.R.style.Theme_Material_NoActionBar
                : android.R.style.Theme_Material_Light_NoActionBar);
        if (dialog.getWindow() != null) {
            dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
            dialog.getWindow().setStatusBarColor(barColor);
            dialog.getWindow().setNavigationBarColor(bgColor);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                View dec = dialog.getWindow().getDecorView();
                int flags = dec.getSystemUiVisibility();
                flags = !isNight ? (flags | View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR)
                        : (flags & ~View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR);
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    flags = !isNight ? (flags | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR)
                            : (flags & ~View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
                }
                dec.setSystemUiVisibility(flags);
            }
        }

        LinearLayout container = new LinearLayout(this);
        container.setOrientation(LinearLayout.VERTICAL);
        container.setBackgroundColor(bgColor);
        container.setLayoutParams(new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        int padH = dp(16);
        LinearLayout topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setBackgroundColor(barColor);
        topBar.setPadding(padH, dp(8), padH, dp(8));
        topBar.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(52)));

        TextView titleView = new TextView(this);
        titleView.setText(title);
        titleView.setTextColor(inkColor);
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        titleView.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f);
        titleView.setLayoutParams(titleLp);

        Button cancelBtn = new Button(this);
        cancelBtn.setText("取消");
        cancelBtn.setTextColor(subColor);
        cancelBtn.setBackgroundColor(Color.TRANSPARENT);
        cancelBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        cancelBtn.setAllCaps(false);
        cancelBtn.setStateListAnimator(null);

        GradientDrawable priDrawable = new GradientDrawable();
        priDrawable.setColor(priBg);
        priDrawable.setCornerRadius(dp(8));

        Button saveBtn = new Button(this);
        saveBtn.setText("完成并保存");
        saveBtn.setTextColor(priInk);
        saveBtn.setBackground(priDrawable);
        saveBtn.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        saveBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        saveBtn.setAllCaps(false);
        saveBtn.setStateListAnimator(null);
        saveBtn.setPadding(dp(12), 0, dp(12), 0);
        LinearLayout.LayoutParams saveLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(36));
        saveLp.leftMargin = dp(8);
        saveBtn.setLayoutParams(saveLp);

        topBar.addView(titleView);
        topBar.addView(cancelBtn);
        topBar.addView(saveBtn);

        View divider = new View(this);
        divider.setBackgroundColor(lineColor);
        divider.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 1));

        ProgressBar progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setMax(100);
        progress.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(2)));

        WebView loginWeb = new WebView(this);
        loginWeb.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.0f));
        WebSettings ws = loginWeb.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setDatabaseEnabled(true);
        ws.setUseWideViewPort(true);
        ws.setLoadWithOverviewMode(true);
        ws.setUserAgentString(ua);
        CookieManager cm = CookieManager.getInstance();
        cm.setAcceptCookie(true);
        cm.setAcceptThirdPartyCookies(loginWeb, true);
        loginWeb.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onProgressChanged(WebView view, int newProgress) {
                progress.setProgress(newProgress);
                progress.setVisibility(newProgress >= 100 ? View.GONE : View.VISIBLE);
            }
        });
        loginWeb.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                String scheme = request.getUrl().getScheme();
                return !"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme);
            }
        });
        loginWeb.loadUrl(startUrl);

        container.addView(topBar);
        container.addView(divider);
        container.addView(progress);
        container.addView(loginWeb);
        dialog.setContentView(container);

        cancelBtn.setOnClickListener(v -> {
            loginWeb.destroy();
            dialog.dismiss();
        });
        saveBtn.setOnClickListener(v -> {
            cm.flush();
            java.util.Map<String, String> jar = new java.util.LinkedHashMap<>();
            for (String dom : domains) {
                String raw = cm.getCookie(dom);
                if (raw == null || raw.isEmpty()) continue;
                for (String part : raw.split(";")) {
                    String kv = part.trim();
                    int eq = kv.indexOf('=');
                    if (eq > 0) {
                        jar.put(kv.substring(0, eq).trim(), kv.substring(eq + 1).trim());
                    }
                }
            }
            StringBuilder sb = new StringBuilder();
            for (java.util.Map.Entry<String, String> e : jar.entrySet()) {
                if (sb.length() > 0) sb.append("; ");
                sb.append(e.getKey()).append("=").append(e.getValue());
            }
            String merged = sb.toString();
            if (webView != null && pageLoaded) {
                webView.evaluateJavascript(
                        "if(window.__onPlatformCookieSaved)window.__onPlatformCookieSaved("
                                + JSONObject.quote(id) + "," + JSONObject.quote(merged) + ");",
                        null);
            }
            loginWeb.destroy();
            dialog.dismiss();
        });
        dialog.setOnCancelListener(d -> loginWeb.destroy());
        dialog.show();
    }

    private int dp(int value) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, value, getResources().getDisplayMetrics()));
    }
}
