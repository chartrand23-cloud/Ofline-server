package com.oflineserver;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.util.Log;

import java.io.File;
import java.io.IOException;

public class MediaServerService extends Service {
    static final String PREFERENCES = "offline_tv_server";
    static final String PREF_ENABLED = "enabled";
    private static final String ACTION_STOP = "com.oflineserver.STOP";
    private static final String CHANNEL_ID = "media_server";
    private static final int NOTIFICATION_ID = 41;
    private static final String TAG = "OfflineTVServer";
    private static volatile boolean running;

    private PowerManager.WakeLock wakeLock;
    private WifiManager.MulticastLock multicastLock;
    private WifiManager.WifiLock wifiLock;
    private WebUploadServer uploadServer;
    private DlnaServer dlnaServer;

    static boolean isRunning() {
        return running;
    }

    static File mediaDirectory(Context context) {
        return new File(context.getFilesDir(), "media");
    }

    static void start(Context context) {
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
                .edit().putBoolean(PREF_ENABLED, true).apply();
        Intent intent = new Intent(context, MediaServerService.class);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.startForegroundService(intent);
        } else {
            context.startService(intent);
        }
    }

    static void stop(Context context) {
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
                .edit().putBoolean(PREF_ENABLED, false).apply();
        Intent intent = new Intent(context, MediaServerService.class);
        intent.setAction(ACTION_STOP);
        context.startService(intent);
    }

    @Override
    public void onCreate() {
        super.onCreate();
        createNotificationChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopSelf();
            return START_NOT_STICKY;
        }
        startForeground(NOTIFICATION_ID, buildNotification("Starting server…"));
        try {
            acquireLocks();
            File directory = mediaDirectory(this);
            if (!directory.exists() && !directory.mkdirs()) {
                throw new IOException("Cannot create media directory");
            }
            if (uploadServer == null) {
                uploadServer = new WebUploadServer(directory, 8080);
                uploadServer.start();
            }
            if (dlnaServer == null) {
                dlnaServer = new DlnaServer(this, directory, 8200);
                dlnaServer.start();
            }
            running = true;
            updateNotification("Ready · upload on port 8080 · DLNA on port 8200");
        } catch (Exception error) {
            Log.e(TAG, "Could not start media server", error);
            updateNotification("Could not start: " + error.getMessage());
            getSharedPreferences(PREFERENCES, MODE_PRIVATE).edit()
                    .putBoolean(PREF_ENABLED, false).apply();
            stopSelf(startId);
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        running = false;
        if (uploadServer != null) {
            uploadServer.close();
            uploadServer = null;
        }
        if (dlnaServer != null) {
            dlnaServer.close();
            dlnaServer = null;
        }
        if (multicastLock != null && multicastLock.isHeld()) {
            multicastLock.release();
        }
        if (wifiLock != null && wifiLock.isHeld()) {
            wifiLock.release();
        }
        if (wakeLock != null && wakeLock.isHeld()) {
            wakeLock.release();
        }
        stopForeground(true);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void acquireLocks() {
        PowerManager power = (PowerManager) getSystemService(POWER_SERVICE);
        if (wakeLock == null) {
            wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,
                    "OfflineTVServer:MediaServer");
            wakeLock.setReferenceCounted(false);
        }
        if (!wakeLock.isHeld()) {
            wakeLock.acquire();
        }

        WifiManager wifi = (WifiManager) getApplicationContext()
                .getSystemService(WIFI_SERVICE);
        if (wifi != null && multicastLock == null) {
            multicastLock = wifi.createMulticastLock("OfflineTVServer:SSDP");
            multicastLock.setReferenceCounted(false);
        }
        if (multicastLock != null && !multicastLock.isHeld()) {
            multicastLock.acquire();
        }
        if (wifi != null && wifiLock == null) {
            wifiLock = wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF,
                    "OfflineTVServer:WiFi");
            wifiLock.setReferenceCounted(false);
        }
        if (wifiLock != null && !wifiLock.isHeld()) {
            wifiLock.acquire();
        }
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(CHANNEL_ID,
                    "Media server", NotificationManager.IMPORTANCE_LOW);
            channel.setDescription("Keeps the local DLNA and upload servers running");
            getSystemService(NotificationManager.class).createNotificationChannel(channel);
        }
    }

    private Notification buildNotification(String message) {
        Intent openApp = new Intent(this, MainActivity.class);
        int pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            pendingFlags |= PendingIntent.FLAG_IMMUTABLE;
        }
        PendingIntent pending = PendingIntent.getActivity(this, 0, openApp, pendingFlags);
        Notification.Builder builder = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(this, CHANNEL_ID) : new Notification.Builder(this);
        return builder.setContentTitle("Offline TV Server")
                .setContentText(message)
                .setSmallIcon(android.R.drawable.stat_sys_upload_done)
                .setContentIntent(pending)
                .setOngoing(true)
                .build();
    }

    private void updateNotification(String message) {
        NotificationManager manager = (NotificationManager)
                getSystemService(NOTIFICATION_SERVICE);
        manager.notify(NOTIFICATION_ID, buildNotification(message));
    }
}
