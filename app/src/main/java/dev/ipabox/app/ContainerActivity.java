// SPDX-License-Identifier: GPL-3.0-or-later

package dev.ipabox.app;

import android.app.Activity;
import android.app.ActivityManager;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.media.AudioManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.TextUtils;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewOutlineProvider;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import android.window.BackEvent;
import android.window.OnBackAnimationCallback;
import android.window.OnBackInvokedDispatcher;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Full-screen GPU container surface showing the running iOS display buffer and optionally
 * forwarding a requested bundleID launch once the guest runtime reaches home-ready.
 */
public class ContainerActivity extends Activity {

    static final String EXTRA_BUNDLE_ID = "dev.ipabox.app.BUNDLE_ID";
    static final String EXTRA_APP_NAME = "dev.ipabox.app.APP_NAME";
    static final String EXTRA_TAP_UPTIME_MS = "dev.ipabox.app.TAP_UPTIME_MS";
    static final String EXTRA_ALREADY_FOREGROUND = "dev.ipabox.app.ALREADY_FOREGROUND";
    private static final int TASK_DESC_PRIMARY_COLOR = 0xFF141820;
    private static final long IMMERSIVE_REHIDE_DELAY_MS = 500;
    private static final long REVEAL_SETTLE_COLD_MS = 280L;
    private static final long REVEAL_SETTLE_SWITCH_MS = 150L;
    private static final long REVEAL_SETTLE_COLD_FAST_MS = 200L;
    private static final long REVEAL_SETTLE_SWITCH_FAST_MS = 120L;
    private static final long REVEAL_MAX_FRAME_WAIT_MS = 800L;
    // Launch from the iOS Home Screen: SpringBoard reports the app frontmost when its icon zoom
    // starts, and the Home Screen stays visible around the growing app until the zoom ends.
    // Keep the cover up for at least this long after ACTIVE, then until the screen is still.
    private static final long REVEAL_SETTLE_FROM_HOME_MS = 650L;
    private static final long REVEAL_SETTLE_FROM_HOME_FAST_MS = 320L;
    private static final long REVEAL_HOME_QUIET_MS = 150L;
    private static final long REVEAL_HOME_QUIET_FAST_MS = 80L;
    private static final long REVEAL_HOME_MAX_MS = 1300L;
    private static final long REVEAL_HOME_MAX_FAST_MS = 800L;
    private static final long REVEAL_FRAME_POLL_MS = 32L;

    static long revealSettleMs(boolean fromHome, boolean switchingFromOtherApp, boolean fast) {
        if (fromHome) return fast ? REVEAL_SETTLE_FROM_HOME_FAST_MS : REVEAL_SETTLE_FROM_HOME_MS;
        if (switchingFromOtherApp) return fast ? REVEAL_SETTLE_SWITCH_FAST_MS : REVEAL_SETTLE_SWITCH_MS;
        return fast ? REVEAL_SETTLE_COLD_FAST_MS : REVEAL_SETTLE_COLD_MS;
    }

    static long revealHomeQuietMs(boolean fast) {
        return fast ? REVEAL_HOME_QUIET_FAST_MS : REVEAL_HOME_QUIET_MS;
    }

    static long revealHomeMaxMs(boolean fast) {
        return fast ? REVEAL_HOME_MAX_FAST_MS : REVEAL_HOME_MAX_MS;
    }
    private static final long REVEAL_LATCH_MS = 16L;
    private static final long BOOT_READY_HINT_DELAY_MS = 15_000L;
    private static final long BOOT_READY_FIRST_BOOT_HINT_DELAY_MS = 5_000L;
    private static final long BOOT_READY_TIMEOUT_MS = 90_000L;
    private static final long BOOT_READY_CPU_TIMEOUT_MS = 150_000L;
    private static final long BOOT_READY_FIRST_BOOT_TIMEOUT_MS = 150_000L;
    private static final long BOOT_READY_CPU_FIRST_BOOT_TIMEOUT_MS = 300_000L;

    static long bootReadyTimeoutMs(boolean firstBoot, boolean cpuMode) {
        if (firstBoot) {
            return cpuMode ? BOOT_READY_CPU_FIRST_BOOT_TIMEOUT_MS : BOOT_READY_FIRST_BOOT_TIMEOUT_MS;
        }
        return cpuMode ? BOOT_READY_CPU_TIMEOUT_MS : BOOT_READY_TIMEOUT_MS;
    }
    private static final long TERMINATE_DEDUP_MS = 2000L;
    private static final long SUPPRESS_WINDOW_MS = 3000L;
    private static final long RECONCILE_GRACE_MS = 2000L;
    private static volatile String lastActiveBundleId;
    private static ContainerActivity activeSession;
    private static volatile Context appContextRef;

    private static final Object SESSION_LOCK = new Object();
    private static final Map<String, SessionRecord> sessions = new LinkedHashMap<>();
    private static final Map<String, Long> recentlyTerminated = new LinkedHashMap<>();
    private static final Map<String, Long> suppressedRemovals = new LinkedHashMap<>();
    private static final ExecutorService TERMINATE_EXECUTOR =
            Executors.newSingleThreadExecutor(r -> new Thread(r, "container-terminate"));
    private static long sessionUseSeq;

    private static final class SessionRecord {
        final String bundleId;
        ContainerActivity activity;
        String name;
        Bitmap icon;
        long lastUsed;
        long addedAtMs;

        SessionRecord(String bundleId) {
            this.bundleId = bundleId;
            this.addedAtMs = SystemClock.uptimeMillis();
        }
    }

    private static final class SessionEntry {
        final String bundleId;
        final String name;
        final Bitmap icon;
        final long lastUsed;

        SessionEntry(String bundleId, String name, Bitmap icon, long lastUsed) {
            this.bundleId = bundleId;
            this.name = name;
            this.icon = icon;
            this.lastUsed = lastUsed;
        }
    }

    static boolean hasActiveSession() {
        return activeSession != null;
    }

    static void clearLastActiveBundle() {
        lastActiveBundleId = null;
    }

    private static String extractBundleId(Intent intent) {
        if (intent == null) return null;
        String bundle = intent.getStringExtra(EXTRA_BUNDLE_ID);
        if (bundle != null && !bundle.isEmpty()) return bundle;
        Uri data = intent.getData();
        if (data != null && "ipabox".equals(data.getScheme()) && "app".equals(data.getHost())) {
            String seg = data.getLastPathSegment();
            if (seg != null && !seg.isEmpty()) return seg;
        }
        return null;
    }

    private static boolean isContainerTaskIntent(Intent baseIntent) {
        if (baseIntent == null) return false;
        ComponentName cmp = baseIntent.getComponent();
        if (cmp != null && ContainerActivity.class.getName().equals(cmp.getClassName())) {
            return true;
        }
        Uri data = baseIntent.getData();
        return data != null && "ipabox".equals(data.getScheme()) && "app".equals(data.getHost());
    }

    static String extractContainerTaskBundleId(Intent intent) {
        if (!isContainerTaskIntent(intent)) return null;
        return extractBundleId(intent);
    }

    private static void pruneExpiredLocked(Map<String, Long> map, long now, long windowMs) {
        Iterator<Map.Entry<String, Long>> it = map.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, Long> entry = it.next();
            if (now - entry.getValue() > windowMs) {
                it.remove();
            }
        }
    }

    private static void markRemovalSuppressed(String bundleId) {
        if (bundleId == null || bundleId.isEmpty()) return;
        synchronized (SESSION_LOCK) {
            long now = SystemClock.uptimeMillis();
            pruneExpiredLocked(suppressedRemovals, now, SUPPRESS_WINDOW_MS);
            suppressedRemovals.put(bundleId, now);
        }
    }

    static void clearTrackedSessions() {
        synchronized (SESSION_LOCK) {
            long now = SystemClock.uptimeMillis();
            pruneExpiredLocked(suppressedRemovals, now, SUPPRESS_WINDOW_MS);
            for (SessionRecord rec : sessions.values()) {
                suppressedRemovals.put(rec.bundleId, now);
                if (rec.activity != null) {
                    rec.activity.suppressTerminateOnDestroy = true;
                }
            }
            sessions.clear();
        }
        lastActiveBundleId = null;
    }

    static void onRecentsTaskRemoved(Context context, String bundleId, String source) {
        if (context == null || bundleId == null || bundleId.isEmpty()) return;
        final Context appCtx = context.getApplicationContext();
        synchronized (SESSION_LOCK) {
            long now = SystemClock.uptimeMillis();
            pruneExpiredLocked(suppressedRemovals, now, SUPPRESS_WINDOW_MS);
            pruneExpiredLocked(recentlyTerminated, now, TERMINATE_DEDUP_MS);
            Long suppressedAt = suppressedRemovals.get(bundleId);
            if (suppressedAt != null && now - suppressedAt <= SUPPRESS_WINDOW_MS) {
                sessions.remove(bundleId);
                suppressedRemovals.remove(bundleId);
                return;
            }
            Long termAt = recentlyTerminated.get(bundleId);
            if (termAt != null && now - termAt <= TERMINATE_DEDUP_MS) {
                return;
            }
            recentlyTerminated.put(bundleId, now);
            SessionRecord rec = sessions.remove(bundleId);
            if (rec != null && rec.activity != null) {
                rec.activity.suppressTerminateOnDestroy = true;
            }
        }
        if (bundleId.equals(lastActiveBundleId)) {
            lastActiveBundleId = null;
        }
        TERMINATE_EXECUTOR.execute(() -> {
            ContainerBridge.clearForegroundStateIfMatches(appCtx, bundleId);
            if (Kernel.isRunning(appCtx) && ContainerBridge.hasDirectLaunchDaemon(appCtx)) {
                Log.i("IpaBox", "Recents task removed (" + source + "), terminating " + bundleId);
                ContainerBridge.requestTerminate(appCtx, bundleId);
            }
        });
    }

    static void reconcileRemovedRecentsTasks(Context context, String source) {
        reconcileRemovedRecentsTasks(context, source, null);
    }

    static void reconcileRemovedRecentsTasks(Context context, String source, String excludeBundleId) {
        if (context == null) return;
        synchronized (SESSION_LOCK) {
            if (sessions.isEmpty()) return;
        }
        ActivityManager am = context.getSystemService(ActivityManager.class);
        if (am == null) return;
        List<ActivityManager.AppTask> tasks;
        try {
            tasks = am.getAppTasks();
        } catch (Exception e) {
            return;
        }
        if (tasks == null) return;
        Set<String> presentBundles = new HashSet<>();
        for (int i = 0; i < tasks.size(); i++) {
            ActivityManager.RecentTaskInfo info;
            try {
                info = tasks.get(i).getTaskInfo();
            } catch (Exception e) {
                return;
            }
            if (info == null) continue;
            String bid = extractContainerTaskBundleId(info.baseIntent);
            if (bid != null && !bid.isEmpty()) {
                presentBundles.add(bid);
            }
        }
        List<String> disappeared = new ArrayList<>();
        synchronized (SESSION_LOCK) {
            long now = SystemClock.uptimeMillis();
            for (SessionRecord rec : sessions.values()) {
                if (rec.bundleId.equals(excludeBundleId)) continue;
                if (presentBundles.contains(rec.bundleId)) continue;
                if (rec.activity != null && rec.activity.resumed) continue;
                if (now - rec.addedAtMs < RECONCILE_GRACE_MS) continue;
                disappeared.add(rec.bundleId);
            }
        }
        for (int i = 0; i < disappeared.size(); i++) {
            onRecentsTaskRemoved(context, disappeared.get(i), source);
        }
    }

    private static boolean isTaskStillInRecents(Context context, int taskId, String bundleId) {
        if (context == null || bundleId == null || bundleId.isEmpty()) return true;
        ActivityManager am = context.getSystemService(ActivityManager.class);
        if (am == null) return true;
        List<ActivityManager.AppTask> tasks;
        try {
            tasks = am.getAppTasks();
        } catch (Exception e) {
            return true;
        }
        if (tasks == null) return true;
        for (int i = 0; i < tasks.size(); i++) {
            ActivityManager.RecentTaskInfo info;
            try {
                info = tasks.get(i).getTaskInfo();
            } catch (Exception e) {
                return true;
            }
            if (info == null) continue;
            if (taskId != -1 && taskIdOf(info) == taskId) return true;
            if (bundleId.equals(extractContainerTaskBundleId(info.baseIntent))) return true;
        }
        return false;
    }

    @SuppressWarnings("deprecation")
    private static int taskIdOf(ActivityManager.RecentTaskInfo info) {
        if (info == null) return -1;
        return Build.VERSION.SDK_INT >= 29 ? info.taskId : info.id;
    }

    private static void syncSessionsFromAppTasks(Context context) {
        if (context == null) return;
        final Context appCtx = context.getApplicationContext();
        appContextRef = appCtx;
        ActivityManager am = context.getSystemService(ActivityManager.class);
        if (am == null) return;
        List<ActivityManager.AppTask> tasks;
        try {
            tasks = am.getAppTasks();
        } catch (Exception e) {
            return;
        }
        if (tasks == null) return;
        List<String> needsMeta = null;
        synchronized (SESSION_LOCK) {
            for (int i = 0; i < tasks.size(); i++) {
                ActivityManager.AppTask task = tasks.get(i);
                ActivityManager.RecentTaskInfo info;
                try {
                    info = task.getTaskInfo();
                } catch (Exception e) {
                    continue;
                }
                if (info == null || !isContainerTaskIntent(info.baseIntent)) continue;
                String bundleId = extractBundleId(info.baseIntent);
                if (bundleId == null || bundleId.isEmpty()) continue;
                if (sessions.get(bundleId) == null) {
                    String appName = info.baseIntent.getStringExtra(EXTRA_APP_NAME);
                    if ((appName == null || appName.isEmpty()) && info.taskDescription != null) {
                        CharSequence label = info.taskDescription.getLabel();
                        if (label != null) appName = label.toString();
                    }
                    SessionRecord rec = new SessionRecord(bundleId);
                    rec.name = (appName != null && !appName.isEmpty()) ? appName : bundleId;
                    // Do not call info.taskDescription.getIcon() on tasks returned by getAppTasks():
                    // once system_server persists a TaskDescription bitmap to disk, getIcon() makes a
                    // Binder call to getTaskDescriptionIcon(), which requires the privileged
                    // MANAGE_ACTIVITY_TASKS permission and throws SecurityException.
                    rec.lastUsed = -(long) (i + 1);
                    sessions.put(bundleId, rec);
                    if (needsMeta == null) needsMeta = new ArrayList<>();
                    needsMeta.add(bundleId);
                }
            }
        }
        if (needsMeta != null && !needsMeta.isEmpty()) {
            hydrateRestoredSessionMeta(appCtx, needsMeta);
        }
    }

    private static void hydrateRestoredSessionMeta(Context appCtx, List<String> bundleIds) {
        new Thread(() -> {
            boolean updated = false;
            for (int i = 0; i < bundleIds.size(); i++) {
                String bundleId = bundleIds.get(i);
                synchronized (SESSION_LOCK) {
                    SessionRecord existing = sessions.get(bundleId);
                    if (existing == null || existing.activity != null || existing.icon != null) {
                        continue;
                    }
                }
                AppRegistry.AppInfo matched = AppRegistry.findApp(appCtx, bundleId);
                if (matched == null) continue;
                Bitmap icon = matched.icon != null
                        ? matched.icon
                        : HomeShortcuts.buildBadgedAdaptiveBitmap(matched);
                synchronized (SESSION_LOCK) {
                    SessionRecord rec = sessions.get(bundleId);
                    if (rec != null) {
                        if (rec.icon == null && icon != null) {
                            rec.icon = icon;
                            updated = true;
                        }
                        if ((rec.name == null || rec.name.isEmpty() || rec.name.equals(bundleId))
                                && matched.displayName != null && !matched.displayName.isEmpty()) {
                            rec.name = matched.displayName;
                            updated = true;
                        }
                    }
                }
            }
            if (updated) {
                new Handler(Looper.getMainLooper()).post(() -> {
                    ContainerActivity act = activeSession;
                    if (act != null && !act.isFinishing() && !act.isDestroyed()
                            && act.controlPill != null && act.controlPill.getVisibility() == View.VISIBLE) {
                        act.refreshFloatingSwitcher();
                    }
                });
            }
        }, "session-icons").start();
    }

    static Intent launchIntent(Context context, String bundleId, String appName) {
        return launchIntent(context, bundleId, appName, false);
    }

    private static Intent launchIntent(Context context, String bundleId, String appName, boolean alreadyForeground) {
        if (context != null) {
            appContextRef = context.getApplicationContext();
        }
        Intent intent = new Intent(context, ContainerActivity.class)
                .setAction(Intent.ACTION_VIEW)
                .setData(Uri.parse("ipabox://app/" + Uri.encode(bundleId)))
                .putExtra(EXTRA_BUNDLE_ID, bundleId)
                .putExtra(EXTRA_APP_NAME, appName)
                .putExtra(EXTRA_TAP_UPTIME_MS, SystemClock.uptimeMillis())
                .addFlags(Intent.FLAG_ACTIVITY_NEW_DOCUMENT | Intent.FLAG_ACTIVITY_NEW_TASK);
        if (alreadyForeground) {
            intent.putExtra(EXTRA_ALREADY_FOREGROUND, true);
        }
        return intent;
    }

    private static final int REQUEST_PICK_VIRTUAL_IMAGE = 72;
    private static final int REQUEST_PICK_VIRTUAL_VIDEO = 73;

    private PanelLink link;
    private MicLink mic;
    private HapticLink haptics;
    private AskDialog askDialog;
    private LazyStore.Badge lazyBadge;
    private static CameraLink sharedCamera;
    private TextView overlayCameraBtn;
    private android.hardware.display.DisplayManager displayManager;
    private android.os.PowerManager powerManager;
    private Object thermalListener;
    private boolean powerSaveRegistered;
    private boolean ringerRegistered;
    private final BroadcastReceiver ringerMode = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            AudioManager am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
            boolean ring = am == null || am.getRingerMode() == AudioManager.RINGER_MODE_NORMAL;
            PanelLink.ringerChanged(getApplicationContext(), ring);
        }
    };
    private boolean powerSave;
    private int thermalStatus;
    private boolean hasSyncedRefresh;
    private int lastRefreshDisplayId;
    private float lastRefreshModeHz;
    private float lastRefreshLiveHz;
    private boolean lastRefreshCapped;
    private int lastDisplayRotationState = -1;
    private OrientationLockSync orientationLock;
    private int appliedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED;
    private final android.hardware.display.DisplayManager.DisplayListener displayListener =
            new android.hardware.display.DisplayManager.DisplayListener() {
                @Override
                public void onDisplayAdded(int displayId) { }

                @Override
                public void onDisplayRemoved(int displayId) { }

                @Override
                public void onDisplayChanged(int displayId) {
                    if (panel == null) return;
                    android.view.Display d = currentDisplay();
                    if (d != null && d.getDisplayId() != displayId) return;
                    syncDisplayRefreshRate(d);
                    int state = displayRotationState(d);
                    if (state == -1 || state != lastDisplayRotationState) {
                        lastDisplayRotationState = state;
                        panel.syncRotation();
                    }
                }
            };
    private final android.content.BroadcastReceiver powerSaveMode = new android.content.BroadcastReceiver() {
        @Override
        public void onReceive(android.content.Context context, Intent intent) {
            powerSave = powerManager != null && powerManager.isPowerSaveMode();
            syncDisplayRefreshRate();
        }
    };
    private final ReturnKey returnKey = new ReturnKey();
    private final VolumeKeys volumeKeys = new VolumeKeys() {
        @Override void delay(boolean start) {
            if (start) fpsHandler.postDelayed(this, CHORD_MS);
            else fpsHandler.removeCallbacks(this);
        }
        @Override void key(int usage, boolean down) {
            if (link != null) link.key(usage, down);
        }
        @Override void pair(int first, boolean firstDown, int second, boolean secondDown) {
            if (link != null) link.keyPair(PanelLink.PAGE_CONSUMER, first, firstDown, second, secondDown);
        }
    };

    private static int displayRotationState(android.view.Display d) {
        if (d == null) return -1;
        int rot = d.getRotation() & 3;
        android.view.Display.Mode mode = d.getMode();
        int natLand = (mode != null && mode.getPhysicalWidth() > 0 && mode.getPhysicalHeight() > 0)
                ? (mode.getPhysicalWidth() > mode.getPhysicalHeight() ? 1 : 0)
                : 2;
        return (rot << 2) | natLand;
    }

    @android.annotation.TargetApi(36)
    private void registerDisplayListenerApi36() {
        displayManager.registerDisplayListener(
                getMainExecutor(),
                android.hardware.display.DisplayManager.EVENT_TYPE_DISPLAY_CHANGED
                        | android.hardware.display.DisplayManager.EVENT_TYPE_DISPLAY_REFRESH_RATE,
                displayListener);
    }

    @android.annotation.TargetApi(29)
    private void registerThermalListener() {
        if (powerManager == null || thermalListener != null) return;
        android.os.PowerManager.OnThermalStatusChangedListener l =
                new android.os.PowerManager.OnThermalStatusChangedListener() {
                    @Override
                    public void onThermalStatusChanged(int status) {
                        if (thermalListener != this) return;
                        thermalStatus = status;
                        syncDisplayRefreshRate();
                    }
                };
        powerManager.addThermalStatusListener(getMainExecutor(), l);
        thermalListener = l;
    }

    @android.annotation.TargetApi(29)
    private void unregisterThermalListener() {
        if (powerManager != null && thermalListener != null) {
            powerManager.removeThermalStatusListener(
                    (android.os.PowerManager.OnThermalStatusChangedListener) thermalListener);
        }
        thermalListener = null;
    }

    @android.annotation.TargetApi(29)
    private int currentThermalStatus() {
        return powerManager != null ? powerManager.getCurrentThermalStatus() : 0;
    }

    @android.annotation.TargetApi(29)
    private boolean isThermallyThrottled() {
        return thermalStatus >= android.os.PowerManager.THERMAL_STATUS_MODERATE;
    }

    private void refreshPowerState() {
        powerSave = powerManager != null && powerManager.isPowerSaveMode();
        thermalStatus = Build.VERSION.SDK_INT >= 29 ? currentThermalStatus() : 0;
    }

    private boolean isDisplayRateCapped() {
        return powerSave || (Build.VERSION.SDK_INT >= 29 && isThermallyThrottled());
    }

    @SuppressWarnings("deprecation")
    private android.view.Display currentDisplay() {
        android.view.Display d = panel != null ? panel.getDisplay() : null;
        if (d != null) return d;
        if (Build.VERSION.SDK_INT >= 30) d = getDisplay();
        if (d != null) return d;
        WindowManager wm = getWindowManager();
        return wm != null ? wm.getDefaultDisplay() : null;
    }

    private void syncDisplayRefreshRate() {
        syncDisplayRefreshRate(currentDisplay());
    }

    private void syncDisplayRefreshRate(android.view.Display d) {
        if (d == null) return;
        android.view.Display.Mode mode = d.getMode();
        float modeHz = mode != null ? mode.getRefreshRate() : 0f;
        float liveHz = d.getRefreshRate();
        if (!(modeHz > 0f || liveHz > 0f)) return;
        int displayId = d.getDisplayId();
        boolean capped = isDisplayRateCapped();
        boolean unchanged = hasSyncedRefresh
                && displayId == lastRefreshDisplayId
                && Float.floatToIntBits(modeHz) == Float.floatToIntBits(lastRefreshModeHz)
                && Float.floatToIntBits(liveHz) == Float.floatToIntBits(lastRefreshLiveHz)
                && capped == lastRefreshCapped;
        // Re-check native frame flow when uncapped and liveHz is a valid rate below modeHz,
        // since silent vendor caps can start while idle and only latch once frames flow.
        if (unchanged && (capped || !(modeHz > 0f && liveHz >= 30f && liveHz < modeHz))) return;
        hasSyncedRefresh = true;
        lastRefreshDisplayId = displayId;
        lastRefreshModeHz = modeHz;
        lastRefreshLiveHz = liveHz;
        lastRefreshCapped = capped;
        DisplayLink.displayRefreshRate(displayId, modeHz, liveHz, capped);
    }
    private Thread bootWatch;
    private PanelView panel;
    private final BluetoothPower bluetooth = new BluetoothPower(this);
    private HomeReady homeReady;
    private String pendingBundleId;
    private String pendingRevealBundleId;
    private Bitmap sessionIcon;
    private volatile boolean kernelReadyForLaunch;
    private volatile int sessionGen;

    private final Handler fpsHandler = new Handler(Looper.getMainLooper());
    private final Runnable sampleDiag = new Runnable() {
        @Override
        public void run() {
            if (!resumed || panel == null) return;
            panel.sampleFrames();
            syncDisplayRefreshRate();
            fpsHandler.postDelayed(this, 1000);
        }
    };
    private FrameLayout launchOverlay;
    private FrameLayout rootLayout;
    private ImageView launchIconView;
    private TextView launchTitleView;
    private TextView launchSubtitleView;
    private String activeLaunchBundleId;
    private String activeLaunchAppName;
    private String sessionBundleId;
    private String sessionAppName;
    private String handingOffBundleId;
    private long launchOverlayShownAtMs;
    private long launchDispatchedAtMs;
    private long launchOkAtMs;
    private long revealActiveAtMs;
    private long revealFramesBaseline;
    private boolean revealFromHome;
    private boolean revealFast;
    private long revealLastFrames = -1L;
    private long revealLastFrameAtMs;
    // The iOS app left the front (daemon LEAVING): the iOS layer is hidden until it returns.
    private boolean maskedForLeaving;
    private boolean launchOverlayFading;
    private boolean switchingFromOtherApp;
    private boolean launchOverlayFadeScheduled;
    private LaunchMetrics.Record launchMetric;
    private android.os.FileObserver controlObserver;
    private final Runnable controlEventCheck = this::checkControlState;
    private boolean peripheralsStarted;
    private boolean containerRunningForPeripherals;
    private PanelLink pendingPeripheralLink;
    private Runnable deferredPeripheralsTask;
    private View edgeHandle;
    private LinearLayout controlPill;
    private View switcherDivider;
    private HorizontalScrollView switcherScroll;
    private LinearLayout switcherContainer;
    private TextView fpsLabel;
    private long lastFpsFrames;
    private long lastFpsTimeMs;
    private boolean activityStarted;
    private PerformanceOverlay performanceOverlay;
    private volatile boolean resumed;
    private int shownBarsApplied;
    private boolean bottomRoomApplied;
    private boolean pinAttemptedThisResume;
    private boolean suppressTerminateOnDestroy;
    private final Runnable reapplyImmersive = () -> {
        if (!hasWindowFocus() || isFinishing() || isInMultiWindowMode()) return;
        if (Build.VERSION.SDK_INT >= 30 && !shouldRehideSystemBarsApi30()) return;
        applyImmersiveMode();
    };

    private final Runnable fpsTick = new Runnable() {
        @Override
        public void run() {
            if (!activityStarted || controlPill == null || controlPill.getVisibility() != View.VISIBLE || fpsLabel == null) {
                return;
            }
            long nowFrames = DisplayLink.frames();
            long nowMs = SystemClock.uptimeMillis();
            long dt = nowMs - lastFpsTimeMs;
            if (dt > 0 && lastFpsTimeMs > 0) {
                int fps = Math.round((nowFrames - lastFpsFrames) * 1000f / dt);
                fpsLabel.setText(fps + " FPS");
            } else {
                fpsLabel.setText("-- FPS");
            }
            lastFpsFrames = nowFrames;
            lastFpsTimeMs = nowMs;
            fpsHandler.postDelayed(this, 1000L);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (Setup.needed(this)) {
            suppressTerminateOnDestroy = true;
            startActivity(new Intent(this, SetupActivity.class));
            finishAndRemoveTask();
            return;
        }
        BatteryLink.start(this);
        TorchLink.start(this);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (Build.VERSION.SDK_INT >= 28) configureDisplayCutout();
        if (Build.VERSION.SDK_INT >= 30) getWindow().setDecorFitsSystemWindows(false);

        panel = new PanelView(this);
        if (ContainerBridge.hasDirectLaunchDaemon(this)) {
            panel.setAppRevealAllowed(false);
        }
        displayManager = (android.hardware.display.DisplayManager) getSystemService(DISPLAY_SERVICE);
        powerManager = getSystemService(android.os.PowerManager.class);
        orientationLock = new OrientationLockSync(
                this,
                this::syncRequestedOrientation,
                () -> panel != null && panel.orientationSettled(),
                () -> {
                    if (panel != null) panel.resyncOrientation();
                });
        applyRequestedOrientation(orientationLock.initialRequestedOrientation());
        panel.onOrientationResynced(orientationLock::onOrientationSettled);
        link = new PanelLink(panel, this);
        panel.setLink(link);
        if (!LocationLink.ask(this)) {
            MicLink.ask(this);
        }
        homeReady = new HomeReady(this, panel, () -> {
            if (orientationLock != null) orientationLock.onHomeReady();
            runOnUiThread(bluetooth::reconcile);
            dispatchPendingLaunch();
        });
        FrameLayout root = new FrameLayout(this);
        rootLayout = root;
        View content = Build.VERSION.SDK_INT >= 30 ? aboveNavigationBar(panel) : panel;
        root.addView(content, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        launchOverlay = buildLaunchOverlay();
        root.addView(launchOverlay, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        performanceOverlay = new PerformanceOverlay(this, panel);
        FrameLayout.LayoutParams perfLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        perfLp.gravity = android.view.Gravity.TOP | android.view.Gravity.CENTER_HORIZONTAL;
        root.addView(performanceOverlay, perfLp);
        setContentView(root);
        if (ContainerDevice.current(this).isPhone() && hasPip(this)) panel.onLayout(this::updatePip);
        if (Build.VERSION.SDK_INT >= 30) installImmersiveInsetsListener();
        applyImmersiveMode();
        if (Build.VERSION.SDK_INT >= 34) followBackGestures();
        else if (Build.VERSION.SDK_INT >= 33) takeBack();

        askDialog = new AskDialog(this);
        lazyBadge = new LazyStore.Badge(this);
        appContextRef = getApplicationContext();
        syncSessionsFromAppTasks(this);
        handleIntent(getIntent());
        syncFloatingControls();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        String incomingBundle = extractBundleId(intent);
        if (sessionBundleId != null && incomingBundle != null && !sessionBundleId.equals(incomingBundle)) {
            Log.w("IpaBox", "onNewIntent bundle mismatch: current=" + sessionBundleId + " incoming=" + incomingBundle);
        }
        setIntent(intent);
        handleIntent(intent);
    }

    private void handleIntent(Intent intent) {
        if (intent == null) return;
        IpaInstaller.handle(this, intent, null);
        String bundle = extractBundleId(intent);
        String appName = intent.getStringExtra(EXTRA_APP_NAME);
        if (bundle != null && !bundle.isEmpty()) {
            String prevBundle = sessionBundleId;
            boolean bundleChanged = !bundle.equals(prevBundle);
            if (bundleChanged) sessionIcon = null;
            String initialTitle = (appName != null && !appName.isEmpty()) ? appName : bundle;
            synchronized (SESSION_LOCK) {
                if (bundleChanged && prevBundle != null) {
                    SessionRecord prevRec = sessions.get(prevBundle);
                    if (prevRec != null && prevRec.activity == this) {
                        sessions.remove(prevBundle);
                    }
                }
                recentlyTerminated.remove(bundle);
                suppressedRemovals.remove(bundle);
                SessionRecord rec = sessions.get(bundle);
                if (rec == null) {
                    rec = new SessionRecord(bundle);
                    sessions.put(bundle, rec);
                }
                rec.activity = this;
                rec.addedAtMs = SystemClock.uptimeMillis();
                rec.name = initialTitle;
                if (bundleChanged) rec.icon = null;
                rec.lastUsed = ++sessionUseSeq;
            }
            applyTaskDescription(initialTitle, sessionIcon);
            boolean fgMatches = false;
            if (ContainerBridge.hasDirectLaunchDaemon(this)) {
                String fg = ContainerBridge.readForegroundState(getApplicationContext());
                String activePrefix = "ACTIVE " + bundle;
                fgMatches = fg != null && (fg.equals(activePrefix) || fg.startsWith(activePrefix + " "));
            }
            boolean handoffAlreadyFg = intent.getBooleanExtra(EXTRA_ALREADY_FOREGROUND, false)
                    && Kernel.isRunning()
                    && fgMatches;
            boolean alreadyActive = handoffAlreadyFg
                    || (activityStarted
                        && bundle.equals(sessionBundleId)
                        && bundle.equals(lastActiveBundleId)
                        && (!ContainerBridge.hasDirectLaunchDaemon(this) || fgMatches));
            switchingFromOtherApp = (lastActiveBundleId != null && !lastActiveBundleId.equals(bundle));
            long tapAt = intent.getLongExtra(EXTRA_TAP_UPTIME_MS, 0L);
            launchMetric = LaunchMetrics.start(
                    bundle,
                    appName,
                    tapAt,
                    Kernel.isRunning(this),
                    switchingFromOtherApp);
            sessionBundleId = bundle;
            sessionAppName = appName;
            if (panel != null) panel.setActiveBundleId(bundle);
            syncFloatingControls();
            applyRequestedOrientation(orientationLock != null
                    ? orientationLock.currentRequestedOrientation()
                    : android.content.pm.ActivityInfo.SCREEN_ORIENTATION_FULL_USER);
            updateRecentsIdentity(bundle, appName);
            if (alreadyActive) {
                pendingBundleId = null;
                lastActiveBundleId = bundle;
                handingOffBundleId = null;
                hideLaunchOverlayImmediate();
                if (panel != null) panel.setAppRevealAllowed(true);
                launchMetric.markDone(SystemClock.uptimeMillis(), handoffAlreadyFg ? "ios_switch" : "already_active");
            } else {
                showLaunchOverlay(bundle, appName);
                pendingBundleId = bundle;
                if (kernelReadyForLaunch && homeReady != null && homeReady.isReadyNow()) {
                    dispatchPendingLaunch();
                }
            }
        }
    }

    @SuppressWarnings("deprecation")
    private void applyTaskDescription(String label, Bitmap icon) {
        setTaskDescription(new ActivityManager.TaskDescription(label, icon, TASK_DESC_PRIMARY_COLOR));
    }

    @SuppressWarnings("deprecation")
    private void updateRecentsIdentity(String bundleId, String fallbackName) {
        final android.content.Context app = getApplicationContext();
        new Thread(() -> {
            AppRegistry.AppInfo matched = AppRegistry.findApp(app, bundleId);
            String label = (fallbackName != null && !fallbackName.isEmpty())
                    ? fallbackName
                    : (matched != null ? matched.displayName : bundleId);
            Bitmap icon = null;
            if (matched != null) {
                icon = matched.icon != null ? matched.icon : HomeShortcuts.buildBadgedAdaptiveBitmap(matched);
            }
            final Bitmap finalIcon = icon;
            runOnUiThread(() -> {
                if (!isFinishing() && !isDestroyed()) {
                    if (bundleId.equals(sessionBundleId)) {
                        sessionIcon = finalIcon;
                        synchronized (SESSION_LOCK) {
                            SessionRecord rec = sessions.get(bundleId);
                            if (rec != null) {
                                rec.name = label;
                                rec.icon = finalIcon;
                            }
                        }
                    }
                    applyTaskDescription(label, finalIcon);
                    if (controlPill != null && controlPill.getVisibility() == View.VISIBLE) {
                        refreshFloatingSwitcher();
                    }
                    if (launchIconView != null && bundleId.equals(activeLaunchBundleId)) {
                        if (finalIcon != null) {
                            launchIconView.setImageBitmap(finalIcon);
                            launchIconView.setVisibility(View.VISIBLE);
                        }
                        if (launchTitleView != null) {
                            launchTitleView.setText(getString(R.string.launching_app, label));
                        }
                    }
                }
            });
        }, "recents-meta").start();
    }

    private synchronized void dispatchPendingLaunch() {
        if (pendingBundleId == null || !activityStarted) return;
        final int myGen = sessionGen;
        final String target = pendingBundleId;
        pendingBundleId = null;
        final android.content.Context app = getApplicationContext();
        runOnUiThread(() -> {
            if (sessionGen == myGen && activityStarted) startLaunchPolling(target);
        });
        LazyStore.prefetchWebIfNeeded(app, target);
        new Thread(() -> {
            if (sessionGen != myGen || !activityStarted) return;
            if (FastAppMode.isBoardBootActive(app)) {
                FastAppMode.requestOpenOrSwitch(app, target);
                return;
            }
            ContainerBridge.clearLastLaunchResult(app);
            ContainerBridge.clearForegroundState(app);
            ContainerBridge.requestLaunch(app, target);
        }, "launch-app").start();
    }

    static boolean rightEdgeForwardsToIos(android.content.Context c) {
        return ContainerDevice.current(c).isPhone()
                && !ContainerSettings.isRightEdgeHomeEnabled(c);
    }

    static boolean hasPip(android.content.Context c) {
        return c.getPackageManager().hasSystemFeature(android.content.pm.PackageManager.FEATURE_PICTURE_IN_PICTURE);
    }

    private boolean wantsPip() {
        return ContainerDevice.current(this).isPhone() && ContainerSettings.isPipEnabled(this);
    }

    private boolean wantsScreenPin() {
        return ContainerDevice.current(this).isPhone() && ContainerSettings.isPinScreenEnabled(this);
    }

    boolean isScreenPinned() {
        android.app.ActivityManager am = getSystemService(android.app.ActivityManager.class);
        return am != null && am.getLockTaskModeState() != android.app.ActivityManager.LOCK_TASK_MODE_NONE;
    }

    void unpinIfPinned() {
        if (!isScreenPinned()) return;
        try {
            stopLockTask();
        } catch (IllegalStateException | SecurityException e) {
            Log.w("IpaBox", "stopLockTask failed", e);
        }
    }

    void toggleScreenPin() {
        if (isScreenPinned()) {
            unpinIfPinned();
            return;
        }
        try {
            startLockTask();
        } catch (IllegalStateException | SecurityException e) {
            Log.w("IpaBox", "startLockTask unavailable", e);
            Toast.makeText(this, R.string.nav_pin_unavailable, Toast.LENGTH_LONG).show();
        }
    }

    private boolean leavesRoomAtBottom() {
        return Build.VERSION.SDK_INT >= 30 && ContainerDevice.current(this).isPhone()
                && !keepsNavigationBar()
                && ContainerSettings.isBottomRoomEnabled(this);
    }

    private boolean keepsNavigationBar() {
        return Build.VERSION.SDK_INT >= 30 && ContainerDevice.current(this).isPhone()
                && ContainerSettings.isKeepNavBarEnabled(this);
    }

    @android.annotation.TargetApi(30)
    private View aboveNavigationBar(PanelView panel) {
        FrameLayout container = new FrameLayout(this);
        container.setBackgroundColor(0xff000000);
        container.addView(panel, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        container.setOnApplyWindowInsetsListener((v, insets) -> {
            float density = getResources().getDisplayMetrics().density;
            android.graphics.Insets nav = keepsNavigationBar()
                    ? insets.getInsets(WindowInsets.Type.navigationBars()) : android.graphics.Insets.NONE;
            int top = 0;
            int bottom = nav.bottom;
            if (bottom == 0 && leavesRoomAtBottom()) {
                int mandatory = insets.getInsetsIgnoringVisibility(WindowInsets.Type.mandatorySystemGestures()).bottom;
                int cap = Math.round(24 * density);
                bottom = mandatory > 0 ? Math.min(mandatory, cap) : Math.round(16 * density);
            }
            v.setPadding(nav.left, top, nav.right, bottom);
            return insets;
        });
        return container;
    }

    private android.app.PictureInPictureParams pipParams() {
        android.app.PictureInPictureParams.Builder b = new android.app.PictureInPictureParams.Builder();
        android.graphics.RectF bounds = new android.graphics.RectF();
        panel.screen(bounds);
        if (!bounds.isEmpty()) {
            int[] xy = new int[2];
            if (Build.VERSION.SDK_INT >= 33) panel.getLocationInWindow(xy);
            else panel.getLocationOnScreen(xy);
            bounds.offset(xy[0], xy[1]);
            android.graphics.Rect source = new android.graphics.Rect();
            bounds.round(source);
            int ratio = Math.round(10000f * bounds.width() / bounds.height());
            b.setAspectRatio(new android.util.Rational(Math.max(4200, Math.min(23800, ratio)), 10000));
            if (!source.isEmpty()) b.setSourceRectHint(source);
        }
        if (Build.VERSION.SDK_INT >= 31) b.setAutoEnterEnabled(wantsPip());
        return b.build();
    }

    private void updatePip() {
        if (Build.VERSION.SDK_INT < 31 || !resumed || panel == null || !hasPip(this)
                || isFinishing() || isDestroyed() || isInPictureInPictureMode()) return;
        try {
            setPictureInPictureParams(pipParams());
        } catch (IllegalStateException | IllegalArgumentException e) {
            Log.w("IpaBox", "PiP unavailable", e);
        }
    }

    @android.annotation.TargetApi(29)
    @Override
    public void onTopResumedActivityChanged(boolean topResumed) {
        super.onTopResumedActivityChanged(topResumed);
        if (topResumed) updatePip();
    }

    @Override
    protected void onUserLeaveHint() {
        super.onUserLeaveHint();
        if (Build.VERSION.SDK_INT >= 31 || panel == null || isFinishing()
                || isInPictureInPictureMode() || !hasPip(this) || !wantsPip()) return;
        try {
            enterPictureInPictureMode(pipParams());
        } catch (IllegalStateException | IllegalArgumentException e) {
            Log.w("IpaBox", "PiP unavailable", e);
        }
    }

    @Override
    public void onPictureInPictureModeChanged(boolean small, android.content.res.Configuration config) {
        super.onPictureInPictureModeChanged(small, config);
        if (mic != null) mic.focus(!small && resumed && hasWindowFocus());
        bluetooth.focus(resumed && hasWindowFocus() && !small);
        if (panel == null) return;
        if (small) {
            if (edgeHandle != null) edgeHandle.setVisibility(View.GONE);
            if (controlPill != null) controlPill.setVisibility(View.GONE);
            syncPerformanceOverlay(true);
            panel.cancelTouches();
            if (sharedCamera != null) sharedCamera.pause();
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        } else {
            if (panel.isPanelOn()) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            if (orientationLock != null) applyRequestedOrientation(orientationLock.currentRequestedOrientation());
            if (resumed) {
                syncFloatingControls();
                applyImmersiveMode();
                updatePip();
                syncPerformanceOverlay(false);
                if (sharedCamera != null) sharedCamera.resume();
            }
        }
    }

    private void leaveContainerOnBack() {
        unpinIfPinned();
        // Leave the warm container running in background and keep this iOS app as its own Recents card.
        moveTaskToBack(true);
    }

    private void backWithoutGesture() {
        if (ContainerSettings.isBackBridgeEnabled(this) && panel != null && panel.showsIos()) {
            AppBack.ask(this, ans -> {
                if (isFinishing() || isDestroyed()) return;
                if (ans == AppBack.SWIPE) {
                    if (panel != null) panel.syntheticBackSwipe();
                } else if (ans == AppBack.NONE) {
                    leaveContainerOnBack();
                }
            });
            return;
        }
        leaveContainerOnBack();
    }

    @android.annotation.TargetApi(34)
    private float[] inPanel(BackEvent e) {
        int[] at = new int[2];
        panel.getLocationInWindow(at);
        return new float[] {e.getTouchX() - at[0], e.getTouchY() - at[1]};
    }

    @android.annotation.TargetApi(34)
    private void followBackGestures() {
        getOnBackInvokedDispatcher().registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                new OnBackAnimationCallback() {
                    private boolean following;

                    @Override
                    public void onBackStarted(BackEvent e) {
                        if (ContainerSettings.isBackBridgeEnabled(ContainerActivity.this)) {
                            following = false;
                            return;
                        }
                        int swipeEdge = e.getSwipeEdge();
                        boolean left = swipeEdge == BackEvent.EDGE_LEFT;
                        boolean rightForIos = swipeEdge == BackEvent.EDGE_RIGHT && rightEdgeForwardsToIos(ContainerActivity.this);
                        float[] at = inPanel(e);
                        following = (left || rightForIos) && panel.backStart(at[0], at[1], rightForIos);
                    }

                    @Override
                    public void onBackProgressed(BackEvent e) {
                        if (following) {
                            float[] at = inPanel(e);
                            panel.backMove(at[0], at[1]);
                        }
                    }

                    @Override
                    public void onBackCancelled() {
                        if (following) panel.backEnd(false);
                        following = false;
                    }

                    @Override
                    public void onBackInvoked() {
                        boolean wasFollowing = following;
                        following = false;
                        if (wasFollowing) panel.backEnd(true);
                        else backWithoutGesture();
                    }
                });
    }

    @android.annotation.TargetApi(33)
    private void takeBack() {
        getOnBackInvokedDispatcher().registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                this::backWithoutGesture);
    }

    // Send both HID events on release: no repeated submits on a long press, and
    // no stuck key if Android cancels the press or a dialog takes focus.
    static final class ReturnKey {
        private int pressed = KeyEvent.KEYCODE_UNKNOWN;

        void cancel() {
            pressed = KeyEvent.KEYCODE_UNKNOWN;
        }

        boolean handle(KeyEvent e, PanelLink link) {
            if (e.getAction() == KeyEvent.ACTION_DOWN) {
                if (e.getRepeatCount() == 0) pressed = e.getKeyCode();
                return true;
            }
            if (e.getAction() != KeyEvent.ACTION_UP || pressed != e.getKeyCode()) return false;
            cancel();
            if (!e.isCanceled()) link.tapReturn();
            return true;
        }
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        if (e.getKeyCode() == KeyEvent.KEYCODE_BACK) {
            if (e.getAction() == KeyEvent.ACTION_UP && !e.isCanceled()) backWithoutGesture();
            return true;
        }
        switch (e.getKeyCode()) {
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_NUMPAD_ENTER: {
                View focused = getCurrentFocus();
                boolean overlayVisible = launchOverlay != null && launchOverlay.getVisibility() == View.VISIBLE;
                if (panel == null || link == null || !hasWindowFocus() || overlayVisible || !panel.showsIos()
                        || (focused != null && focused != panel)) {
                    returnKey.cancel();
                    return super.dispatchKeyEvent(e);
                }
                return returnKey.handle(e, link) || super.dispatchKeyEvent(e);
            }
            case KeyEvent.KEYCODE_VOLUME_UP:
            case KeyEvent.KEYCODE_VOLUME_DOWN:
                if (e.getRepeatCount() == 0 && (e.getAction() == KeyEvent.ACTION_DOWN || e.getAction() == KeyEvent.ACTION_UP))
                    volumeKeys.handle(e.getKeyCode() == KeyEvent.KEYCODE_VOLUME_UP,
                            e.getAction() == KeyEvent.ACTION_DOWN, e.isCanceled(), true);
                return true;
            default: return super.dispatchKeyEvent(e);
        }
    }

    @android.annotation.TargetApi(28)
    private void configureDisplayCutout() {
        WindowManager.LayoutParams attrs = getWindow().getAttributes();
        attrs.layoutInDisplayCutoutMode = Build.VERSION.SDK_INT >= 30
                ? WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                : WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        getWindow().setAttributes(attrs);
    }

    @android.annotation.TargetApi(30)
    private int hiddenBars() {
        return keepsNavigationBar() ? WindowInsets.Type.statusBars() : WindowInsets.Type.systemBars();
    }

    @android.annotation.TargetApi(30)
    private void installImmersiveInsetsListener() {
        View decor = getWindow().getDecorView();
        decor.setOnApplyWindowInsetsListener((v, insets) -> {
            if (hasWindowFocus() && !isInMultiWindowMode()
                    && (insets.isVisible(WindowInsets.Type.statusBars())
                        || (!keepsNavigationBar() && insets.isVisible(WindowInsets.Type.navigationBars())))
                    && !insets.isVisible(WindowInsets.Type.ime())) {
                v.removeCallbacks(reapplyImmersive);
                v.postDelayed(reapplyImmersive, IMMERSIVE_REHIDE_DELAY_MS);
            } else {
                v.removeCallbacks(reapplyImmersive);
            }
            return v.onApplyWindowInsets(insets);
        });
    }

    @android.annotation.TargetApi(30)
    private boolean shouldRehideSystemBarsApi30() {
        View decor = getWindow().peekDecorView();
        WindowInsets insets = decor != null ? decor.getRootWindowInsets() : null;
        if (insets == null) return true;
        if (insets.isVisible(WindowInsets.Type.ime())) return false;
        return insets.isVisible(WindowInsets.Type.statusBars())
                || (!keepsNavigationBar() && insets.isVisible(WindowInsets.Type.navigationBars()));
    }

    private void applyImmersiveMode() {
        if (isFinishing() || isInPictureInPictureMode()) return;
        setImmersive(true);
        View decor = getWindow().peekDecorView();
        if (decor != null) decor.removeCallbacks(reapplyImmersive);
        if (Build.VERSION.SDK_INT >= 30) applyImmersiveApi30();
        else applyImmersiveLegacy();
    }

    @android.annotation.TargetApi(30)
    private void applyImmersiveApi30() {
        WindowInsetsController c = getWindow().getInsetsController();
        if (c == null) return;
        c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
        int hide = hiddenBars();
        c.hide(hide);
        if (hide != WindowInsets.Type.systemBars()) c.show(WindowInsets.Type.navigationBars());
        boolean bottomRoom = leavesRoomAtBottom();
        if (hide != shownBarsApplied || bottomRoom != bottomRoomApplied) {
            shownBarsApplied = hide;
            bottomRoomApplied = bottomRoom;
            View decor = getWindow().peekDecorView();
            if (decor != null) decor.requestApplyInsets();
        }
    }

    @SuppressWarnings("deprecation")
    private void applyImmersiveLegacy() {
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                | View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN);
    }

    private void syncRequestedOrientation() {
        runOnUiThread(() -> {
            if (orientationLock != null && !isFinishing() && !isDestroyed()) {
                applyRequestedOrientation(orientationLock.currentRequestedOrientation());
            }
        });
    }

    private void applyRequestedOrientation(int orientation) {
        int effective = orientation;
        int appOrient = AppPrefs.getOrientation(this, sessionBundleId);
        if (appOrient == AppPrefs.ORIENT_PORTRAIT) {
            effective = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT;
        } else if (appOrient == AppPrefs.ORIENT_LANDSCAPE) {
            effective = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE;
        }
        if (appliedOrientation != effective) {
            appliedOrientation = effective;
            setRequestedOrientation(effective);
        }
        if (panel != null) {
            panel.setPortraitLocked(effective == android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT);
        }
    }

    private void syncFloatingControls() {
        boolean show = AppPrefs.resolveFloatingBar(this, sessionBundleId);
        if (show) {
            if (edgeHandle == null && rootLayout != null) {
                attachFloatingControls(rootLayout);
            } else if (edgeHandle != null && controlPill != null
                    && controlPill.getVisibility() != View.VISIBLE) {
                edgeHandle.setVisibility(View.VISIBLE);
            }
        } else {
            if (edgeHandle != null) edgeHandle.setVisibility(View.GONE);
            if (controlPill != null) controlPill.setVisibility(View.GONE);
        }
    }

    @Override
    public void onConfigurationChanged(android.content.res.Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (panel != null) panel.syncRotation();
    }

    private void syncPerformanceOverlay(boolean inPip) {
        if (performanceOverlay != null) {
            performanceOverlay.sync(!resumed || inPip);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        if (askDialog != null) askDialog.start();
        if (lazyBadge != null) lazyBadge.start();
        pinAttemptedThisResume = false;
        refreshPowerState();
        bluetooth.focus(hasWindowFocus() && !isInPictureInPictureMode());
        syncDisplayRefreshRate();
        if (sessionBundleId != null) {
            String resumeLabel = (sessionAppName != null && !sessionAppName.isEmpty())
                    ? sessionAppName : sessionBundleId;
            synchronized (SESSION_LOCK) {
                SessionRecord rec = sessions.get(sessionBundleId);
                if (rec != null && rec.name != null && !rec.name.isEmpty()) {
                    resumeLabel = rec.name;
                }
            }
            applyTaskDescription(resumeLabel, sessionIcon);
        }
        if (orientationLock != null) applyRequestedOrientation(orientationLock.currentRequestedOrientation());
        syncFloatingControls();
        syncPerformanceOverlay(isInPictureInPictureMode());
        updatePip();
        if (mic != null) mic.focus(hasWindowFocus() && !isInPictureInPictureMode());
        applyImmersiveMode();
        if (panel != null) {
            panel.applyBrightness(this);
            panel.refreshGestureExclusion();
            panel.refreshLayout();
            panel.resumeStats();
            fpsHandler.removeCallbacks(sampleDiag);
            fpsHandler.postDelayed(sampleDiag, 1000);
        }
    }

    @Override
    protected void onPause() {
        if (askDialog != null) askDialog.stop();
        if (lazyBadge != null) lazyBadge.stop();
        fpsHandler.removeCallbacks(sampleDiag);
        if (mic != null) mic.focus(false);
        resumed = false;
        syncPerformanceOverlay(false);
        bluetooth.focus(false);
        returnKey.cancel();
        volumeKeys.cancel();
        View decor = getWindow().peekDecorView();
        if (decor != null) decor.removeCallbacks(reapplyImmersive);
        super.onPause();
    }

    @Override
    public void onUserInteraction() {
        super.onUserInteraction();
        bluetooth.input();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (mic != null) mic.focus(resumed && hasFocus && !isInPictureInPictureMode());
        bluetooth.focus(resumed && hasFocus && !isInPictureInPictureMode());
        if (hasFocus) {
            if (panel != null) panel.applyBrightness(this);
            applyImmersiveMode();
            if (wantsScreenPin() && !pinAttemptedThisResume && !isScreenPinned() && !isInPictureInPictureMode()) {
                pinAttemptedThisResume = true;
                try {
                    startLockTask();
                } catch (IllegalStateException | SecurityException e) {
                    Log.w("IpaBox", "auto startLockTask unavailable", e);
                }
            }
        } else {
            returnKey.cancel();
            volumeKeys.cancel();
            View decor = getWindow().peekDecorView();
            if (decor != null) decor.removeCallbacks(reapplyImmersive);
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (sessionBundleId == null && pendingBundleId == null) {
            removeAppTask();
            return;
        }
        if (sessionBundleId != null) {
            synchronized (SESSION_LOCK) {
                recentlyTerminated.remove(sessionBundleId);
                suppressedRemovals.remove(sessionBundleId);
                SessionRecord rec = sessions.get(sessionBundleId);
                if (rec == null) {
                    rec = new SessionRecord(sessionBundleId);
                    sessions.put(sessionBundleId, rec);
                }
                rec.activity = this;
                rec.addedAtMs = SystemClock.uptimeMillis();
                if (rec.name == null || rec.name.isEmpty()) {
                    rec.name = (sessionAppName != null && !sessionAppName.isEmpty())
                            ? sessionAppName
                            : sessionBundleId;
                }
                if (sessionIcon != null) {
                    rec.icon = sessionIcon;
                }
                rec.lastUsed = ++sessionUseSeq;
            }
            if (Kernel.isRunning(this)) {
                reconcileRemovedRecentsTasks(getApplicationContext(), "activity_start_reconcile", sessionBundleId);
            }
        }
        if (controlPill != null && controlPill.getVisibility() == View.VISIBLE) {
            refreshFloatingSwitcher();
        }
        if (activeSession != null && activeSession != this) {
            activeSession.detachSession();
        }
        activeSession = this;
        handingOffBundleId = null;
        final int myGen = ++sessionGen;
        if (ContainerBridge.hasDirectLaunchDaemon(this)) {
            if (sessionBundleId != null && pendingBundleId == null) {
                String fg = ContainerBridge.readForegroundState(getApplicationContext());
                String activePrefix = "ACTIVE " + sessionBundleId;
                String exitedPrefix = "EXITED " + sessionBundleId;
                String crashedPrefix = "CRASHED " + sessionBundleId;
                if (fg != null && (fg.equals(crashedPrefix) || fg.startsWith(crashedPrefix + " "))) {
                    sessionBundleId = null;
                    if (panel != null) panel.setAppRevealAllowed(false);
                    hideLaunchOverlayImmediate();
                    removeAppTask();
                    return;
                }
                if (fg != null && (fg.equals(exitedPrefix) || fg.startsWith(exitedPrefix + " "))) {
                    long elapsedMs = parseElapsedMs(fg, exitedPrefix);
                    if (elapsedMs >= 0 && elapsedMs < 2500L) {
                        sessionBundleId = null;
                        if (panel != null) panel.setAppRevealAllowed(false);
                        hideLaunchOverlayImmediate();
                        removeAppTask();
                        return;
                    }
                    switchingFromOtherApp = false;
                    showLaunchOverlay(sessionBundleId, sessionAppName);
                    pendingBundleId = sessionBundleId;
                } else {
                    boolean alreadyActive = Kernel.isRunning()
                            && sessionBundleId.equals(lastActiveBundleId)
                            && fg != null
                            && (fg.equals(activePrefix) || fg.startsWith(activePrefix + " "));
                    if (alreadyActive) {
                        hideLaunchOverlayImmediate();
                        if (panel != null) panel.setAppRevealAllowed(true);
                        if (launchMetric != null) {
                            launchMetric.markDone(SystemClock.uptimeMillis(), "already_active");
                        }
                        fpsHandler.removeCallbacks(pollControlFallback);
                        fpsHandler.post(pollControlFallback);
                    } else {
                        switchingFromOtherApp = (lastActiveBundleId != null && !lastActiveBundleId.equals(sessionBundleId));
                        showLaunchOverlay(sessionBundleId, sessionAppName);
                        pendingBundleId = sessionBundleId;
                    }
                }
            }
        } else if (panel != null) {
            panel.setAppRevealAllowed(true);
        }
        activityStarted = true;
        kernelReadyForLaunch = false;
        if (displayManager != null) {
            if (Build.VERSION.SDK_INT >= 36) registerDisplayListenerApi36();
            else displayManager.registerDisplayListener(displayListener, fpsHandler);
        }
        if (Build.VERSION.SDK_INT >= 29) registerThermalListener();
        if (!powerSaveRegistered) {
            android.content.IntentFilter powerSave =
                    new android.content.IntentFilter(android.os.PowerManager.ACTION_POWER_SAVE_MODE_CHANGED);
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(powerSaveMode, powerSave, android.content.Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(powerSaveMode, powerSave);
            }
            powerSaveRegistered = true;
        }
        if (!ringerRegistered && !ContainerKeepAliveService.isRunning()) {
            IntentFilter ringerFilter = new IntentFilter(AudioManager.RINGER_MODE_CHANGED_ACTION);
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(ringerMode, ringerFilter, Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(ringerMode, ringerFilter);
            }
            ringerRegistered = true;
        }
        refreshPowerState();
        if (orientationLock != null) orientationLock.start();
        android.view.Display startDisplay = currentDisplay();
        lastDisplayRotationState = displayRotationState(startDisplay);
        if (panel != null) panel.syncRotation();
        syncDisplayRefreshRate(startDisplay);
        final android.content.Context app = getApplicationContext();
        startControlObserver(app);
        if (pendingBundleId != null
                && Kernel.isHealthy(app)
                && !GuestFiles.needsDaemonUpdate(app, new java.io.File(Kernel.home(app), "root"))
                && homeReady != null
                && homeReady.isReadyNow()) {
            kernelReadyForLaunch = true;
            dispatchPendingLaunch();
        }
        final PanelLink startLink = link;
        AudioManager startAudio = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        startLink.ringer(startAudio == null || startAudio.getRingerMode() == AudioManager.RINGER_MODE_NORMAL);
        peripheralsStarted = false;
        containerRunningForPeripherals = false;
        pendingPeripheralLink = startLink;
        deferredPeripheralsTask = () -> ensurePeripheralsStarted(myGen);
        new Thread(() -> {
            if (sessionGen != myGen || !activityStarted) return;
            FastAppMode.setPendingBootTarget(sessionBundleId);
            boolean first = Setup.firstBoot(app);
            BootStats previous = Kernel.stats;
            Kernel.State state = Kernel.boot(app);
            if (sessionGen != myGen || !activityStarted) return;
            BootStats current = Kernel.stats;
            panel.observe(startLink, current, previous != current);
            if (orientationLock != null) orientationLock.onBootObserved(current, previous != current);
            if (state == Kernel.State.RUNNING) {
                runOnUiThread(() -> {
                    if (sessionGen != myGen || !activityStarted) return;
                    containerRunningForPeripherals = true;
                    if (peripheralsStarted && mic == null && MicLink.available(app)) {
                        mic = new MicLink(this);
                        mic.focus(resumed && hasWindowFocus());
                    }
                });
            }
            if (state != Kernel.State.FAILED) {
                startLink.start(PanelLink.socketPath(app));
                if (state == Kernel.State.RUNNING
                        && sessionGen == myGen
                        && activityStarted
                        && !startLink.stopped()
                        && !Kernel.ended()) {
                    int boot = Kernel.generation();
                    java.io.File soundPath = AudioLink.socketPath(app);
                    AudioLink.setBackgroundMode(false);
                    AudioLink.obtain(app, soundPath, boot).start(soundPath);
                }
            }
            kernelReadyForLaunch = (state == Kernel.State.RUNNING);
            if (homeReady != null) {
                synchronized (homeReady) {
                    if (!startLink.stopped()) homeReady.start();
                }
            }
            if (state == Kernel.State.FAILED) {
                runOnUiThread(() -> {
                    if (sessionGen == myGen) {
                        if (panel != null) panel.setAppRevealAllowed(true);
                        if (launchMetric != null) {
                            launchMetric.markDone(SystemClock.uptimeMillis(), "boot_failed");
                        }
                        hideLaunchOverlayImmediate();
                        ensurePeripheralsStarted(myGen);
                    }
                });
                String why = Kernel.why(app);
                panel.setStatus(app.getString(R.string.status_failed),
                        why != null ? why : app.getString(R.string.status_failed_detail));
            } else if (first) {
                panel.setStatus(app.getString(R.string.status_first_boot), app.getString(R.string.status_first_boot_detail));
            }
            if (state == Kernel.State.RUNNING && Kernel.started()) watchBoot(app, myGen);
        }, "boot").start();
        if (launchOverlay == null || launchOverlay.getVisibility() != View.VISIBLE) {
            fpsHandler.post(deferredPeripheralsTask);
        } else {
            fpsHandler.postDelayed(deferredPeripheralsTask, 600L);
        }
    }

    @SuppressWarnings("deprecation")
    private void startControlObserver(android.content.Context app) {
        if (controlObserver != null || !ContainerBridge.hasDirectLaunchDaemon(app)) return;
        java.io.File dir = ContainerBridge.controlDir(app);
        dir.mkdirs();
        controlObserver = new android.os.FileObserver(
                dir.getPath(),
                android.os.FileObserver.MOVED_TO | android.os.FileObserver.CLOSE_WRITE) {
            @Override
            public void onEvent(int event, String path) {
                if (".last-launch".equals(path) || ".foreground".equals(path)) {
                    fpsHandler.removeCallbacks(controlEventCheck);
                    fpsHandler.post(controlEventCheck);
                }
            }
        };
        controlObserver.startWatching();
    }

    private void ensurePeripheralsStarted(int expectedGen) {
        if (peripheralsStarted || !activityStarted || sessionGen != expectedGen) return;
        peripheralsStarted = true;
        if (deferredPeripheralsTask != null) {
            fpsHandler.removeCallbacks(deferredPeripheralsTask);
        }
        PanelLink startLink = pendingPeripheralLink;
        if (containerRunningForPeripherals && mic == null && MicLink.available(getApplicationContext())) {
            mic = new MicLink(this);
            mic.focus(resumed && hasWindowFocus());
        }
        if (haptics == null) {
            haptics = HapticLink.open(this, AudioLink::liveLatencyMs);
        }
        VolumeSync.setForeground(this, true);
        if (startLink != null) {
            AudioManager am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
            startLink.ringer(am == null || am.getRingerMode() == AudioManager.RINGER_MODE_NORMAL);
        }
        if (sharedCamera != null) {
            sharedCamera.attach(this);
            sharedCamera.resume();
        } else {
            try {
                sharedCamera = new CameraLink(this);
            } catch (java.io.IOException e) {
                Log.w("IpaBoxCamera", "Cannot serve camera", e);
            }
        }
        LocationLink.start(this);
    }

    static void reloadCameraSource() {
        CameraLink cam = sharedCamera;
        if (cam != null) {
            cam.reloadSource();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == BluetoothPower.ENABLE) {
            bluetooth.enableResult(resultCode == RESULT_OK);
            return;
        } else if (requestCode == BluetoothPairing.DISCOVERABLE) {
            bluetooth.pairing.result(resultCode);
            return;
        }
        if (resultCode != RESULT_OK || data == null || data.getData() == null) return;
        if (requestCode != REQUEST_PICK_VIRTUAL_IMAGE && requestCode != REQUEST_PICK_VIRTUAL_VIDEO) return;
        final boolean isVideo = requestCode == REQUEST_PICK_VIRTUAL_VIDEO;
        final Uri uri = data.getData();
        final Context appCtx = getApplicationContext();
        Toast.makeText(this, R.string.settings_camera_media_importing, Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            String name = VirtualCameraConfig.importMedia(appCtx, uri, isVideo);
            if (name != null) {
                VirtualCameraConfig.setMode(appCtx, isVideo
                        ? VirtualCameraConfig.MODE_VIRTUAL_VIDEO
                        : VirtualCameraConfig.MODE_VIRTUAL_IMAGE);
                reloadCameraSource();
            }
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                refreshOverlayCameraButton();
                if (name != null) {
                    Toast.makeText(this, getString(R.string.settings_camera_media_imported, name),
                            Toast.LENGTH_SHORT).show();
                } else {
                    Toast.makeText(this, R.string.settings_camera_media_failed, Toast.LENGTH_LONG).show();
                }
            });
        }, "virtual-cam-import").start();
    }

    @Override
    public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(request, permissions, results);
        if (request == CameraLink.REQUEST && sharedCamera != null) {
            sharedCamera.permissionResult(results.length > 0 && results[0] == android.content.pm.PackageManager.PERMISSION_GRANTED);
        } else if (request == LocationLink.REQUEST) {
            LocationLink.start(this);
            MicLink.ask(this);
        } else if (request == MicLink.REQUEST) {
            boolean granted = results.length > 0
                    && results[0] == android.content.pm.PackageManager.PERMISSION_GRANTED;
            if (MicLink.shouldNotifyRestartOnGrant(
                    ContainerDevice.current(this).isPhone(),
                    granted,
                    MicLink.available(getApplicationContext()))) {
                Toast.makeText(this, R.string.mic_granted_restart_hint, Toast.LENGTH_LONG).show();
            }
        } else if (request == BluetoothPower.PERMISSION) {
            bluetooth.permissionResult(results.length > 0);
        } else if (request == BluetoothPairing.PERMISSION) {
            bluetooth.pairing.permissionResult(results.length > 0
                    && results[0] == android.content.pm.PackageManager.PERMISSION_GRANTED);
        }
    }

    private void watchBoot(android.content.Context app, int myGen) {
        if (bootWatch != null && bootWatch.isAlive()) return;
        final int boot = Kernel.generation();
        bootWatch = new Thread(() -> {
            for (int i = 0; i < 150 && activityStarted && sessionGen == myGen; i++) {
                SystemClock.sleep(2000L);
                if (!activityStarted || sessionGen != myGen) return;
                if (boot != Kernel.generation()) return;
                boolean ended = Kernel.ended();
                boolean gone = !ended && !Kernel.isRunning(app);
                if (!ended && !gone) continue;
                AudioLink.stopLive(boot);
                BluetoothOutput.stopLive(boot);
                boolean phantom = ended && Kernel.awaitPhantomKill(boot, 1500);
                String why = phantom ? null : Kernel.why(app);
                runOnUiThread(() -> {
                    if (sessionGen == myGen) {
                        if (panel != null) panel.setAppRevealAllowed(true);
                        hideLaunchOverlayImmediate();
                    }
                });
                panel.setStatus(app.getString(R.string.status_failed),
                        phantom ? app.getString(R.string.status_failed_phantom)
                                : why != null ? why : app.getString(R.string.status_failed_detail));
                return;
            }
        }, "boot-watch");
        bootWatch.start();
    }

    private void detachSession() {
        LocationLink.stop(this);
        if (controlObserver != null) {
            controlObserver.stopWatching();
            controlObserver = null;
        }
        fpsHandler.removeCallbacks(controlEventCheck);
        if (deferredPeripheralsTask != null) {
            fpsHandler.removeCallbacks(deferredPeripheralsTask);
            deferredPeripheralsTask = null;
        }
        peripheralsStarted = false;
        containerRunningForPeripherals = false;
        pendingPeripheralLink = null;
        volumeKeys.cancel();
        if (displayManager != null) displayManager.unregisterDisplayListener(displayListener);
        if (Build.VERSION.SDK_INT >= 29) unregisterThermalListener();
        if (powerSaveRegistered) {
            powerSaveRegistered = false;
            unregisterReceiver(powerSaveMode);
        }
        if (ringerRegistered) {
            ringerRegistered = false;
            try {
                unregisterReceiver(ringerMode);
            } catch (IllegalArgumentException ignored) { }
        }
        lastDisplayRotationState = -1;
        if (orientationLock != null) orientationLock.stop();
        sessionGen++;
        activityStarted = false;
        kernelReadyForLaunch = false;
        if (bootWatch != null) {
            bootWatch.interrupt();
            bootWatch = null;
        }
        if (panel != null && ContainerBridge.hasDirectLaunchDaemon(this)) {
            panel.setAppRevealAllowed(false);
        }
        if (haptics != null) {
            haptics.close();
            haptics = null;
        }
        if (activeSession == this) {
            VolumeSync.setForeground(this, false);
            activeSession = null;
        }
        fpsHandler.removeCallbacks(fpsTick);
        fpsHandler.removeCallbacks(pollBootReady);
        fpsHandler.removeCallbacks(pollControlFallback);
        fpsHandler.removeCallbacks(revealSettleTask);
        fpsHandler.removeCallbacks(fadeOutOverlayTask);
        pendingRevealBundleId = null;
        handingOffBundleId = null;
        revealActiveAtMs = 0L;
        revealFramesBaseline = 0L;
        hideLaunchOverlayImmediate();
        if (!ContainerSettings.isBackgroundAudioEnabled(this)) {
            AudioLink.setBackgroundMode(false);
            AudioLink.stopLive();
            BluetoothOutput.stopLive();
        } else {
            AudioLink.setBackgroundMode(true);
            if (Kernel.isRunning(this) && !ContainerKeepAliveService.isRunning()) {
                ContainerKeepAliveService.start(this);
            }
        }
        if (mic != null) {
            mic.focus(false);
            mic = null;
        }
        bluetooth.stop();
        if (link != null) link.stop();
        if (homeReady != null) homeReady.stop();
        hasSyncedRefresh = false;
        powerSave = false;
        thermalStatus = 0;
        if (sharedCamera != null) sharedCamera.pause();
        if (panel != null) {
            link = new PanelLink(panel, this);
            panel.setLink(link);
        }
    }

    @Override
    protected void onStop() {
        bluetooth.stop();
        if (activeSession == this) {
            detachSession();
        }
        super.onStop();
    }

    static void finishAllTasks() {
        List<ContainerActivity> toFinish = new ArrayList<>();
        synchronized (SESSION_LOCK) {
            long now = SystemClock.uptimeMillis();
            pruneExpiredLocked(suppressedRemovals, now, SUPPRESS_WINDOW_MS);
            for (SessionRecord rec : sessions.values()) {
                suppressedRemovals.put(rec.bundleId, now);
                if (rec.activity != null) {
                    rec.activity.suppressTerminateOnDestroy = true;
                    toFinish.add(rec.activity);
                }
            }
            sessions.clear();
        }
        final Context ctx = appContextRef;
        new Handler(Looper.getMainLooper()).post(() -> {
            for (ContainerActivity act : toFinish) {
                act.suppressTerminateOnDestroy = true;
                if (!act.isFinishing() && !act.isDestroyed()) {
                    act.finishAndRemoveTask();
                }
            }
            if (ctx != null) {
                ActivityManager am = ctx.getSystemService(ActivityManager.class);
                if (am != null) {
                    try {
                        List<ActivityManager.AppTask> tasks = am.getAppTasks();
                        if (tasks != null) {
                            for (ActivityManager.AppTask task : tasks) {
                                ActivityManager.RecentTaskInfo info = task.getTaskInfo();
                                if (info != null && isContainerTaskIntent(info.baseIntent)) {
                                    markRemovalSuppressed(extractBundleId(info.baseIntent));
                                    task.finishAndRemoveTask();
                                }
                            }
                        }
                    } catch (Exception ignored) { }
                }
            }
        });
    }

    private void finishOtherSessions() {
        List<ContainerActivity> toFinish = new ArrayList<>();
        synchronized (SESSION_LOCK) {
            long now = SystemClock.uptimeMillis();
            pruneExpiredLocked(suppressedRemovals, now, SUPPRESS_WINDOW_MS);
            List<String> keys = new ArrayList<>(sessions.keySet());
            for (String key : keys) {
                if (key.equals(sessionBundleId)) continue;
                suppressedRemovals.put(key, now);
                SessionRecord rec = sessions.remove(key);
                if (rec != null && rec.activity != null && rec.activity != this) {
                    rec.activity.suppressTerminateOnDestroy = true;
                    toFinish.add(rec.activity);
                }
            }
        }
        for (ContainerActivity act : toFinish) {
            act.suppressTerminateOnDestroy = true;
            if (!act.isFinishing() && !act.isDestroyed()) {
                act.finishAndRemoveTask();
            }
        }
        ActivityManager am = getSystemService(ActivityManager.class);
        if (am != null) {
            int myTaskId = getTaskId();
            try {
                List<ActivityManager.AppTask> tasks = am.getAppTasks();
                if (tasks != null) {
                    for (ActivityManager.AppTask task : tasks) {
                        ActivityManager.RecentTaskInfo info = task.getTaskInfo();
                        if (info != null && isContainerTaskIntent(info.baseIntent) && taskIdOf(info) != myTaskId) {
                            markRemovalSuppressed(extractBundleId(info.baseIntent));
                            task.finishAndRemoveTask();
                        }
                    }
                }
            } catch (Exception ignored) { }
        }
    }

    private void closeSession(String targetBundleId) {
        if (targetBundleId == null || targetBundleId.equals(sessionBundleId)) return;
        ContainerActivity victim = null;
        String closedName = targetBundleId;
        synchronized (SESSION_LOCK) {
            SessionRecord rec = sessions.get(targetBundleId);
            if (rec != null) {
                victim = rec.activity;
                if (victim != null) victim.suppressTerminateOnDestroy = true;
                if (rec.name != null && !rec.name.isEmpty()) closedName = rec.name;
            }
        }
        onRecentsTaskRemoved(getApplicationContext(), targetBundleId, "floating_switcher");
        if (victim != null && victim != this && !victim.isFinishing() && !victim.isDestroyed()) {
            victim.suppressTerminateOnDestroy = true;
            victim.finishAndRemoveTask();
        }
        ActivityManager am = getSystemService(ActivityManager.class);
        if (am != null) {
            int myTaskId = getTaskId();
            try {
                List<ActivityManager.AppTask> tasks = am.getAppTasks();
                if (tasks != null) {
                    for (ActivityManager.AppTask task : tasks) {
                        ActivityManager.RecentTaskInfo info = task.getTaskInfo();
                        if (info == null || !isContainerTaskIntent(info.baseIntent) || taskIdOf(info) == myTaskId) {
                            continue;
                        }
                        if (targetBundleId.equals(extractBundleId(info.baseIntent))) {
                            task.finishAndRemoveTask();
                        }
                    }
                }
            } catch (Exception ignored) { }
        }
        Toast.makeText(this, getString(R.string.overlay_closed_app, closedName), Toast.LENGTH_SHORT).show();
        refreshFloatingSwitcher();
    }

    private void removeAppTask() {
        suppressTerminateOnDestroy = true;
        if (sessionBundleId != null) {
            markRemovalSuppressed(sessionBundleId);
            synchronized (SESSION_LOCK) {
                SessionRecord rec = sessions.get(sessionBundleId);
                if (rec != null && rec.activity == this) {
                    sessions.remove(sessionBundleId);
                }
            }
        }
        finishAndRemoveTask();
    }

    @Override
    protected void onDestroy() {
        final String destroyedBundle = sessionBundleId;
        final int destroyedTaskId = getTaskId();
        final boolean shouldCheckRemoved = !suppressTerminateOnDestroy
                && !isChangingConfigurations()
                && destroyedBundle != null
                && (isFinishing() || !isTaskStillInRecents(getApplicationContext(), destroyedTaskId, destroyedBundle));
        if (activeSession == this) {
            detachSession();
        }
        if (sessionBundleId != null) {
            synchronized (SESSION_LOCK) {
                SessionRecord rec = sessions.get(sessionBundleId);
                if (rec != null && rec.activity == this) {
                    sessions.remove(sessionBundleId);
                }
            }
        }
        boolean anyAlive;
        synchronized (SESSION_LOCK) {
            anyAlive = activeSession != null;
            if (!anyAlive) {
                for (SessionRecord rec : sessions.values()) {
                    ContainerActivity act = rec.activity;
                    if (act != null && !act.isFinishing() && !act.isDestroyed()) {
                        anyAlive = true;
                        break;
                    }
                }
            }
        }
        if (sharedCamera != null) {
            sharedCamera.detachActivity(this);
            if (!anyAlive) {
                sharedCamera.close();
                sharedCamera = null;
            }
        }
        if (shouldCheckRemoved) {
            onRecentsTaskRemoved(getApplicationContext(), destroyedBundle, "activity_destroy");
        }
        super.onDestroy();
    }

    private final Runnable fadeOutOverlayTask = this::fadeOutLaunchOverlay;

    private final Runnable revealSettleTask = this::runRevealSettle;

    private void runRevealSettle() {
        String target = pendingRevealBundleId;
        if (!activityStarted || target == null || !target.equals(sessionBundleId)) return;
        String fg = ContainerBridge.readForegroundState(getApplicationContext());
        if (fg != null) {
            String exitedPrefix = "EXITED " + target;
            String crashedPrefix = "CRASHED " + target;
            if (fg.equals(exitedPrefix) || fg.startsWith(exitedPrefix + " ")
                    || fg.equals(crashedPrefix) || fg.startsWith(crashedPrefix + " ")) {
                return;
            }
            String leavingPrefix = "LEAVING " + target;
            if (fg.equals(leavingPrefix) || fg.startsWith(leavingPrefix + " ")) {
                // Back on the Home Screen mid-reveal: wait for ACTIVE ... back or EXITED.
                fpsHandler.postDelayed(revealSettleTask, REVEAL_FRAME_POLL_MS);
                return;
            }
        }
        long now = SystemClock.uptimeMillis();
        long frames = DisplayLink.frames();
        long newFrames = frames - revealFramesBaseline;
        long waitedMs = revealActiveAtMs > 0L ? (now - revealActiveAtMs) : REVEAL_MAX_FRAME_WAIT_MS;
        if (revealFromHome) {
            if (frames != revealLastFrames) {
                revealLastFrames = frames;
                revealLastFrameAtMs = now;
            }
            boolean quiet = now - revealLastFrameAtMs >= revealHomeQuietMs(revealFast);
            if (waitedMs < revealHomeMaxMs(revealFast) && (newFrames <= 0L || !quiet)) {
                fpsHandler.postDelayed(revealSettleTask, REVEAL_FRAME_POLL_MS);
                return;
            }
        } else if (newFrames <= 0L && waitedMs < REVEAL_MAX_FRAME_WAIT_MS) {
            fpsHandler.postDelayed(revealSettleTask, REVEAL_FRAME_POLL_MS);
            return;
        }
        lastActiveBundleId = target;
        maskedForLeaving = false;
        if (launchMetric != null) {
            launchMetric.markReveal(SystemClock.uptimeMillis(), DisplayLink.frames());
        }
        if (panel != null) panel.setAppRevealAllowed(true);
        fpsHandler.removeCallbacks(fadeOutOverlayTask);
        fpsHandler.postDelayed(fadeOutOverlayTask, REVEAL_LATCH_MS);
    }

    private final Runnable pollBootReady = new Runnable() {
        @Override
        public void run() {
            if (!activityStarted || launchOverlay == null || launchOverlay.getVisibility() != View.VISIBLE
                    || launchDispatchedAtMs != 0L || activeLaunchBundleId == null) {
                return;
            }
            android.content.Context app = getApplicationContext();
            if (Kernel.ended() || (kernelReadyForLaunch && !Kernel.isRunning(app))) {
                if (panel != null) panel.setAppRevealAllowed(true);
                hideLaunchOverlayImmediate();
                return;
            }
            long elapsedMs = SystemClock.uptimeMillis() - launchOverlayShownAtMs;
            int elapsedSec = (int) (elapsedMs / 1000L);
            boolean firstBoot = Setup.firstBoot(app);
            boolean cpuMode = Kernel.isRunningOnCpu(app);
            if (launchSubtitleView != null) {
                if (firstBoot && elapsedMs >= BOOT_READY_FIRST_BOOT_HINT_DELAY_MS) {
                    launchSubtitleView.setText(cpuMode
                            ? getString(R.string.waiting_ios_first_boot_cpu_hint, elapsedSec)
                            : getString(R.string.waiting_ios_first_boot_elapsed_hint, elapsedSec));
                } else if (!firstBoot && elapsedMs >= BOOT_READY_HINT_DELAY_MS) {
                    launchSubtitleView.setText(getString(R.string.waiting_ios_boot_elapsed_hint, elapsedSec));
                }
            }
            long timeoutMs = bootReadyTimeoutMs(firstBoot, cpuMode);
            if (elapsedMs >= timeoutMs) {
                String target = activeLaunchBundleId;
                Log.w("IpaBox", target + " timed out waiting for iOS home-ready (" + elapsedMs + "ms), returning to IpaBox");
                if (launchMetric != null) {
                    launchMetric.markDone(SystemClock.uptimeMillis(), "boot_timeout");
                }
                pendingBundleId = null;
                sessionBundleId = null;
                if (panel != null) panel.setAppRevealAllowed(false);
                hideLaunchOverlayImmediate();
                Toast.makeText(ContainerActivity.this, R.string.ios_boot_timed_out, Toast.LENGTH_LONG).show();
                removeAppTask();
                return;
            }
            fpsHandler.postDelayed(this, 1000L);
        }
    };

    private final Runnable pollControlFallback = this::checkControlState;

    private void checkControlState() {
        fpsHandler.removeCallbacks(pollControlFallback);
        if (!activityStarted || !ContainerBridge.hasDirectLaunchDaemon(this)) {
            return;
        }
        android.content.Context app = getApplicationContext();
        String launchTarget = activeLaunchBundleId;
        boolean overlayVisible = launchOverlay != null && launchOverlay.getVisibility() == View.VISIBLE;

        if (overlayVisible && launchTarget != null) {
            String result = ContainerBridge.readLastLaunchResult(app);
            String okPrefix = "OK " + launchTarget;
            String failPrefix = "FAIL " + launchTarget;
            if (result != null && (result.equals(okPrefix) || result.startsWith(okPrefix + " "))) {
                if (launchOkAtMs == 0L) {
                    launchOkAtMs = SystemClock.uptimeMillis();
                    String method = result.length() > okPrefix.length()
                            ? result.substring(okPrefix.length()).trim() : "";
                    if (launchMetric != null) launchMetric.markDaemonOk(launchOkAtMs, method);
                }
                long sinceOkMs = SystemClock.uptimeMillis() - launchOkAtMs;
                String fg = ContainerBridge.readForegroundState(app);
                if (fg != null && (fg.equals("ACTIVE " + launchTarget) || fg.startsWith("ACTIVE " + launchTarget + " "))) {
                    revealLaunchedApp(launchTarget, fg.endsWith(" fg_home"));
                    fpsHandler.postDelayed(pollControlFallback, 500L);
                    return;
                }
                if (fg == null && sinceOkMs >= 1500L) {
                    // No foreground monitor in the guest: assume the Home Screen zoom.
                    revealLaunchedApp(launchTarget, true);
                    fpsHandler.postDelayed(pollControlFallback, 500L);
                    return;
                }
                if (sinceOkMs >= 15000L) {
                    String label = (activeLaunchAppName != null && !activeLaunchAppName.isEmpty()) ? activeLaunchAppName : launchTarget;
                    Log.w("IpaBox", launchTarget + " timed out waiting for foreground after launch ok, returning to IpaBox");
                    if (launchMetric != null) launchMetric.markDone(SystemClock.uptimeMillis(), "fg_timeout");
                    if (panel != null) panel.setAppRevealAllowed(false);
                    hideLaunchOverlayImmediate();
                    Toast.makeText(ContainerActivity.this,
                            getString(R.string.app_launch_timed_out, label), Toast.LENGTH_LONG).show();
                    markRemovalSuppressed(launchTarget);
                    removeAppTask();
                    sessionBundleId = null;
                    return;
                }
            } else if (result != null && (result.equals(failPrefix) || result.startsWith(failPrefix + " "))) {
                String reason = result.length() > failPrefix.length() ? result.substring(failPrefix.length()).trim() : "unknown";
                String label = (activeLaunchAppName != null && !activeLaunchAppName.isEmpty()) ? activeLaunchAppName : launchTarget;
                if (launchMetric != null) launchMetric.markDone(SystemClock.uptimeMillis(), "fail:" + reason);
                if (panel != null) panel.setAppRevealAllowed(false);
                hideLaunchOverlayImmediate();
                Toast.makeText(ContainerActivity.this,
                        getString(R.string.direct_launch_failed, label, reason), Toast.LENGTH_LONG).show();
                markRemovalSuppressed(launchTarget);
                removeAppTask();
                sessionBundleId = null;
                return;
            } else if (launchDispatchedAtMs > 0 && SystemClock.uptimeMillis() - launchDispatchedAtMs >= 90000L) {
                String label = (activeLaunchAppName != null && !activeLaunchAppName.isEmpty()) ? activeLaunchAppName : launchTarget;
                Log.w("IpaBox", launchTarget + " launch timed out waiting for daemon response, returning to IpaBox");
                if (launchMetric != null) launchMetric.markDone(SystemClock.uptimeMillis(), "daemon_timeout");
                if (panel != null) panel.setAppRevealAllowed(false);
                hideLaunchOverlayImmediate();
                Toast.makeText(ContainerActivity.this,
                        getString(R.string.app_launch_timed_out, label), Toast.LENGTH_LONG).show();
                markRemovalSuppressed(launchTarget);
                removeAppTask();
                sessionBundleId = null;
                return;
            }
        }

        String fgTarget = sessionBundleId;
        if (fgTarget != null) {
            String state = ContainerBridge.readForegroundState(app);
            if (state != null) {
                String activePrefix = "ACTIVE " + fgTarget;
                String exitedPrefix = "EXITED " + fgTarget;
                String crashedPrefix = "CRASHED " + fgTarget;
                String leavingPrefix = "LEAVING " + fgTarget;
                if (state.equals(activePrefix) || state.startsWith(activePrefix + " ")) {
                    if (maskedForLeaving
                            && (!overlayVisible || launchOverlayFading)
                            && panel != null) {
                        maskedForLeaving = false;
                        panel.setAppRevealAllowed(true);
                    }
                    revealLaunchedApp(fgTarget, state.endsWith(" fg_home"));
                } else if (state.equals(leavingPrefix) || state.startsWith(leavingPrefix + " ")) {
                    // SpringBoard is taking the screen back (the app exited or went home):
                    // hide the iOS layer now instead of after EXITED, so its zoom back to the
                    // icons never shows.
                    if (!maskedForLeaving && panel != null) {
                        maskedForLeaving = true;
                        panel.setAppRevealAllowed(false);
                    }
                } else if (state.equals(exitedPrefix) || state.startsWith(exitedPrefix + " ")) {
                    long elapsedMs = parseElapsedMs(state, exitedPrefix);
                    String label = (sessionAppName != null && !sessionAppName.isEmpty()) ? sessionAppName : fgTarget;
                    Log.i("IpaBox", fgTarget + " exited (" + elapsedMs + "ms), returning to IpaBox");
                    if (launchMetric != null) launchMetric.markDone(SystemClock.uptimeMillis(), "exited");
                    sessionBundleId = null;
                    if (panel != null) panel.setAppRevealAllowed(false);
                    hideLaunchOverlayImmediate();
                    if (elapsedMs >= 0 && elapsedMs < 2500L) {
                        Toast.makeText(ContainerActivity.this,
                                getString(R.string.app_exited_unexpectedly, label), Toast.LENGTH_LONG).show();
                    }
                    removeAppTask();
                    return;
                } else if (state.equals(crashedPrefix) || state.startsWith(crashedPrefix + " ")) {
                    long elapsedMs = parseElapsedMs(state, crashedPrefix);
                    String label = (sessionAppName != null && !sessionAppName.isEmpty()) ? sessionAppName : fgTarget;
                    Log.w("IpaBox", fgTarget + " crashed on launch (" + elapsedMs + "ms), returning to IpaBox");
                    if (launchMetric != null) launchMetric.markDone(SystemClock.uptimeMillis(), "crashed");
                    sessionBundleId = null;
                    if (panel != null) panel.setAppRevealAllowed(false);
                    hideLaunchOverlayImmediate();
                    Toast.makeText(ContainerActivity.this,
                            getString(R.string.app_crashed_on_launch, label), Toast.LENGTH_LONG).show();
                    removeAppTask();
                    return;
                } else if (!overlayVisible
                        && activeLaunchBundleId == null
                        && pendingBundleId == null
                        && state.startsWith("ACTIVE ")
                        && state.endsWith(" ios_switch")) {
                    String tail = state.substring("ACTIVE ".length()).trim();
                    int sp = tail.indexOf(' ');
                    String otherBundle = sp > 0 ? tail.substring(0, sp) : tail;
                    if (!otherBundle.isEmpty()
                            && !otherBundle.equals(fgTarget)
                            && !otherBundle.equals(handingOffBundleId)) {
                        handleIosForegroundSwitch(otherBundle);
                        return;
                    }
                }
            }
        }

        long nextPoll = (launchOverlay != null && launchOverlay.getVisibility() == View.VISIBLE
                && !launchOverlayFading && !launchOverlayFadeScheduled)
                ? 150L : 500L;
        fpsHandler.postDelayed(pollControlFallback, nextPoll);
    }

    private void handleIosForegroundSwitch(String otherBundle) {
        handingOffBundleId = otherBundle;
        String cachedName = null;
        synchronized (SESSION_LOCK) {
            SessionRecord rec = sessions.get(otherBundle);
            if (rec != null) cachedName = rec.name;
        }
        if (cachedName != null && !cachedName.isEmpty()) {
            completeIosForegroundSwitch(otherBundle, cachedName);
            return;
        }
        final int myGen = sessionGen;
        final android.content.Context app = getApplicationContext();
        new Thread(() -> {
            AppRegistry.AppInfo matched = AppRegistry.findApp(app, otherBundle);
            runOnUiThread(() -> {
                if (!activityStarted || sessionGen != myGen) return;
                if (matched != null) {
                    String name = (matched.displayName != null && !matched.displayName.isEmpty())
                            ? matched.displayName : otherBundle;
                    completeIosForegroundSwitch(otherBundle, name);
                }
            });
        }, "ios-switch-lookup").start();
    }

    @SuppressWarnings("deprecation")
    private void completeIosForegroundSwitch(String otherBundle, String displayName) {
        if (!activityStarted || isFinishing() || isDestroyed() || otherBundle.equals(sessionBundleId)) {
            return;
        }
        lastActiveBundleId = otherBundle;
        startActivity(launchIntent(this, otherBundle, displayName, true));
        overridePendingTransition(0, 0);
    }

    private static long parseElapsedMs(String line, String prefix) {
        if (line.length() <= prefix.length()) return -1L;
        String tail = line.substring(prefix.length()).trim();
        int space = tail.indexOf(' ');
        if (space >= 0) tail = tail.substring(0, space);
        try {
            return Long.parseLong(tail);
        } catch (NumberFormatException ignored) {
            return -1L;
        }
    }

    private FrameLayout buildLaunchOverlay() {
        FrameLayout overlay = new FrameLayout(this);
        overlay.setBackgroundColor(0xFF0E1117);
        overlay.setClickable(true);
        overlay.setFocusable(true);
        overlay.setVisibility(View.GONE);

        LinearLayout center = new LinearLayout(this);
        center.setOrientation(LinearLayout.VERTICAL);
        center.setGravity(Gravity.CENTER);
        center.setPadding(dp(32), dp(32), dp(32), dp(32));

        launchIconView = new ImageView(this);
        launchIconView.setVisibility(View.GONE);
        launchIconView.setScaleType(ImageView.ScaleType.CENTER_CROP);
        final float iconRadius = dp(19);
        launchIconView.setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline outline) {
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), iconRadius);
            }
        });
        launchIconView.setClipToOutline(true);
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(dp(84), dp(84));
        ilp.bottomMargin = dp(20);
        center.addView(launchIconView, ilp);

        launchTitleView = new TextView(this);
        launchTitleView.setTextColor(0xFFF5F5F7);
        launchTitleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        launchTitleView.setTypeface(Typeface.DEFAULT_BOLD);
        launchTitleView.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        tlp.bottomMargin = dp(8);
        center.addView(launchTitleView, tlp);

        TextView subtitle = new TextView(this);
        launchSubtitleView = subtitle;
        subtitle.setText(R.string.launching_app_hint);
        subtitle.setTextColor(0xFF9EA4B0);
        subtitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        subtitle.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        slp.bottomMargin = dp(24);
        center.addView(subtitle, slp);

        CupertinoSpinnerView spinner = new CupertinoSpinnerView(this);
        center.addView(spinner, new LinearLayout.LayoutParams(dp(30), dp(30)));

        overlay.addView(center, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER));
        return overlay;
    }

    private void showLaunchOverlay(String bundleId, String appName) {
        if (launchOverlay == null || !ContainerBridge.hasDirectLaunchDaemon(this)) return;
        if (panel != null) panel.setAppRevealAllowed(false);
        fpsHandler.removeCallbacks(pollBootReady);
        fpsHandler.removeCallbacks(pollControlFallback);
        fpsHandler.removeCallbacks(revealSettleTask);
        fpsHandler.removeCallbacks(fadeOutOverlayTask);
        pendingRevealBundleId = null;
        revealActiveAtMs = 0L;
        revealFramesBaseline = 0L;
        revealFromHome = false;
        revealFast = false;
        revealLastFrames = -1L;
        revealLastFrameAtMs = 0L;
        maskedForLeaving = false;
        activeLaunchBundleId = bundleId;
        activeLaunchAppName = appName;
        launchOverlayShownAtMs = SystemClock.uptimeMillis();
        if (launchMetric != null) launchMetric.markOverlay(launchOverlayShownAtMs);
        launchDispatchedAtMs = 0L;
        launchOkAtMs = 0L;
        String label = (appName != null && !appName.isEmpty()) ? appName : bundleId;
        if (bundleId.equals(sessionBundleId) && sessionIcon != null) {
            launchIconView.setImageBitmap(sessionIcon);
            launchIconView.setVisibility(View.VISIBLE);
        } else {
            launchIconView.setImageDrawable(null);
            launchIconView.setVisibility(View.GONE);
        }
        launchTitleView.setText(getString(R.string.launching_app, label));
        if (launchSubtitleView != null) {
            launchSubtitleView.setText(R.string.launching_app_hint);
        }
        launchOverlay.animate().cancel();
        launchOverlayFading = false;
        launchOverlayFadeScheduled = false;
        launchOverlay.setClickable(true);
        launchOverlay.setFocusable(true);
        launchOverlay.setAlpha(1f);
        launchOverlay.setVisibility(View.VISIBLE);
        fpsHandler.postDelayed(pollBootReady, 1000L);
    }

    private void revealLaunchedApp(String target, boolean fromHome) {
        if (launchOverlay == null || launchOverlay.getVisibility() != View.VISIBLE
                || launchOverlayFading || launchOverlayFadeScheduled) {
            return;
        }
        if (launchMetric != null) {
            launchMetric.markActive(SystemClock.uptimeMillis(), DisplayLink.frames(), fromHome);
        }
        revealActiveAtMs = SystemClock.uptimeMillis();
        revealFramesBaseline = DisplayLink.frames();
        revealFromHome = fromHome;
        revealLastFrames = revealFramesBaseline;
        revealLastFrameAtMs = revealActiveAtMs;
        pendingRevealBundleId = target;
        launchOverlayFadeScheduled = true;
        boolean fast = true;
        revealFast = fast;
        long settleMs = revealSettleMs(fromHome, switchingFromOtherApp, fast);
        switchingFromOtherApp = false;
        fpsHandler.removeCallbacks(revealSettleTask);
        fpsHandler.removeCallbacks(fadeOutOverlayTask);
        fpsHandler.postDelayed(revealSettleTask, settleMs);
    }

    private void startLaunchPolling(String bundleId) {
        fpsHandler.removeCallbacks(pollBootReady);
        if (launchSubtitleView != null) {
            launchSubtitleView.setText(R.string.launching_app_hint);
        }
        if (launchOverlay == null || launchOverlay.getVisibility() != View.VISIBLE) {
            if (ContainerBridge.hasDirectLaunchDaemon(this) && sessionBundleId != null) {
                fpsHandler.removeCallbacks(pollControlFallback);
                fpsHandler.postDelayed(pollControlFallback, 150L);
            }
            return;
        }
        if (activeLaunchBundleId != null && !activeLaunchBundleId.equals(bundleId)) return;
        activeLaunchBundleId = bundleId;
        launchDispatchedAtMs = SystemClock.uptimeMillis();
        if (launchMetric != null) launchMetric.markDispatched(launchDispatchedAtMs);
        fpsHandler.removeCallbacks(pollControlFallback);
        fpsHandler.postDelayed(pollControlFallback, 150L);
    }

    private void fadeOutLaunchOverlay() {
        fpsHandler.removeCallbacks(pollBootReady);
        fpsHandler.removeCallbacks(fadeOutOverlayTask);
        if (launchOverlay == null || launchOverlay.getVisibility() != View.VISIBLE || launchOverlayFading) return;
        launchOverlayFading = true;
        launchOverlayFadeScheduled = false;
        activeLaunchBundleId = null;
        launchDispatchedAtMs = 0L;
        launchOkAtMs = 0L;
        launchOverlay.setClickable(false);
        launchOverlay.setFocusable(false);
        final int revealGen = sessionGen;
        launchOverlay.animate()
                .alpha(0f)
                .setDuration(80L)
                .withEndAction(() -> {
                    launchOverlayFading = false;
                    if (launchOverlay != null) {
                        launchOverlay.setVisibility(View.GONE);
                        launchOverlay.setAlpha(1f);
                    }
                    if (launchMetric != null) {
                        launchMetric.markDone(SystemClock.uptimeMillis(), "ok");
                    }
                    ensurePeripheralsStarted(revealGen);
                })
                .start();
    }

    private void hideLaunchOverlayImmediate() {
        fpsHandler.removeCallbacks(pollBootReady);
        fpsHandler.removeCallbacks(pollControlFallback);
        fpsHandler.removeCallbacks(revealSettleTask);
        fpsHandler.removeCallbacks(fadeOutOverlayTask);
        pendingRevealBundleId = null;
        revealActiveAtMs = 0L;
        revealFramesBaseline = 0L;
        launchOverlayFading = false;
        launchOverlayFadeScheduled = false;
        activeLaunchBundleId = null;
        launchDispatchedAtMs = 0L;
        launchOkAtMs = 0L;
        if (launchOverlay != null) {
            launchOverlay.animate().cancel();
            launchOverlay.setClickable(false);
            launchOverlay.setFocusable(false);
            launchOverlay.setVisibility(View.GONE);
            launchOverlay.setAlpha(1f);
        }
    }

    private void attachFloatingControls(FrameLayout root) {
        View handle = new View(this);
        GradientDrawable handleBg = new GradientDrawable();
        handleBg.setColor(0x9914181E);
        handleBg.setCornerRadius(dp(4));
        handleBg.setStroke(dp(1), 0xCC3DDC84);
        handle.setBackground(handleBg);

        FrameLayout.LayoutParams hlp = new FrameLayout.LayoutParams(dp(8), dp(52), Gravity.END | Gravity.CENTER_VERTICAL);
        hlp.rightMargin = dp(4);
        edgeHandle = handle;

        LinearLayout pill = new LinearLayout(this);
        pill.setOrientation(LinearLayout.VERTICAL);
        pill.setPadding(dp(10), dp(6), dp(8), dp(6));
        GradientDrawable pillBg = new GradientDrawable();
        pillBg.setColor(0xE614181E);
        pillBg.setCornerRadius(dp(16));
        pillBg.setStroke(dp(1.5f), 0xFF3DDC84);
        pill.setBackground(pillBg);
        pill.setVisibility(View.GONE);
        controlPill = pill;

        LinearLayout topRow = new LinearLayout(this);
        topRow.setOrientation(LinearLayout.HORIZONTAL);
        topRow.setGravity(Gravity.CENTER_VERTICAL);

        fpsLabel = new TextView(this);
        fpsLabel.setText("-- FPS");
        fpsLabel.setTextColor(0xFF3DDC84);
        fpsLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        fpsLabel.setTypeface(Typeface.DEFAULT_BOLD);
        fpsLabel.setPadding(dp(2), 0, dp(8), 0);
        topRow.addView(fpsLabel);

        TextView homeBtn = pillAction(getString(R.string.overlay_home), 0xFFF5F5F7, 0xFF242A32);
        homeBtn.setOnClickListener(v -> backWithoutGesture());
        LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        btnLp.rightMargin = dp(6);
        topRow.addView(homeBtn, btnLp);

        if (ContainerSettings.isCameraEnabled(this)) {
            overlayCameraBtn = pillAction(getString(R.string.overlay_camera), 0xFFF5F5F7, 0xFF242A32);
            overlayCameraBtn.setOnClickListener(v -> showOverlayCameraDialog());
            refreshOverlayCameraButton();
            topRow.addView(overlayCameraBtn, btnLp);
        }

        TextView stopBtn = pillAction(getString(R.string.overlay_stop), 0xFFFF6961, 0xFF2D1E22);
        stopBtn.setOnClickListener(v -> {
            if (panel != null) panel.setAppRevealAllowed(false);
            new Thread(Kernel::shutdown, "overlay-stop").start();
            finishOtherSessions();
            removeAppTask();
        });
        topRow.addView(stopBtn, btnLp);

        TextView closeBtn = pillAction("×", 0xFF8E8E93, 0xFF242A32);
        closeBtn.setOnClickListener(v -> setOverlayExpanded(false));
        topRow.addView(closeBtn);

        pill.addView(topRow, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        View divider = new View(this);
        divider.setBackgroundColor(0x33FFFFFF);
        LinearLayout.LayoutParams divLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, Math.max(1, dp(1)));
        divLp.topMargin = dp(6);
        divLp.bottomMargin = dp(6);
        divider.setVisibility(View.GONE);
        switcherDivider = divider;
        pill.addView(divider, divLp);

        HorizontalScrollView scroll = new HorizontalScrollView(this);
        scroll.setHorizontalScrollBarEnabled(false);
        scroll.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
        scroll.setVisibility(View.GONE);
        switcherScroll = scroll;

        LinearLayout strip = new LinearLayout(this);
        strip.setOrientation(LinearLayout.HORIZONTAL);
        strip.setGravity(Gravity.CENTER_VERTICAL);
        switcherContainer = strip;
        scroll.addView(strip, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT));
        pill.addView(scroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        FrameLayout.LayoutParams plp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.END | Gravity.CENTER_VERTICAL);
        plp.leftMargin = dp(10);
        plp.rightMargin = dp(10);

        handle.setOnTouchListener(new View.OnTouchListener() {
            private float startRawY, startTransY;
            private boolean dragged;

            @Override
            public boolean onTouch(View v, MotionEvent e) {
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        startRawY = e.getRawY();
                        startTransY = v.getTranslationY();
                        dragged = false;
                        return true;
                    case MotionEvent.ACTION_MOVE: {
                        float dy = e.getRawY() - startRawY;
                        if (Math.abs(dy) > dp(6)) dragged = true;
                        if (dragged) {
                            float limit = Math.max(dp(120), root.getHeight() * 0.35f);
                            float clamped = Math.max(-limit, Math.min(limit, startTransY + dy));
                            v.setTranslationY(clamped);
                            pill.setTranslationY(clamped);
                        }
                        return true;
                    }
                    case MotionEvent.ACTION_UP:
                        if (!dragged) setOverlayExpanded(true);
                        return true;
                    default:
                        return false;
                }
            }
        });

        root.addView(handle, hlp);
        root.addView(pill, plp);
    }

    private void setOverlayExpanded(boolean expanded) {
        if (edgeHandle == null || controlPill == null) return;
        if (expanded) {
            edgeHandle.setVisibility(View.GONE);
            controlPill.setVisibility(View.VISIBLE);
            refreshOverlayCameraButton();
            refreshFloatingSwitcher();
            lastFpsFrames = DisplayLink.frames();
            lastFpsTimeMs = SystemClock.uptimeMillis();
            fpsLabel.setText("-- FPS");
            fpsHandler.removeCallbacks(fpsTick);
            fpsHandler.postDelayed(fpsTick, 1000L);
        } else {
            fpsHandler.removeCallbacks(fpsTick);
            controlPill.setVisibility(View.GONE);
            edgeHandle.setVisibility(View.VISIBLE);
        }
    }

    private void refreshOverlayCameraButton() {
        if (overlayCameraBtn == null) return;
        boolean virtualOn = VirtualCameraConfig.isVirtualMode(this);
        overlayCameraBtn.setTextColor(virtualOn ? 0xFF3DDC84 : 0xFFF5F5F7);
        GradientDrawable bg = (GradientDrawable) overlayCameraBtn.getBackground();
        if (bg != null) {
            bg.setColor(virtualOn ? 0xFF1A2E24 : 0xFF242A32);
        }
    }

    private void showOverlayCameraDialog() {
        Context appCtx = getApplicationContext();
        int curMode = VirtualCameraConfig.getMode(appCtx);
        int curRot = VirtualCameraConfig.getExtraRotation(appCtx);
        int curMirror = VirtualCameraConfig.getMirror(appCtx);
        String mirrorLabel = getString(curMirror == VirtualCameraConfig.MIRROR_ON
                ? R.string.settings_camera_mirror_on
                : curMirror == VirtualCameraConfig.MIRROR_OFF
                ? R.string.settings_camera_mirror_off
                : R.string.settings_camera_mirror_auto);
        String mark = "✓ ";
        String[] items = new String[]{
                (curMode == VirtualCameraConfig.MODE_GPU_COMPAT ? mark : "")
                        + getString(R.string.settings_camera_mode_gpu),
                (curMode == VirtualCameraConfig.MODE_LEGACY_YUV ? mark : "")
                        + getString(R.string.settings_camera_mode_legacy),
                (curMode == VirtualCameraConfig.MODE_VIRTUAL_IMAGE ? mark : "")
                        + getString(R.string.settings_camera_mode_image),
                (curMode == VirtualCameraConfig.MODE_VIRTUAL_VIDEO ? mark : "")
                        + getString(R.string.settings_camera_mode_video),
                getString(R.string.overlay_camera_pick_image),
                getString(R.string.overlay_camera_pick_video),
                getString(R.string.overlay_camera_rotate_90, curRot),
                getString(R.string.overlay_camera_mirror_toggle, mirrorLabel)
        };
        new android.app.AlertDialog.Builder(this)
                .setTitle(R.string.overlay_camera_dialog_title)
                .setItems(items, (dialog, which) -> {
                    switch (which) {
                        case 0:
                            VirtualCameraConfig.setMode(appCtx, VirtualCameraConfig.MODE_GPU_COMPAT);
                            reloadCameraSource();
                            refreshOverlayCameraButton();
                            break;
                        case 1:
                            VirtualCameraConfig.setMode(appCtx, VirtualCameraConfig.MODE_LEGACY_YUV);
                            reloadCameraSource();
                            refreshOverlayCameraButton();
                            break;
                        case 2:
                            if (!VirtualCameraConfig.hasMedia(appCtx, false)) {
                                pickVirtualMedia(false);
                            } else {
                                VirtualCameraConfig.setMode(appCtx, VirtualCameraConfig.MODE_VIRTUAL_IMAGE);
                                reloadCameraSource();
                                refreshOverlayCameraButton();
                            }
                            break;
                        case 3:
                            if (!VirtualCameraConfig.hasMedia(appCtx, true)) {
                                pickVirtualMedia(true);
                            } else {
                                VirtualCameraConfig.setMode(appCtx, VirtualCameraConfig.MODE_VIRTUAL_VIDEO);
                                reloadCameraSource();
                                refreshOverlayCameraButton();
                            }
                            break;
                        case 4:
                            pickVirtualMedia(false);
                            break;
                        case 5:
                            pickVirtualMedia(true);
                            break;
                        case 6:
                            VirtualCameraConfig.setExtraRotation(appCtx, (curRot + 90) % 360);
                            reloadCameraSource();
                            break;
                        case 7:
                            int nextMirror = (curMirror + 1) % 3;
                            VirtualCameraConfig.setMirror(appCtx, nextMirror);
                            reloadCameraSource();
                            break;
                        default:
                            break;
                    }
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void pickVirtualMedia(boolean isVideo) {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType(isVideo ? "video/*" : "image/*");
        try {
            startActivityForResult(intent, isVideo ? REQUEST_PICK_VIRTUAL_VIDEO : REQUEST_PICK_VIRTUAL_IMAGE);
        } catch (android.content.ActivityNotFoundException e) {
            Toast.makeText(this, R.string.settings_camera_media_failed, Toast.LENGTH_SHORT).show();
        }
    }

    private TextView pillAction(String label, int textColor, int bgColor) {
        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextColor(textColor);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setPadding(dp(8), dp(5), dp(8), dp(5));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(bgColor);
        bg.setCornerRadius(dp(10));
        tv.setBackground(bg);
        return tv;
    }

    private void refreshFloatingSwitcher() {
        if (switcherContainer == null || switcherScroll == null || switcherDivider == null) return;
        syncSessionsFromAppTasks(this);
        List<SessionEntry> entries = new ArrayList<>();
        synchronized (SESSION_LOCK) {
            for (SessionRecord rec : sessions.values()) {
                String name = (rec.name != null && !rec.name.isEmpty()) ? rec.name : rec.bundleId;
                entries.add(new SessionEntry(rec.bundleId, name, rec.icon, rec.lastUsed));
            }
        }
        if (entries.size() < 2) {
            switcherDivider.setVisibility(View.GONE);
            switcherScroll.setVisibility(View.GONE);
            return;
        }
        entries.sort((a, b) -> {
            boolean aCur = a.bundleId.equals(sessionBundleId);
            boolean bCur = b.bundleId.equals(sessionBundleId);
            if (aCur != bCur) return aCur ? -1 : 1;
            return Long.compare(b.lastUsed, a.lastUsed);
        });

        switcherContainer.removeAllViews();
        for (int i = 0; i < entries.size(); i++) {
            SessionEntry entry = entries.get(i);
            boolean active = entry.bundleId.equals(sessionBundleId);

            LinearLayout chip = new LinearLayout(this);
            chip.setOrientation(LinearLayout.VERTICAL);
            chip.setGravity(Gravity.CENTER_HORIZONTAL);
            chip.setPadding(dp(6), dp(4), dp(6), dp(4));
            GradientDrawable chipBg = new GradientDrawable();
            chipBg.setColor(active ? 0xFF1F2B24 : 0xFF242A32);
            chipBg.setCornerRadius(dp(10));
            if (active) chipBg.setStroke(Math.max(1, dp(1)), 0xFF3DDC84);
            chip.setBackground(chipBg);

            int iconSize = dp(28);
            View iconView;
            if (entry.icon != null) {
                ImageView iv = new ImageView(this);
                iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
                iv.setImageBitmap(entry.icon);
                iconView = iv;
            } else {
                TextView letter = new TextView(this);
                String initial = entry.name.isEmpty() ? "?" : entry.name.substring(0, 1).toUpperCase();
                letter.setText(initial);
                letter.setTextColor(0xFFF5F5F7);
                letter.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
                letter.setTypeface(Typeface.DEFAULT_BOLD);
                letter.setGravity(Gravity.CENTER);
                letter.setBackgroundColor(HomeShortcuts.tileColor(entry.bundleId));
                iconView = letter;
            }
            iconView.setClipToOutline(true);
            iconView.setOutlineProvider(new ViewOutlineProvider() {
                @Override
                public void getOutline(View view, Outline outline) {
                    outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), dp(7));
                }
            });
            chip.addView(iconView, new LinearLayout.LayoutParams(iconSize, iconSize));

            TextView nameView = new TextView(this);
            nameView.setText(entry.name);
            nameView.setTextColor(active ? 0xFFFFFFFF : 0xFFD0D4DC);
            nameView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);
            nameView.setSingleLine(true);
            nameView.setEllipsize(TextUtils.TruncateAt.END);
            nameView.setMaxWidth(dp(56));
            nameView.setGravity(Gravity.CENTER);
            LinearLayout.LayoutParams nameLp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            nameLp.topMargin = dp(3);
            chip.addView(nameView, nameLp);

            chip.setOnClickListener(v -> {
                setOverlayExpanded(false);
                if (!active) {
                    startActivity(launchIntent(ContainerActivity.this, entry.bundleId, entry.name));
                }
            });
            chip.setOnLongClickListener(v -> {
                if (active) return false;
                closeSession(entry.bundleId);
                return true;
            });

            LinearLayout.LayoutParams chipLp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            if (i + 1 < entries.size()) chipLp.rightMargin = dp(6);
            switcherContainer.addView(chip, chipLp);
        }
        switcherDivider.setVisibility(View.VISIBLE);
        switcherScroll.setVisibility(View.VISIBLE);
    }

    private int dp(float v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }

    /**
     * Classic 12-spoke Apple-style activity indicator that advances while attached and visible.
     */
    private static final class CupertinoSpinnerView extends View {
        private static final int SPOKES = 12;
        private static final long FRAME_DELAY_MS = 80L;

        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private int step;
        private boolean animating;

        private final Runnable tick = new Runnable() {
            @Override
            public void run() {
                if (!animating) return;
                step = (step + 1) % SPOKES;
                invalidate();
                postDelayed(this, FRAME_DELAY_MS);
            }
        };

        CupertinoSpinnerView(Context context) {
            super(context);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeCap(Paint.Cap.ROUND);
        }

        private void updateAnimationState() {
            boolean shouldRun = isAttachedToWindow()
                    && getWindowVisibility() == View.VISIBLE
                    && isShown();
            if (shouldRun == animating) return;
            animating = shouldRun;
            removeCallbacks(tick);
            if (shouldRun) {
                postDelayed(tick, FRAME_DELAY_MS);
            }
        }

        @Override
        protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            updateAnimationState();
        }

        @Override
        protected void onDetachedFromWindow() {
            animating = false;
            removeCallbacks(tick);
            super.onDetachedFromWindow();
        }

        @Override
        protected void onVisibilityChanged(View changedView, int visibility) {
            super.onVisibilityChanged(changedView, visibility);
            updateAnimationState();
        }

        @Override
        protected void onWindowVisibilityChanged(int visibility) {
            super.onWindowVisibilityChanged(visibility);
            updateAnimationState();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            int w = getWidth();
            int h = getHeight();
            int size = Math.min(w, h);
            if (size <= 0) return;
            float cx = w * 0.5f;
            float cy = h * 0.5f;
            float inner = size * 0.23f;
            float outer = size * 0.45f;
            paint.setStrokeWidth(Math.max(2f, size * 0.088f));

            for (int i = 0; i < SPOKES; i++) {
                int dist = (step - i + SPOKES) % SPOKES;
                float fraction = 1f - (dist / (float) (SPOKES - 1));
                int alpha = Math.round((0.18f + 0.82f * fraction * fraction) * 255f);
                paint.setARGB(alpha, 0xEB, 0xEB, 0xF5);
                double rad = Math.toRadians(i * (360.0 / SPOKES) - 90.0);
                float cos = (float) Math.cos(rad);
                float sin = (float) Math.sin(rad);
                canvas.drawLine(
                        cx + inner * cos,
                        cy + inner * sin,
                        cx + outer * cos,
                        cy + outer * sin,
                        paint
                );
            }
        }
    }
}
