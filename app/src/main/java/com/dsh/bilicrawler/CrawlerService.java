package com.dsh.bilicrawler;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.os.Binder;
import android.os.Build;
import android.os.IBinder;

/**
 * Foreground service keeping the local HTTP server and background download queue alive.
 */
public final class CrawlerService extends Service {
    private static final String CHANNEL_ID = "bili_crawler_service";
    private static final int NOTIF_ID = 1001;

    public static volatile int currentPort = 0;

    private final IBinder binder = new LocalBinder();
    private SettingsStore store;
    private BiliClient bili;
    private PlatformExtractor extractor;
    private DownloadManager downloadManager;
    private LocalServer localServer;

    public final class LocalBinder extends Binder {
        public int getPort() {
            return localServer != null ? localServer.getPort() : currentPort;
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        createChannel();
        startForeground(NOTIF_ID, buildNotification("本地服务准备中…"));

        store = new SettingsStore(this);
        bili = new BiliClient(store);
        extractor = new PlatformExtractor(store);
        downloadManager = new DownloadManager(this, store, bili, extractor, (active, summary) -> {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) {
                nm.notify(NOTIF_ID, buildNotification(summary));
            }
        });
        localServer = new LocalServer(this, store, bili, extractor, downloadManager);
        try {
            currentPort = localServer.start();
        } catch (Exception e) {
            currentPort = 0;
        }
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null) {
            nm.notify(NOTIF_ID, buildNotification("本地服务运行中"));
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return binder;
    }

    @Override
    public void onDestroy() {
        if (localServer != null) localServer.stop();
        currentPort = 0;
        super.onDestroy();
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID, "下载与本地服务", NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) nm.createNotificationChannel(ch);
        }
    }

    private Notification buildNotification(String text) {
        Intent open = new Intent(this, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            flags |= PendingIntent.FLAG_IMMUTABLE;
        }
        PendingIntent pi = PendingIntent.getActivity(this, 0, open, flags);

        Notification.Builder b = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        b.setContentTitle("片匣")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentIntent(pi)
                .setOngoing(true);
        return b.build();
    }
}
