// SPDX-License-Identifier: GPL-3.0-or-later

package dev.ipabox.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.drawable.Icon;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Log;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;

/**
 * Installs a ~1.5 GB streamed iPhone iOS runtime directly from Apple's servers via
 * `libfwprep.so net-install`, leaving unused system bytes as sparse holes filled on demand by
 * {@link LazyStore}. Supports pause and resume.
 */
public final class StreamedFirmwareService extends Service {
    public static final long DOWNLOAD_BYTES = 1_500_000_000L;
    public static final long SPACE_NEEDED_BYTES = 3_200_000_000L;

    private static final String TAG = "IpaBox";
    private static final String ACTION_START = "dev.ipabox.app.streamed.START";
    private static final String ACTION_STOP = "dev.ipabox.app.streamed.STOP";
    private static final String CHANNEL = "ipabox_streamed_fw";
    private static final int NOTIFICATION_ID = 6;
    private static final String ASSET_INDEX = "ios/ios-index.bin";
    private static final String ASSET_PROFILE = "ios/app.profile";

    private static volatile boolean running;
    private static volatile boolean stopped;
    private static volatile Process process;
    private static volatile String step = "";
    private static volatile String error;
    private static volatile long doneBytes;
    private static volatile long totalBytes;
    private static volatile long sinceNs;
    private static volatile long doneBefore = -1L;

    private final Handler main = new Handler(Looper.getMainLooper());
    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;

    public static boolean isAvailable(Context c) {
        if (!ContainerDevice.current(c).isPhone()) return false;
        try {
            String[] assets = c.getAssets().list("ios");
            return assets != null
                    && Arrays.asList(assets).contains("ios-index.bin")
                    && Arrays.asList(assets).contains("app.profile");
        } catch (IOException e) {
            return false;
        }
    }

    public static boolean isStorageOk(Context c) {
        return Kernel.hasFirmware(c)
                || Setup.freeStorage(c) >= SPACE_NEEDED_BYTES
                || new File(Kernel.home(c), "setup-ignore-space").exists();
    }

    public static void start(Context c) {
        Intent i = new Intent(c, StreamedFirmwareService.class).setAction(ACTION_START);
        if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i);
        else c.startService(i);
    }

    public static void pause(Context c) {
        try {
            c.startService(new Intent(c, StreamedFirmwareService.class).setAction(ACTION_STOP));
        } catch (RuntimeException ignored) {
            stopProcess();
        }
    }

    public static boolean isRunning() {
        return running;
    }

    public static boolean hasPartial(Context c) {
        return new File(Kernel.home(c), "root.new").exists();
    }

    public static String lastError() {
        return error;
    }

    public static int permille() {
        return "download".equals(step) && totalBytes > 0L
                ? (int) Math.min(1000L, (doneBytes * 1000L) / totalBytes)
                : -1;
    }

    public static String statusLine(Context c) {
        int p = permille();
        if (p < 0) return c.getString(R.string.streamed_fw_preparing);
        String s = c.getString(R.string.streamed_fw_progress,
                p / 10, doneBytes / 1_000_000L, totalBytes / 1_000_000L);
        double elapsed = (System.nanoTime() - sinceNs) / 1e9;
        long got = doneBytes - doneBefore;
        if (elapsed < 8.0 || got <= 0L || got * 100L < totalBytes - doneBefore) return s;
        long secLeft = (long) (elapsed * (totalBytes - doneBytes) / got);
        return s + " · " + c.getString(R.string.time_left, Setup.duration(c, secLeft));
    }

    @Override
    protected void attachBaseContext(Context base) {
        super.attachBaseContext(AppLanguage.wrap(base));
    }

    @Override
    @SuppressWarnings("deprecation")
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || ACTION_STOP.equals(intent.getAction())) {
            stopProcess();
            if (!running) stopSelf();
            return START_NOT_STICKY;
        }
        if (running) return START_NOT_STICKY;
        running = true;
        stopped = false;
        error = null;
        step = "";
        doneBytes = totalBytes = 0L;
        doneBefore = -1L;
        try {
            Notification n = buildNotification();
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            } else {
                startForeground(NOTIFICATION_ID, n);
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "streamed firmware foreground notification error", e);
        }
        PowerManager pm = getSystemService(PowerManager.class);
        if (pm != null) {
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "IpaBox:StreamedFw");
            wakeLock.acquire(60 * 60 * 1000L);
        }
        WifiManager wm = getApplicationContext().getSystemService(WifiManager.class);
        if (wm != null) {
            wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "IpaBox:StreamedFw");
            wifiLock.acquire();
        }
        new Thread(() -> {
            try {
                runNetInstall();
            } catch (IOException | RuntimeException e) {
                Log.w(TAG, "streamed firmware install failed", e);
                if (!stopped) error = String.valueOf(e.getMessage());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                main.post(this::finishService);
            }
        }, "streamed-fw-install").start();
        main.postDelayed(notifyTick, 1000L);
        return START_NOT_STICKY;
    }

    @Override
    public void onTimeout(int startId, int fgsType) {
        stopProcess();
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    private static void stopProcess() {
        stopped = true;
        Process p = process;
        if (p != null) p.destroyForcibly();
    }

    private void finishService() {
        main.removeCallbacks(notifyTick);
        running = false;
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        stopForeground(STOP_FOREGROUND_REMOVE);
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) nm.cancel(NOTIFICATION_ID);
        stopSelf();
    }

    private void runNetInstall() throws IOException, InterruptedException {
        if (Kernel.hasFirmware(this)) return;
        File home = Kernel.home(this);
        home.mkdirs();
        File index = new File(home, "ios.index.gz");
        File bundled = unpackAsset(ASSET_INDEX, new File(home, "ios.index.gz.new"));
        if (!index.isFile() || !Arrays.equals(Files.readAllBytes(bundled.toPath()), Files.readAllBytes(index.toPath()))) {
            FirmwareInstall.deleteTree(new File(home, "root.new"));
        }
        Files.move(bundled.toPath(), index.toPath(), StandardCopyOption.REPLACE_EXISTING);
        new File(home, "store.prefetch.done").delete();
        File prefetchNew = unpackAsset(ASSET_PROFILE, new File(home, "store.prefetch.new"));
        Files.move(prefetchNew.toPath(), new File(home, "store.prefetch").toPath(), StandardCopyOption.REPLACE_EXISTING);
        Files.write(new File(home, "store.source").toPath(), "ipsw\n".getBytes(StandardCharsets.UTF_8));

        LazyStore.stop();
        String libs = getApplicationInfo().nativeLibraryDir;
        String failure = null;
        java.util.List<String> cmd = new java.util.ArrayList<>(Arrays.asList(
                libs + "/libfwprep.so", "net-install",
                "-root", new File(home, "root").getPath(),
                "-ikernel", libs + "/libikernel.so"));
        Pin.wrap(cmd);
        Process p = new ProcessBuilder(cmd)
                .directory(home)
                .redirectError(new File(home, "fwprep.log"))
                .start();
        process = p;
        if (stopped) p.destroyForcibly();
        boolean complete = false;
        try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
            for (String line; (line = r.readLine()) != null; ) {
                String[] w = line.split(" ", 3);
                if ("step".equals(w[0]) && w.length == 2) {
                    doneBytes = totalBytes = 0L;
                    doneBefore = -1L;
                    step = w[1];
                    complete = "done".equals(w[1]);
                } else if ("progress".equals(w[0]) && w.length == 3) {
                    long now = Long.parseLong(w[1]);
                    if (doneBefore < 0L) {
                        sinceNs = System.nanoTime();
                        doneBefore = now;
                    }
                    doneBytes = now;
                    totalBytes = Long.parseLong(w[2]);
                } else if ("error".equals(w[0])) {
                    failure = line.substring(5).trim();
                }
            }
        } catch (IOException e) {
            if (!stopped) throw e;
        } finally {
            if (p.isAlive() && !complete) p.destroyForcibly();
        }
        int exit = p.waitFor();
        process = null;
        if (!stopped && (exit != 0 || !complete)) {
            throw new IOException(failure != null ? failure : "fwprep net-install exited with " + exit);
        }
    }

    private File unpackAsset(String asset, File dst) throws IOException {
        try (InputStream in = getAssets().open(asset)) {
            Files.copy(in, dst.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
        return dst;
    }

    private final Runnable notifyTick = new Runnable() {
        @Override
        public void run() {
            if (!running) return;
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) nm.notify(NOTIFICATION_ID, buildNotification());
            main.postDelayed(this, 1000L);
        }
    };

    private Notification buildNotification() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) {
            nm.createNotificationChannel(new NotificationChannel(
                    CHANNEL, getString(R.string.streamed_fw_title), NotificationManager.IMPORTANCE_LOW));
        }
        PendingIntent open = PendingIntent.getActivity(
                this, 40,
                new Intent(this, SetupActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stop = PendingIntent.getService(
                this, 41,
                new Intent(this, StreamedFirmwareService.class).setAction(ACTION_STOP),
                PendingIntent.FLAG_IMMUTABLE);
        int p = permille();
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_ipabox)
                .setContentTitle(getString(R.string.streamed_fw_title))
                .setContentText(statusLine(this))
                .setProgress(1000, Math.max(0, p), p < 0)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(open)
                .addAction(new Notification.Action.Builder(
                        Icon.createWithResource(this, R.drawable.ic_stat_ipabox),
                        getString(R.string.firmware_pause), stop).build())
                .build();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
