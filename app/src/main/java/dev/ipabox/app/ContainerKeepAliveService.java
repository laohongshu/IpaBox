// SPDX-License-Identifier: GPL-3.0-or-later

package dev.ipabox.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.drawable.Icon;
import android.media.AudioManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Optional foreground service keeping the Darwin container warm in background for instant launches.
 */
public final class ContainerKeepAliveService extends Service {
    private static final String ACTION_START = "dev.ipabox.app.keepalive.START";
    private static final String ACTION_STOP = "dev.ipabox.app.keepalive.STOP";
    static final String ACTION_MEDIA_PREV = "dev.ipabox.app.keepalive.MEDIA_PREV";
    static final String ACTION_MEDIA_PLAY_PAUSE = "dev.ipabox.app.keepalive.MEDIA_PLAY_PAUSE";
    static final String ACTION_MEDIA_NEXT = "dev.ipabox.app.keepalive.MEDIA_NEXT";
    private static final String CHANNEL = "ipabox_container_alive";
    private static final int NOTIFICATION_ID = 3;
    private static final long HEALTH_CHECK_INTERVAL_MS = 5000L;
    private static final long HEALTH_GRACE_MS = 10_000L;

    private static volatile ContainerKeepAliveService instance;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService watchdogExecutor = Executors.newSingleThreadExecutor();
    private final AtomicBoolean checkingHealth = new AtomicBoolean(false);
    private final IdleHelpers idleHelpers = new IdleHelpers();
    private int healthTickCount;
    private volatile long startedAtMs;
    private volatile android.media.session.MediaSession.Token activeMediaToken;
    private BroadcastReceiver ringerMode;
    private boolean ringerRegistered;

    private final Runnable healthCheck = new Runnable() {
        @Override
        public void run() {
            final ContainerKeepAliveService self = ContainerKeepAliveService.this;
            if (instance != self) return;
            if (!checkingHealth.compareAndSet(false, true)) {
                handler.postDelayed(this, HEALTH_CHECK_INTERVAL_MS);
                return;
            }
            final Context appCtx = getApplicationContext();
            watchdogExecutor.execute(() -> {
                boolean dead = false;
                try {
                    dead = SystemClock.uptimeMillis() - startedAtMs >= HEALTH_GRACE_MS
                            && !Kernel.isHealthy(appCtx);
                    if (dead) {
                        Log.w("IpaBox", "Container runtime exited unexpectedly; cleaning up stale state and stopping keep-alive");
                        idleHelpers.reset();
                        Kernel.shutdown(appCtx);
                    } else if ((++healthTickCount & 1) == 0) {
                        idleHelpers.sweepIfEnabled(appCtx);
                    }
                } finally {
                    checkingHealth.set(false);
                }
                final boolean died = dead;
                handler.post(() -> {
                    if (instance != self) return;
                    if (died) {
                        instance = null;
                        stopForeground(STOP_FOREGROUND_REMOVE);
                        stopSelf();
                    } else {
                        ContainerActivity.reconcileRemovedRecentsTasks(appCtx, "keepalive_reconcile");
                        handler.postDelayed(healthCheck, HEALTH_CHECK_INTERVAL_MS);
                    }
                });
            });
        }
    };

    static void start(Context c) {
        try {
            c.startForegroundService(new Intent(c, ContainerKeepAliveService.class).setAction(ACTION_START));
        } catch (RuntimeException ignored) { }
    }

    static void stop(Context c) {
        try {
            c.startService(new Intent(c, ContainerKeepAliveService.class).setAction(ACTION_STOP));
        } catch (RuntimeException ignored) {
            stopRunningInstance();
        }
    }

    static void stopRunningInstance() {
        ContainerKeepAliveService svc = instance;
        if (svc != null) {
            svc.stopForeground(STOP_FOREGROUND_REMOVE);
            svc.stopSelf();
        }
    }

    static boolean isRunning() {
        return instance != null;
    }

    static PendingIntent mediaActionIntent(Context c, String action, int requestCode) {
        return PendingIntent.getService(
                c,
                requestCode,
                new Intent(c, ContainerKeepAliveService.class).setAction(action),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? ACTION_START : intent.getAction();
        if (ACTION_MEDIA_PREV.equals(action)) {
            MediaBridge.handleControlAction(getApplicationContext(), "prev");
            return START_NOT_STICKY;
        }
        if (ACTION_MEDIA_PLAY_PAUSE.equals(action)) {
            MediaBridge.handleControlAction(getApplicationContext(), "play_pause");
            return START_NOT_STICKY;
        }
        if (ACTION_MEDIA_NEXT.equals(action)) {
            MediaBridge.handleControlAction(getApplicationContext(), "next");
            return START_NOT_STICKY;
        }
        if (ACTION_STOP.equals(action)) {
            stopRingerWatch();
            handler.removeCallbacks(healthCheck);
            instance = null;
            VolumeSync.stop();
            final Context appCtx = getApplicationContext();
            new Thread(() -> Kernel.shutdown(appCtx), "keepalive-stop").start();
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
            return START_NOT_STICKY;
        }
        instance = this;
        startedAtMs = SystemClock.uptimeMillis();
        MediaBridge.start(getApplicationContext());
        activeMediaToken = MediaBridge.sessionToken();
        VolumeSync.attachBackground(getApplicationContext());
        Notification n = notification();
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION_ID, n,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                            | ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
        } else {
            startForeground(NOTIFICATION_ID, n);
        }
        startRingerWatch();
        handler.removeCallbacks(healthCheck);
        handler.postDelayed(healthCheck, HEALTH_CHECK_INTERVAL_MS);
        return START_NOT_STICKY;
    }

    static void onMediaSessionChanged(Context c, android.media.session.MediaSession.Token token) {
        onMediaStateChanged(c, token);
    }

    static void onMediaStateChanged(Context c, android.media.session.MediaSession.Token token) {
        ContainerKeepAliveService svc = instance;
        if (svc == null) return;
        svc.handler.post(() -> {
            if (instance != svc) return;
            svc.activeMediaToken = token;
            try {
                NotificationManager nm = svc.getSystemService(NotificationManager.class);
                if (nm != null) nm.notify(NOTIFICATION_ID, svc.notification());
            } catch (RuntimeException ignored) { }
        });
    }

    static void refreshRingerWatch(Context c) {
        ContainerKeepAliveService svc = instance;
        if (svc == null) return;
        final Context app = c.getApplicationContext();
        svc.handler.post(() -> {
            if (instance != svc) return;
            if (ContainerSettings.isBackgroundAudioEnabled(app)) svc.startRingerWatch();
            else svc.stopRingerWatch();
        });
    }

    private void startRingerWatch() {
        if (ringerRegistered) return;
        final Context app = getApplicationContext();
        if (!ContainerSettings.isBackgroundAudioEnabled(app)) return;
        AudioManager am = (AudioManager) app.getSystemService(Context.AUDIO_SERVICE);
        if (am == null) return;
        ringerMode = new BroadcastReceiver() {
            @Override
            public void onReceive(Context c, Intent intent) {
                AudioManager mgr = (AudioManager) c.getSystemService(Context.AUDIO_SERVICE);
                if (mgr == null) return;
                boolean ring = mgr.getRingerMode() == AudioManager.RINGER_MODE_NORMAL;
                PanelLink.ringerChanged(app, ring);
            }
        };
        IntentFilter filter = new IntentFilter(AudioManager.RINGER_MODE_CHANGED_ACTION);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(ringerMode, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(ringerMode, filter);
        }
        ringerRegistered = true;
        boolean ring = am.getRingerMode() == AudioManager.RINGER_MODE_NORMAL;
        PanelLink.rememberRinger(ring);
    }

    private void stopRingerWatch() {
        if (!ringerRegistered) return;
        try {
            unregisterReceiver(ringerMode);
        } catch (IllegalArgumentException ignored) { }
        ringerMode = null;
        ringerRegistered = false;
    }

    private Notification notification() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(
                CHANNEL,
                getString(R.string.notification_channel_keep_alive),
                NotificationManager.IMPORTANCE_LOW));

        PendingIntent openHome = PendingIntent.getActivity(
                this,
                20,
                new Intent(this, LauncherActivity.class)
                        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stopIntent = PendingIntent.getService(
                this,
                21,
                new Intent(this, ContainerKeepAliveService.class).setAction(ACTION_STOP),
                PendingIntent.FLAG_IMMUTABLE);

        MediaBridge.NowPlayingState np = MediaBridge.currentNowPlaying();
        android.media.session.MediaSession.Token token = activeMediaToken != null
                ? activeMediaToken : MediaBridge.sessionToken();
        if (np != null && np.hasTrack() && token != null) {
            Intent target = !np.bundleId.isEmpty()
                    ? ContainerActivity.launchIntent(this, np.bundleId, np.appName)
                    : new Intent(this, LauncherActivity.class)
                            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            PendingIntent mediaOpen = PendingIntent.getActivity(
                    this, 22, target, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
            Bitmap art = MediaBridge.currentArtwork();
            String subtitle = np.subtitle();
            Notification.Builder builder = new Notification.Builder(this, CHANNEL)
                    .setSmallIcon(R.drawable.ic_stat_ipabox)
                    .setLargeIcon(art != null ? Icon.createWithBitmap(art)
                            : Icon.createWithResource(this, R.mipmap.ic_launcher))
                    .setContentTitle(np.title)
                    .setContentText(subtitle.isEmpty()
                            ? getString(R.string.notification_text_keep_alive) : subtitle)
                    .setOngoing(true)
                    .setOnlyAlertOnce(true)
                    .setVisibility(Notification.VISIBILITY_PUBLIC)
                    .setCategory(Notification.CATEGORY_TRANSPORT)
                    .setContentIntent(mediaOpen)
                    .addAction(new Notification.Action.Builder(
                            Icon.createWithResource(this, R.drawable.ic_media_prev),
                            getString(R.string.media_action_previous),
                            mediaActionIntent(this, ACTION_MEDIA_PREV, 23)).build())
                    .addAction(new Notification.Action.Builder(
                            Icon.createWithResource(this,
                                    np.playing ? R.drawable.ic_media_pause : R.drawable.ic_media_play),
                            getString(np.playing ? R.string.media_action_pause : R.string.media_action_play),
                            mediaActionIntent(this, ACTION_MEDIA_PLAY_PAUSE, 24)).build())
                    .addAction(new Notification.Action.Builder(
                            Icon.createWithResource(this, R.drawable.ic_media_next),
                            getString(R.string.media_action_next),
                            mediaActionIntent(this, ACTION_MEDIA_NEXT, 25)).build())
                    .addAction(new Notification.Action.Builder(
                            Icon.createWithResource(this, R.drawable.ic_stat_ipabox),
                            getString(R.string.btn_stop_container),
                            stopIntent).build());
            try {
                builder.setStyle(new Notification.MediaStyle()
                        .setMediaSession(token)
                        .setShowActionsInCompactView(0, 1, 2));
            } catch (RuntimeException ignored) { }
            return builder.build();
        }

        Notification.Builder builder = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_ipabox)
                .setLargeIcon(Icon.createWithResource(this, R.mipmap.ic_launcher))
                .setContentTitle(getString(R.string.notification_title_keep_alive))
                .setContentText(getString(R.string.notification_text_keep_alive))
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(openHome)
                .addAction(new Notification.Action.Builder(
                        Icon.createWithResource(this, R.drawable.ic_stat_ipabox),
                        getString(R.string.btn_stop_container),
                        stopIntent).build());
        if (token != null) {
            try {
                builder.setStyle(new Notification.MediaStyle().setMediaSession(token));
            } catch (RuntimeException ignored) { }
        }
        return builder.build();
    }

    @Override
    public void onDestroy() {
        stopRingerWatch();
        handler.removeCallbacks(healthCheck);
        watchdogExecutor.shutdownNow();
        if (instance == this) {
            instance = null;
            VolumeSync.stop();
        }
        super.onDestroy();
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        super.onTaskRemoved(rootIntent);
        final Context appCtx = getApplicationContext();
        String bundleId = ContainerActivity.extractContainerTaskBundleId(rootIntent);
        if (bundleId != null) {
            ContainerActivity.onRecentsTaskRemoved(appCtx, bundleId, "service_task_removed");
        }
        handler.postDelayed(() ->
                ContainerActivity.reconcileRemovedRecentsTasks(appCtx, "service_task_removed_reconcile"), 300L);
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
