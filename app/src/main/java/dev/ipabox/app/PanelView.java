// SPDX-License-Identifier: GPL-3.0-or-later

package dev.ipabox.app;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.os.Build;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.view.Choreographer;
import android.view.Display;
import android.view.DisplayCutout;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowManager;

import java.lang.ref.WeakReference;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Container display surface hosting the zero-copy DisplayLink layer and touch/back bridging.
 */
final class PanelView extends SurfaceView implements SurfaceHolder.Callback, PanelLink.Listener {
    private volatile int requestedHz;
    private int activeDisplayModeId;
    private float activeRefreshRate;
    private long lastModeCheckFrames;
    private volatile boolean modeIdle;
    private final Runnable idleDisplayMode = this::checkIdleDisplayMode;
    private static final long IDLE_VRR_MS = 1000;
    private static final float TOP_EDGE_GUARD_FRACTION = 0.048f;
    private static final float BOTTOM_EDGE_GUARD_FRACTION = 0.028f;
    private static final int EDGE_GUARD_NONE = 0;
    private static final int EDGE_GUARD_TOP = 1;
    private static final int EDGE_GUARD_BOTTOM = 2;
    private static final float DEFAULT_ASPECT = 1170f / 2532f;
    private static final float MAX_FILL_STRETCH_RATIO = 1.20f;
    private static final int MAX_FINGERS = 5;
    private static final float GESTURE_EXCLUSION_HEIGHT_DP = 200f;
    private static final float GESTURE_EXCLUSION_WIDTH_DP = 48f;
    private static final long SPLASH_AFTER_MS = 300, SPLASH_FADE_MS = 180;
    private static final float SPLASH_WIDTH = 0.22f;
    private static final long READY_AT_LATEST_MS = 120_000;
    private static final long QUIET_MS = 100, MOVING_MS = 600, NO_FRAMES_MS = 3000;

    private final Object lock = new Object();
    private final Object drawLock = new Object();
    private Bitmap frame;
    private final Matrix frameMatrix = new Matrix();
    private boolean portraitLocked;
    private int quarterTurns;
    private boolean surfaceReady;
    private int surfaceWidth, surfaceHeight;
    private int layoutWidth, layoutHeight;
    private boolean surfaceCleared;
    private int settleFrames;
    private static final int SETTLE_FRAMES = Build.VERSION.SDK_INT < 34 ? 2 : 1;
    private final Runnable settle = this::settleSurface;
    private volatile boolean panelOn = true;
    private volatile boolean appRevealAllowed = true;
    private boolean connected;
    private ReadyRedraw readyRedraw;
    private boolean ready;
    private long connectedAt;
    private long readyAt, framesAtReady, framesSeen, lastFrameAt, firstFrameAt;
    private long linkFrames;
    private long linkBaseline;
    private BootStats stats;
    private boolean orientationSynced;
    private static volatile BootStats orientationSyncedBoot;
    private boolean orientationResyncPosted;
    private int orientationResyncGen;
    private volatile Runnable onOrientationResynced;
    private long readyStamp;
    private boolean nativeSizeLayout;
    private volatile long laidOutSize;
    private final RectF screen = new RectF();
    private int exclusionWidth, exclusionHeight;
    private int exclusionLeftW, exclusionRightW;
    private boolean exclusionRightEdge;
    private float exclusionDensity;
    private boolean exclusionActive;
    private Runnable onLayout;
    private int guestBrightness = -1;
    private BootStats guestBrightnessBoot;
    private final AtomicBoolean exclusionRefreshQueued = new AtomicBoolean();
    private final Runnable exclusionRefresh = () -> {
        exclusionRefreshQueued.set(false);
        if (Build.VERSION.SDK_INT >= 29) updateGestureExclusion(getWidth(), getHeight());
    };
    private final Paint bitmapPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    /**
     * Cosmetic top-cutout overlay (CutoutView) above the iPhone panel, aligned with the Android
     * camera cutout when present (#3345, #3403, #3404, #3405).
     */
    private static final float ISLAND_WIDTH_FRAC = 0.32f, ISLAND_HEIGHT_FRAC = 0.094f, ISLAND_MARGIN_FRAC = 0.03f;
    private static final float NOTCH_WIDTH_FRAC = 0.415f, NOTCH_HEIGHT_FRAC = 0.086f, NOTCH_CORNER = 0.4f;
    private final SharedPreferences cutoutPrefs;
    private final SharedPreferences.OnSharedPreferenceChangeListener cutoutChanged = (prefs, key) -> {
        if (key == null || ContainerSettings.KEY_CUTOUT_STYLE.equals(key)) refreshCutoutStyle();
    };
    private volatile int cutout;
    private volatile int cutoutQuadrant;
    private volatile float[] cachedHole;
    private final RectF islandPill = new RectF();
    private final Paint islandPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private CutoutView cutoutView;
    private final Runnable attachCutout = () -> {
        ViewGroup parent = getParent() instanceof ViewGroup ? (ViewGroup) getParent() : null;
        if (cutoutView == null || parent == null || cutoutView.getParent() != null || !isAttachedToWindow()) return;
        parent.addView(cutoutView, parent.indexOfChild(this) + 1,
                new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        cutoutView.setVisibility(cutout == ContainerSettings.CUTOUT_OFF ? INVISIBLE : VISIBLE);
        cutoutView.invalidate();
    };
    private final Runnable detachCutout = () -> {
        if (cutoutView == null || isAttachedToWindow() || !(cutoutView.getParent() instanceof ViewGroup)) return;
        ((ViewGroup) cutoutView.getParent()).removeView(cutoutView);
    };
    private final int[] pointerOfFinger = new int[MAX_FINGERS];
    private int stylusPointerId = -1;
    private float stylusX, stylusY;
    private boolean waking;
    private int edgeGuardZone = EDGE_GUARD_NONE;
    private boolean edgeGuardSwallowed;
    private int edgeGuardPointerId = -1;
    private float edgeGuardDownX, edgeGuardDownY;
    private long edgeGuardDownNanos;
    private volatile String status = "", statusDetail = "";
    private volatile String activeBundleId;
    private PanelLink link;

    private final BootAnimation animation;
    private long downSince = SystemClock.uptimeMillis();
    private long splashStart;
    private long splashFade;
    private boolean ticking;
    private final Runnable orientationResync = () -> {
        PanelLink target;
        int gen;
        synchronized (lock) {
            target = link;
            gen = orientationResyncGen;
        }
        updateQuarterTurns(getWidth(), getHeight());
        if (target == null) {
            Runnable told;
            synchronized (lock) {
                if (gen != orientationResyncGen) return;
                orientationResyncPosted = false;
                told = onOrientationResynced;
            }
            if (told != null) told.run();
            return;
        }
        target.resyncOrientation(() -> post(() -> {
            Runnable cur;
            synchronized (lock) {
                if (link != target || gen != orientationResyncGen) return;
                orientationResyncPosted = false;
                cur = onOrientationResynced;
            }
            if (cur != null) cur.run();
        }));
    };
    private final Runnable pendingRotationLayout = () -> {
        int w = getWidth(), h = getHeight();
        if (w > 0 && h > 0) {
            layoutScreen(w, h);
            draw();
        }
    };
    private final Choreographer.FrameCallback tick = nanos -> {
        ticking = false;
        draw();
        keepMoving();
    };

    PanelView(Context context) {
        super(context);
        animation = new BootAnimation(context);
        getHolder().addCallback(this);
        textPaint.setColor(Color.LTGRAY);
        textPaint.setTextAlign(Paint.Align.CENTER);
        islandPaint.setColor(Color.BLACK);
        if (ContainerDevice.current(context).isPhone()) {
            cutoutPrefs = ContainerSettings.prefs(context);
            cutout = ContainerSettings.getCutoutStyle(context);
            cutoutView = new CutoutView(context);
        } else {
            cutoutPrefs = null;
            cutout = ContainerSettings.CUTOUT_OFF;
            cutoutView = null;
        }
        java.util.Arrays.fill(pointerOfFinger, -1);
    }

    void setStatus(String line, String detail) {
        status = line;
        statusDetail = detail;
        draw();
    }

    void setActiveBundleId(String bundleId) {
        activeBundleId = bundleId;
    }

    void setLink(PanelLink link) {
        int q;
        synchronized (lock) {
            this.link = link;
            q = quarterTurns;
        }
        if (link != null) link.setDisplayQuarterTurns(q);
        onConnection(link, false);
    }

    void observe(PanelLink source, BootStats boot, boolean fresh) {
        boolean resetOrientation = false;
        synchronized (lock) {
            if (link != source) return;
            stats = boot;
            linkBaseline = linkFrames;
            if (boot != null && !fresh) {
                boot.resume(SystemClock.elapsedRealtime(), DisplayLink.frames());
                if (orientationSyncedBoot == boot) orientationSynced = true;
            } else if (fresh) {
                orientationSynced = false;
                orientationSyncedBoot = null;
                orientationResyncPosted = false;
                orientationResyncGen++;
                readyStamp = 0;
                resetOrientation = true;
            }
        }
        if (resetOrientation) removeCallbacks(orientationResync);
        post(() -> {
            synchronized (lock) {
                if (link != source) return;
            }
            if (guestBrightnessBoot == boot) return;
            guestBrightnessBoot = boot;
            guestBrightness = -1;
            if (getContext() instanceof Activity) applyBrightness((Activity) getContext());
        });
    }

    boolean orientationSettled() {
        synchronized (lock) {
            return quarterTurns == 0 || (orientationSynced && !orientationResyncPosted);
        }
    }

    void onOrientationResynced(Runnable r) {
        onOrientationResynced = r;
    }

    void resyncOrientation() {
        post(() -> {
            PanelLink target;
            synchronized (lock) { target = link; }
            if (target != null) target.resyncOrientation();
        });
    }

    void syncRotation() {
        int w = getWidth(), h = getHeight();
        int q = updateQuarterTurns(w, h);
        if (w > 0 && h > 0) {
            layoutScreen(w, h);
            draw();
            boolean expectLandscape = (q == 1 || q == 3);
            if (w != h && (w > h) != expectLandscape) {
                removeCallbacks(pendingRotationLayout);
                post(pendingRotationLayout);
            }
        }
    }

    void cancelTouches() {
        PanelLink target = link;
        long now = SystemClock.uptimeMillis() * 1_000_000L;
        if (target != null) {
            for (int f = 0; f < MAX_FINGERS; ++f) {
                if (pointerOfFinger[f] >= 0) {
                    target.touch(now, f, PanelLink.CANCEL, 0.5f, 0.5f);
                    pointerOfFinger[f] = -1;
                }
            }
            if (stylusPointerId >= 0) {
                target.stylus(now, PanelLink.STYLUS_CANCEL, 0, stylusX, stylusY, 0f, 0f, 0f);
            }
        } else {
            Arrays.fill(pointerOfFinger, -1);
        }
        stylusPointerId = -1;
        backFinger = -1;
        backEnding = false;
    }

    void setPortraitLocked(boolean locked) {
        if (portraitLocked == locked) return;
        cancelTouches();
        portraitLocked = locked;
        syncRotation();
    }

    private int updateQuarterTurns(int width, int height) {
        int q = 0;
        if (!portraitLocked) {
            Display d = getDisplay();
            int rot = d != null ? d.getRotation() : Surface.ROTATION_0;
            q = rot & 3;
            boolean naturalLandscape = false;
            if (d != null) {
                Display.Mode mode = d.getMode();
                if (mode != null && mode.getPhysicalWidth() > 0 && mode.getPhysicalHeight() > 0) {
                    naturalLandscape = mode.getPhysicalWidth() > mode.getPhysicalHeight();
                } else if (width > 0 && height > 0) {
                    naturalLandscape = (q == Surface.ROTATION_0 || q == Surface.ROTATION_180)
                            ? (width > height)
                            : (height > width);
                }
            }
            if (naturalLandscape) q = (q + 1) & 3;
        }
        PanelLink target;
        synchronized (lock) {
            quarterTurns = q;
            target = link;
        }
        if (target != null) target.setDisplayQuarterTurns(q);
        return q;
    }

    @Override
    protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
        super.onLayout(changed, left, top, right, bottom);
        if (Build.VERSION.SDK_INT >= 29) updateGestureExclusion(right - left, bottom - top);
    }

    void refreshGestureExclusion() {
        if (Build.VERSION.SDK_INT < 29) return;
        if (Looper.myLooper() == Looper.getMainLooper()) {
            updateGestureExclusion(getWidth(), getHeight());
        } else if (exclusionRefreshQueued.compareAndSet(false, true)) {
            post(exclusionRefresh);
        }
    }

    @android.annotation.TargetApi(29)
    private void updateGestureExclusion(int width, int height) {
        if (!showsIos()) {
            if (exclusionActive || exclusionWidth != 0) {
                exclusionActive = false;
                exclusionWidth = exclusionHeight = 0;
                setSystemGestureExclusionRects(Collections.emptyList());
            }
            return;
        }
        if (width <= 0 || height <= 0) return;
        float density = getResources().getDisplayMetrics().density;
        int sysLeft = 0, sysRight = 0;
        android.view.WindowInsets wi = getRootWindowInsets();
        if (wi != null) {
            android.graphics.Insets sg = Build.VERSION.SDK_INT >= 30
                    ? wi.getInsetsIgnoringVisibility(android.view.WindowInsets.Type.systemGestures())
                    : wi.getSystemGestureInsets();
            sysLeft = sg.left;
            sysRight = sg.right;
        }
        int minW = (int) Math.ceil(GESTURE_EXCLUSION_WIDTH_DP * density);
        int leftW = Math.min(width / 2, Math.max(minW, sysLeft));
        int rightW = Math.min(width / 2, Math.max(minW, sysRight));
        int exclH = Math.min(height, (int) (GESTURE_EXCLUSION_HEIGHT_DP * density));
        if (leftW <= 0 || exclH <= 0) return;
        boolean excludeRight = ContainerActivity.rightEdgeForwardsToIos(getContext());
        if (exclusionActive && width == exclusionWidth && height == exclusionHeight
                && leftW == exclusionLeftW && rightW == exclusionRightW
                && excludeRight == exclusionRightEdge && density == exclusionDensity) return;
        exclusionActive = true;
        exclusionWidth = width;
        exclusionHeight = height;
        exclusionLeftW = leftW;
        exclusionRightW = rightW;
        exclusionRightEdge = excludeRight;
        exclusionDensity = density;
        int exclTop = Math.max(0, Math.min(height - exclH, Math.round(height * 0.55f - exclH / 2f)));
        java.util.ArrayList<Rect> rects = new java.util.ArrayList<>(excludeRight ? 2 : 1);
        rects.add(new Rect(0, exclTop, leftW, exclTop + exclH));
        if (excludeRight && rightW > 0) rects.add(new Rect(width - rightW, exclTop, width, exclTop + exclH));
        setSystemGestureExclusionRects(rects);
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (cutoutPrefs != null) {
            cutoutPrefs.registerOnSharedPreferenceChangeListener(cutoutChanged);
            cutout = ContainerSettings.getCutoutStyle(getContext());
            post(attachCutout);
        }
        int hz = requestedHz;
        if (hz > 0) {
            DisplayLink.frameRate(this, hz);
            post(() -> applyDisplayMode(hz));
        }
    }

    @Override
    public WindowInsets onApplyWindowInsets(WindowInsets insets) {
        WindowInsets res = super.onApplyWindowInsets(insets);
        if (cutoutView != null) {
            post(() -> {
                int w = getWidth(), h = getHeight();
                if (w > 0 && h > 0) layoutScreen(w, h);
            });
        }
        if (Build.VERSION.SDK_INT >= 29) updateGestureExclusion(getWidth(), getHeight());
        return res;
    }

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        synchronized (lock) {
            surfaceReady = true;
            surfaceCleared = false;
            downSince = SystemClock.uptimeMillis();
        }
        DisplayLink.surface(this, holder.getSurface());
        placeLayer();
        int hz = requestedHz;
        if (hz > 0) {
            DisplayLink.frameRate(this, hz);
            post(() -> applyDisplayMode(hz));
        }
        draw();
        keepMoving();
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        synchronized (lock) {
            surfaceCleared = false;
            surfaceWidth = width;
            surfaceHeight = height;
            settleFrames = SETTLE_FRAMES;
        }
        if (getWidth() > 0 && getHeight() > 0) layoutScreen(getWidth(), getHeight());
        else layoutScreen(width, height);
        draw();
        removeCallbacks(settle);
        postOnAnimation(settle);
    }

    /**
     * Draws a resized surface again on the frames after the resize. The canvas reports the new size
     * at once, but the buffer it is posted in can still have the previous one, and so can that of a
     * second canvas in the same frame. Where the GPU's layer lies on the surface's window (before
     * Android 14) it takes that buffer's scale and crop, and with no CPU frames nothing else would
     * replace a stale one.
     */
    private void settleSurface() {
        boolean more;
        synchronized (lock) {
            if (!surfaceReady || settleFrames == 0) return;
            more = --settleFrames > 0;
        }
        draw();
        if (more) postOnAnimation(settle);
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        endFling();
        if (ticking) {
            ticking = false;
            Choreographer.getInstance().removeFrameCallback(tick);
        }
        synchronized (drawLock) {
            removeCallbacks(settle);
            synchronized (lock) {
                surfaceReady = false;
                surfaceWidth = surfaceHeight = 0;
                settleFrames = 0;
                surfaceCleared = false;
            }
            DisplayLink.surface(this, null);
        }
    }

    void refreshLayout() {
        int w = getWidth();
        int h = getHeight();
        if (w > 0 && h > 0) {
            layoutScreen(w, h);
            draw();
        }
    }

    private static float phoneAspect(Context context) {
        ContainerDevice dev = ContainerDevice.current(context);
        if (dev.isPad()) return dev.aspect;
        try {
            PhoneDisplay display = Kernel.phoneDisplay(context);
            if (display != null) return (float) display.width / display.height;
        } catch (IllegalArgumentException ignored) { }
        return DEFAULT_ASPECT;
    }

    private void layoutScreen(int width, int height) {
        if (width <= 0 || height <= 0) return;
        int q = updateQuarterTurns(width, height);
        boolean rotated = (q & 1) != 0;
        float aspect = phoneAspect(getContext());
        boolean hasFrame;
        long hostSize = 0;
        int panelWidth = 0, panelHeight = 0;
        synchronized (lock) {
            hasFrame = frame != null && frame.getHeight() > 0;
            if (hasFrame) {
                panelWidth = frame.getWidth();
                panelHeight = frame.getHeight();
                aspect = (float) panelWidth / panelHeight;
            }
        }
        if (!hasFrame) {
            hostSize = DisplayLink.frameSize();
            int fw = (int) (hostSize >>> 32), fh = (int) hostSize;
            if (fw > 0 && fh > 0) {
                panelWidth = fw;
                panelHeight = fh;
                aspect = (float) fw / fh;
            } else {
                hostSize = 0;
                ContainerDevice dev = ContainerDevice.current(getContext());
                if (dev.isPad()) {
                    panelWidth = dev.defaultWidth;
                    panelHeight = dev.defaultHeight;
                } else {
                    try {
                        PhoneDisplay display = Kernel.phoneDisplay(getContext());
                        if (display != null) {
                            panelWidth = display.width;
                            panelHeight = display.height;
                        }
                    } catch (IllegalArgumentException ignored) { }
                }
            }
        }
        int frameWidth = rotated ? panelHeight : panelWidth;
        int frameHeight = rotated ? panelWidth : panelHeight;
        float displayAspect = (rotated && aspect > 0f) ? (1f / aspect) : aspect;
        laidOutSize = hostSize;
        boolean nativeSize = ContainerSettings.isPixelPerfectEnabled(getContext())
                && frameWidth > 0 && frameHeight > 0
                && frameWidth <= width && frameHeight <= height;
        float hostAspect = (float) width / height;
        float ratio = Math.max(hostAspect / displayAspect, displayAspect / hostAspect);
        float[] hole = cutoutView != null ? punchHole() : null;
        if (!nativeSize && ratio <= MAX_FILL_STRETCH_RATIO) {
            synchronized (lock) {
                nativeSizeLayout = false;
                layoutWidth = width;
                layoutHeight = height;
                screen.set(0f, 0f, width, height);
                updateCutoutLocked(width, height, 0f, 0f, width, height, q, hole);
            }
            placeLayer();
            if (cutoutView != null) cutoutView.postInvalidate();
            return;
        }
        float w, h;
        if (nativeSize) {
            w = frameWidth;
            h = frameHeight;
        } else {
            w = Math.min(width, height * displayAspect);
            h = w / displayAspect;
            if (Math.abs(width / displayAspect - height) <= width / 320f) {
                w = width;
                h = height;
            }
        }
        float left = (width - w) / 2, top = (height - h) / 2;
        synchronized (lock) {
            int l = Math.round(left);
            int t = Math.round(top);
            int r = Math.round(left + w);
            int b = Math.round(top + h);
            if (w <= width) {
                l = Math.max(0, l);
                r = Math.min(width, r);
            }
            if (h <= height) {
                t = Math.max(0, t);
                b = Math.min(height, b);
            }
            nativeSizeLayout = nativeSize;
            layoutWidth = width;
            layoutHeight = height;
            screen.set(l, t, r, b);
            updateCutoutLocked(width, height, left, top, w, h, q, hole);
        }
        placeLayer();
        Runnable cb = onLayout;
        if (cb != null) post(cb);
        if (cutoutView != null) cutoutView.postInvalidate();
    }

    /** The panel's rectangle in this view. */
    void screen(RectF out) {
        synchronized (lock) { out.set(screen); }
    }

    /** Told (on the main thread) when the panel's rectangle changes. */
    void onLayout(Runnable r) {
        onLayout = r;
    }

    void applyBrightness(Activity a) {
        WindowBrightness.apply(a, guestBrightness);
    }

    @Override
    public void onBrightness(PanelLink source, int percent) {
        post(() -> {
            BootStats boot;
            synchronized (lock) {
                if (link != source) return;
                boot = stats;
            }
            guestBrightnessBoot = boot;
            guestBrightness = percent;
            if (getContext() instanceof Activity) applyBrightness((Activity) getContext());
        });
    }

    static final class PerformanceSnapshot {
        final long linkFrames;
        final boolean connected, panelOn;
        final int requestedHz;

        private PerformanceSnapshot(long linkFrames, boolean connected, boolean panelOn, int requestedHz) {
            this.linkFrames = linkFrames;
            this.connected = connected;
            this.panelOn = panelOn;
            this.requestedHz = requestedHz;
        }
    }

    PerformanceSnapshot performanceSnapshot() {
        synchronized (lock) {
            return new PerformanceSnapshot(linkFrames, connected, panelOn, requestedHz);
        }
    }

    private void placeLayer() {
        int l, t, w, h, q;
        float alpha;
        synchronized (lock) {
            float sx = PhoneDisplay.surfaceScale(layoutWidth, surfaceWidth);
            float sy = PhoneDisplay.surfaceScale(layoutHeight, surfaceHeight);
            l = Math.round(screen.left * sx);
            t = Math.round(screen.top * sy);
            w = Math.round(screen.right * sx) - l;
            h = Math.round(screen.bottom * sy) - t;
            q = quarterTurns;
            alpha = shown(SystemClock.uptimeMillis());
        }
        DisplayLink.alpha(this, alpha);
        DisplayLink.panel(this, l, t, w, h, q, panelOn);
    }

    private void draw() {
        float alpha;
        boolean needResync = false;
        synchronized (drawLock) {
            boolean byFrame;
            boolean layerOnScreen = DisplayLink.onScreen(this);
            synchronized (lock) {
                if (!surfaceReady) return;
                if (layerOnScreen) frame = null;
                byFrame = frame == null;
            }
            if (byFrame) layoutByFrameSize();
            boolean needCanvas;
            long now;
            float shown;
            boolean allowReveal;
            synchronized (lock) {
                if (!surfaceReady) return;
                now = SystemClock.uptimeMillis();
                allowReveal = appRevealAllowed;
                if (allowReveal) {
                    shown = iosShown(now);
                    boolean empty = frame == null && splashStart == 0;
                    needCanvas = !empty || !surfaceCleared;
                    alpha = shown(now);
                } else {
                    shown = 0f;
                    alpha = 0f;
                    needCanvas = !surfaceCleared;
                }
                if (alpha > 0f && !orientationSynced) {
                    orientationSynced = true;
                    orientationResyncPosted = true;
                    if (stats != null) orientationSyncedBoot = stats;
                    needResync = true;
                }
            }
            if (needCanvas) {
                Canvas c = getHolder().lockHardwareCanvas();
                if (c != null) {
                    boolean cleared = false;
                    try {
                        synchronized (lock) {
                            c.drawColor(Color.BLACK);
                            if (allowReveal) {
                                c.save();
                                if (layoutWidth != c.getWidth() || layoutHeight != c.getHeight()) {
                                    c.scale(PhoneDisplay.surfaceScale(layoutWidth, c.getWidth()),
                                            PhoneDisplay.surfaceScale(layoutHeight, c.getHeight()));
                                }
                                c.clipRect(screen);
                                if (frame != null && panelOn && shown > 0) {
                                    if (quarterTurns == 0) {
                                        c.drawBitmap(frame, null, screen, bitmapPaint);
                                    } else {
                                        frameMatrix.reset();
                                        frameMatrix.postTranslate(-frame.getWidth() / 2f, -frame.getHeight() / 2f);
                                        frameMatrix.postRotate(quarterTurns == 1 ? 270f : (quarterTurns == 2 ? 180f : 90f));
                                        float rw = (quarterTurns & 1) != 0 ? frame.getHeight() : frame.getWidth();
                                        float rh = (quarterTurns & 1) != 0 ? frame.getWidth() : frame.getHeight();
                                        frameMatrix.postScale(screen.width() / rw, screen.height() / rh);
                                        frameMatrix.postTranslate(screen.centerX(), screen.centerY());
                                        c.drawBitmap(frame, frameMatrix, bitmapPaint);
                                    }
                                }
                                if (splashStart != 0) drawSplash(c, splashTime(now), frame != null ? 1 - shown : 1);
                                c.restore();
                                cleared = frame == null && splashStart == 0;
                            } else {
                                cleared = frame == null;
                            }
                        }
                    } finally {
                        int width = c.getWidth(), height = c.getHeight();
                        boolean posted = true;
                        try {
                            getHolder().unlockCanvasAndPost(c);
                        } catch (IllegalStateException | IllegalArgumentException ignored) {
                            posted = false;
                        }
                        synchronized (lock) {
                            boolean sized = width == surfaceWidth && height == surfaceHeight;
                            surfaceCleared = posted && cleared && sized && settleFrames == 0;
                        }
                    }
                }
            }
        }
        DisplayLink.alpha(this, alpha);
        if (needResync) post(orientationResync);
        refreshGestureExclusion();
    }

    void layoutByFrameSize() {
        long size = DisplayLink.frameSize();
        if (size == 0 || size == laidOutSize) return;
        int w = getWidth(), h = getHeight();
        if (w <= 0 || h <= 0) return;
        layoutScreen(w, h);
    }

    /** Clears the CPU fallback bitmap and its staging buffer once the GPU layer has completed on screen. */
    void onLayerShown() {
        if (!DisplayLink.onScreen(this)) return;
        boolean hadFrame;
        synchronized (lock) {
            if (link != null) link.releaseFrameBuffer();
            hadFrame = frame != null;
            frame = null;
        }
        if (hadFrame) draw();
    }

    private void keepMoving() {
        boolean moving;
        synchronized (lock) {
            long now = SystemClock.uptimeMillis();
            boolean up = up(now);
            moving = surfaceReady && appRevealAllowed && (splashStart == 0 ? !up
                    : splashFade != 0 || up || now - splashStart < (long) (BootAnimation.INTRO * 1000));
        }
        if (moving && !ticking) {
            ticking = true;
            Choreographer.getInstance().postFrameCallback(tick);
        }
    }

    private float splashTime(long now) {
        return Math.min(BootAnimation.INTRO, (now - splashStart) / 1000f);
    }

    private float iosShown(long now) {
        if (!up(now)) {
            splashFade = 0;
            if (splashStart == 0 && now - downSince >= SPLASH_AFTER_MS) splashStart = now;
        } else if (splashStart != 0) {
            if (splashFade == 0 && homeShown(now) && now - splashStart >= (long) (BootAnimation.INTRO * 1000))
                splashFade = now;
            if (splashFade != 0 && now - splashFade >= SPLASH_FADE_MS) splashStart = splashFade = 0;
        }
        return shown(now);
    }

    private boolean homeShown(long now) {
        if (!ready) return true;
        long frames = DisplayLink.frames() + linkFrames;
        if (frames != framesSeen) {
            framesSeen = frames;
            lastFrameAt = now;
            if (firstFrameAt == 0 && frames != framesAtReady) firstFrameAt = now;
        }
        if (firstFrameAt == 0) return now - readyAt >= NO_FRAMES_MS;
        return now - lastFrameAt >= QUIET_MS || now - firstFrameAt >= MOVING_MS;
    }

    private boolean up(long now) {
        return connected && (ready || now - connectedAt >= READY_AT_LATEST_MS);
    }

    private float shown(long now) {
        if (!appRevealAllowed) return 0;
        if (splashStart == 0) return up(now) ? 1 : 0;
        return splashFade == 0 ? 0 : Math.min(1, (float) (now - splashFade) / SPLASH_FADE_MS);
    }

    /** Hard gate keeping the native GPU layer hidden until the requested iOS app has settled. */
    void setAppRevealAllowed(boolean allowed) {
        if (appRevealAllowed == allowed) return;
        appRevealAllowed = allowed;
        if (allowed) {
            synchronized (lock) {
                splashStart = 0;
                splashFade = 0;
            }
        } else {
            DisplayLink.alpha(this, 0f);
        }
        draw();
        post(this::keepMoving);
    }

    private void drawSplash(Canvas c, float t, float opacity) {
        int saved = opacity < 1 ? c.saveLayerAlpha(screen, (int) (255 * opacity)) : c.save();
        c.drawColor(Color.BLACK);
        float scale = Math.min(screen.width(), screen.height());
        float unit = scale * SPLASH_WIDTH / BootAnimation.WIDTH;
        float cy = screen.centerY() - (BootAnimation.TOP + BootAnimation.BOTTOM) / 2 * unit;
        animation.draw(c, screen.centerX(), cy, unit, t);
        float told = Math.max(0, Math.min(1, (t - BootAnimation.INTRO + 0.6f) / 0.6f));
        if (told > 0) {
            float y = cy + BootAnimation.BOTTOM * unit + scale * 0.14f;
            textPaint.setAlpha((int) (200 * told));
            textPaint.setTextSize(scale * 0.045f);
            c.drawText(status, screen.centerX(), y, textPaint);
            textPaint.setTextSize(scale * 0.03f);
            c.drawText(statusDetail, screen.centerX(), y + scale * 0.07f, textPaint);
        }
        c.restoreToCount(saved);
    }

    private boolean skipLinkFrame() {
        if (!DisplayLink.onScreen(this)) return false;
        boolean hadFrame;
        synchronized (lock) {
            hadFrame = frame != null;
            frame = null;
            ++linkFrames;
        }
        if (hadFrame) draw();
        if (modeIdle && hasActiveDisplayTarget() && panelOn) {
            post(this::boostDisplayMode);
        }
        return true;
    }

    @Override
    public boolean onFrame(int width, int height, ByteBuffer pixels) {
        if (skipLinkFrame()) return false;
        boolean resized = false;
        // Keep a bitmap immutable until the canvas that references it is posted.
        synchronized (drawLock) {
            if (skipLinkFrame()) return false; // GPU may have taken over while waiting
            synchronized (lock) {
                if (frame == null || frame.getWidth() != width || frame.getHeight() != height) {
                    frame = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
                    resized = true;
                }
                frame.copyPixelsFromBuffer(pixels);
                ++linkFrames;
            }
        }
        if (resized) layoutScreen(getWidth(), getHeight());
        draw();
        if (modeIdle && hasActiveDisplayTarget() && panelOn) {
            post(this::boostDisplayMode);
        }
        return true;
    }

    @Override
    protected void onDetachedFromWindow() {
        if (cutoutPrefs != null) {
            cutoutPrefs.unregisterOnSharedPreferenceChangeListener(cutoutChanged);
            removeCallbacks(attachCutout);
            post(detachCutout);
        }
        endFling();
        removeCallbacks(idleDisplayMode);
        super.onDetachedFromWindow();
    }

    private void refreshCutoutStyle() {
        int style = ContainerSettings.getCutoutStyle(getContext());
        if (style == cutout) return;
        cutout = style;
        post(() -> {
            if (cutoutView != null) {
                cutoutView.setVisibility(style == ContainerSettings.CUTOUT_OFF ? INVISIBLE : VISIBLE);
            }
            syncRotation();
        });
    }

    private float[] punchHole() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            float[] found = findPunchHole(cutout == ContainerSettings.CUTOUT_ISLAND);
            cachedHole = found;
            return found;
        }
        return cachedHole;
    }

    private float[] findPunchHole(boolean preferPath) {
        if (Build.VERSION.SDK_INT < 28) return null;
        WindowInsets insets = getRootWindowInsets();
        DisplayCutout dc = insets != null ? insets.getDisplayCutout() : null;
        if (dc == null) return null;
        int windowH = getRootView().getHeight(), windowW = getRootView().getWidth();
        if (windowH <= 0 || windowW <= 0) return null;
        int[] at = new int[2];
        getLocationInWindow(at);
        float[] fromBounds = null;
        for (Rect r : dc.getBoundingRects()) {
            if (!cutoutOnEdge(r.centerX(), r.centerY(), windowW, windowH)) continue;
            fromBounds = new float[] {r.centerX() - at[0], r.centerY() - at[1], r.width(), r.height()};
            break;
        }
        if (!preferPath || Build.VERSION.SDK_INT < 31) return fromBounds;
        Path path = dc.getCutoutPath();
        if (path == null || path.isEmpty()) return fromBounds;
        RectF pb = new RectF();
        path.computeBounds(pb, true);
        if (pb.isEmpty() || !cutoutOnEdge(pb.centerX(), pb.centerY(), windowW, windowH)) return fromBounds;
        float[] fromPath = new float[] {pb.centerX() - at[0], pb.centerY() - at[1], pb.width(), pb.height()};
        if (fromBounds == null) return fromPath;
        float skew = (float) Math.hypot(fromPath[0] - fromBounds[0], fromPath[1] - fromBounds[1]);
        float holeSize = Math.max(1f, Math.min(fromPath[2], fromPath[3]));
        return skew > holeSize * 0.25f ? fromPath : fromBounds;
    }

    private static boolean cutoutOnEdge(float cx, float cy, int windowW, int windowH) {
        boolean inTop = cy < windowH / 8f;
        boolean inBottom = cy > windowH * 7 / 8f;
        boolean inSide = cx < windowW / 8f || cx > windowW * 7 / 8f;
        return inTop || inBottom || inSide;
    }

    private void updateCutoutLocked(int width, int height, float left, float top, float w, float h, int q, float[] hole) {
        islandPill.setEmpty();
        if (cutoutView == null || cutout == ContainerSettings.CUTOUT_OFF || w <= 0f || h <= 0f) return;
        boolean notch = cutout == ContainerSettings.CUTOUT_NOTCH;
        float bottom = top + h;
        if ((q & 1) == 0) {
            float pw = w * (notch ? NOTCH_WIDTH_FRAC : ISLAND_WIDTH_FRAC);
            float ph = w * (notch ? NOTCH_HEIGHT_FRAC : ISLAND_HEIGHT_FRAC);
            boolean topEdge = hole != null && hole[1] - hole[3] / 2f < top + h * 0.25f && hole[1] + hole[3] / 2f > top;
            boolean bottomEdge = hole != null && hole[1] + hole[3] / 2f > bottom - h * 0.25f && hole[1] - hole[3] / 2f < bottom;
            boolean overlapsX = hole != null && hole[0] + hole[2] / 2f > left && hole[0] - hole[2] / 2f < left + w;
            boolean useHole = (q == 2 ? bottomEdge : topEdge) && overlapsX;
            float cx = useHole ? hole[0] : left + w / 2f;
            float pillLeft = Math.max(left, Math.min(left + w - pw, cx - pw / 2f));
            if (q == 2) {
                float pillBottom = bottom - w * ISLAND_MARGIN_FRAC;
                if (!notch && useHole) {
                    pillBottom = Math.min(bottom - w * ISLAND_MARGIN_FRAC, Math.max(top + ph, hole[1] + ph / 2f));
                }
                islandPill.set(pillLeft, notch ? bottom - ph : pillBottom - ph, pillLeft + pw, notch ? bottom : pillBottom);
            } else {
                float pillTop = top + w * ISLAND_MARGIN_FRAC;
                if (!notch && useHole) {
                    pillTop = Math.min(top + h - ph, Math.max(top + w * ISLAND_MARGIN_FRAC, hole[1] - ph / 2f));
                }
                islandPill.set(pillLeft, notch ? top : pillTop, pillLeft + pw, (notch ? top : pillTop) + ph);
            }
        } else {
            if (notch) {
                float pw = h * NOTCH_HEIGHT_FRAC, ph = h * NOTCH_WIDTH_FRAC;
                float sideX = q == 1 ? left : left + w - pw;
                float cy = hole != null ? hole[1] : top + h / 2f;
                cy = Math.max(top + ph / 2f, Math.min(top + h - ph / 2f, cy));
                islandPill.set(sideX, cy - ph / 2f, sideX + pw, cy + ph / 2f);
            } else {
                float pw = h * ISLAND_HEIGHT_FRAC, ph = h * ISLAND_WIDTH_FRAC;
                float sideX = q == 1 ? left + h * ISLAND_MARGIN_FRAC : left + w - h * ISLAND_MARGIN_FRAC - pw;
                float cy = hole != null ? hole[1] : top + h / 2f;
                cy = Math.max(top + ph / 2f, Math.min(top + h - ph / 2f, cy));
                islandPill.set(sideX, cy - ph / 2f, sideX + pw, cy + ph / 2f);
            }
        }
        cutoutQuadrant = q;
        if (!islandPill.isEmpty()) {
            float visLeft = Math.max(0f, left), visTop = Math.max(0f, top);
            float visRight = Math.min(width, left + w), visBottom = Math.min(height, top + h);
            if (islandPill.left < visLeft) islandPill.offset(visLeft - islandPill.left, 0f);
            if (islandPill.top < visTop) islandPill.offset(0f, visTop - islandPill.top);
            if (islandPill.right > visRight) islandPill.offset(visRight - islandPill.right, 0f);
            if (islandPill.bottom > visBottom) islandPill.offset(0f, visBottom - islandPill.bottom);
        }
    }

    @Override
    public void onPower(PanelLink source, boolean on, int hz) {
        synchronized (lock) {
            if (source != link) return;
            panelOn = on;
            if (hz > requestedHz) requestedHz = hz;
        }
        if (hz > 0) {
            final int rateHz = requestedHz;
            DisplayLink.frameRate(this, rateHz);
            post(() -> applyDisplayMode(rateHz));
        }
        placeLayer();
        draw();
        refreshGestureExclusion();
        if (on) post(this::boostDisplayMode);
        else post(() -> {
            removeCallbacks(idleDisplayMode);
            setPreferredDisplay(0, 0f);
        });
    }

    private boolean hasActiveDisplayTarget() {
        return activeDisplayModeId != 0 || activeRefreshRate > 0f;
    }

    private static Display.Mode bestModeForRate(Display display, int hz) {
        Display.Mode now = display.getMode(), best = null;
        if (now == null) return null;
        for (Display.Mode m : display.getSupportedModes()) {
            if (m.getPhysicalWidth() != now.getPhysicalWidth() || m.getPhysicalHeight() != now.getPhysicalHeight()) {
                continue;
            }
            boolean enough = m.getRefreshRate() > hz - 1, bestEnough = best != null && best.getRefreshRate() > hz - 1;
            if (best == null || (enough && !bestEnough)
                    || (enough == bestEnough && (enough ? m.getRefreshRate() < best.getRefreshRate()
                                                        : m.getRefreshRate() > best.getRefreshRate()))) {
                best = m;
            }
        }
        return best;
    }

    private void applyDisplayMode(int hz) {
        Display display = getDisplay();
        if (display == null || !(getContext() instanceof Activity)) return;
        Display.Mode now = display.getMode(), best = bestModeForRate(display, hz);
        if (best == null || now == null) return;
        boolean oneSize = true;
        for (Display.Mode m : display.getSupportedModes()) {
            if (m.getPhysicalWidth() != now.getPhysicalWidth() || m.getPhysicalHeight() != now.getPhysicalHeight()) {
                oneSize = false;
                break;
            }
        }
        int modeId = oneSize ? 0 : best.getModeId();
        float rate = oneSize ? best.getRefreshRate() : 0f;
        if (Build.VERSION.SDK_INT >= 30 && DisplayLink.LOADED && hz > 60) {
            activeDisplayModeId = modeId;
            activeRefreshRate = rate;
            if (panelOn) boostDisplayMode();
            else {
                removeCallbacks(idleDisplayMode);
                setPreferredDisplay(0, 0f);
            }
        } else {
            activeDisplayModeId = 0;
            activeRefreshRate = 0f;
            removeCallbacks(idleDisplayMode);
            setPreferredDisplay(modeId, rate);
        }
    }

    /** Whether the guest panel is currently on. */
    boolean isPanelOn() {
        return panelOn;
    }

    private void setPreferredDisplay(int modeId, float rate) {
        if (!(getContext() instanceof Activity)) return;
        modeIdle = (modeId == 0 && rate == 0f && hasActiveDisplayTarget());
        Window window = ((Activity) getContext()).getWindow();
        WindowManager.LayoutParams attrs = window.getAttributes();
        if (attrs.preferredDisplayModeId == modeId && attrs.preferredRefreshRate == rate) return;
        attrs.preferredDisplayModeId = modeId;
        attrs.preferredRefreshRate = rate;
        window.setAttributes(attrs);
    }

    private void boostDisplayMode() {
        if (!hasActiveDisplayTarget() || !panelOn) return;
        modeIdle = false;
        setPreferredDisplay(activeDisplayModeId, activeRefreshRate);
        lastModeCheckFrames = DisplayLink.frames();
        removeCallbacks(idleDisplayMode);
        postDelayed(idleDisplayMode, IDLE_VRR_MS);
    }

    private void checkIdleDisplayMode() {
        if (!hasActiveDisplayTarget()) return;
        long now = DisplayLink.frames();
        if (panelOn && now != lastModeCheckFrames) {
            lastModeCheckFrames = now;
            postDelayed(idleDisplayMode, IDLE_VRR_MS);
        } else {
            setPreferredDisplay(0, 0f);
        }
    }

    private static final class ReadyRedraw extends WeakReference<PanelView> implements Runnable {
        ReadyRedraw(PanelView panel) { super(panel); }

        @Override
        public void run() {
            PanelView panel = get();
            if (panel == null) return;
            synchronized (panel.lock) {
                if (panel.readyRedraw != this) return;
                panel.readyRedraw = null;
            }
            panel.draw();
            panel.keepMoving();
        }
    }

    @Override
    public void onConnection(PanelLink source, boolean isConnected) {
        ReadyRedraw previous, next;
        synchronized (lock) {
            if (link != source) return;
            previous = readyRedraw;
            next = isConnected ? new ReadyRedraw(this) : null;
            readyRedraw = next;
            long now = SystemClock.uptimeMillis();
            boolean wasUp = up(now);
            if (isConnected) {
                stats = Kernel.stats;
                linkBaseline = linkFrames;
                if (stats != null) stats.connection(SystemClock.elapsedRealtime());
            }
            connected = isConnected;
            connectedAt = now;
            if (wasUp) downSince = now;
        }
        if (previous != null) removeCallbacks(previous);
        if (isConnected) {
            int q;
            synchronized (lock) { q = quarterTurns; }
            source.setDisplayQuarterTurns(q);
            postDelayed(next, READY_AT_LATEST_MS);
        }
        if (!isConnected) {
            java.util.Arrays.fill(pointerOfFinger, -1);
            stylusPointerId = -1;
            post(() -> {
                removeCallbacks(idleDisplayMode);
                setPreferredDisplay(0, 0f);
            });
        }
        draw();
        post(this::keepMoving);
        refreshGestureExclusion();
    }

    void onReady(boolean isReady) {
        onReady(isReady, 0L);
    }

    void onReady(boolean isReady, long markerStamp) {
        boolean respringResync = false;
        synchronized (lock) {
            long now = SystemClock.uptimeMillis();
            boolean wasUp = up(now);
            if (isReady) {
                if (stats == null) stats = Kernel.stats;
                if (stats != null) stats.home(SystemClock.elapsedRealtime());
            }
            if (isReady && !ready) {
                readyAt = now;
                framesAtReady = framesSeen = DisplayLink.frames() + linkFrames;
                firstFrameAt = 0;
            } else if (isReady && ready && markerStamp != 0L && markerStamp != readyStamp) {
                respringResync = true;
                orientationResyncPosted = true;
            }
            ready = isReady;
            readyStamp = isReady ? markerStamp : 0L;
            if (wasUp && !up(now)) downSince = now;
        }
        draw();
        post(this::keepMoving);
        if (respringResync) postDelayed(orientationResync, 600L);
        refreshGestureExclusion();
    }

    private int fingerOf(int pointerId, boolean assign) {
        for (int f = 0; f < MAX_FINGERS; ++f)
            if (pointerOfFinger[f] == pointerId) return f;
        if (assign)
            for (int f = 0; f < MAX_FINGERS; ++f)
                if (pointerOfFinger[f] < 0) {
                    pointerOfFinger[f] = pointerId;
                    return f;
                }
        return -1;
    }

    private static long timeOf(MotionEvent e) {
        return android.os.Build.VERSION.SDK_INT >= 34 ? e.getEventTimeNanos() : e.getEventTime() * 1000000L;
    }

    private static long timeOf(MotionEvent e, int h) {
        return android.os.Build.VERSION.SDK_INT >= 34 ? e.getHistoricalEventTimeNanos(h) : e.getHistoricalEventTime(h) * 1000000L;
    }

    void resumeStats() {
        synchronized (lock) {
            stats = Kernel.stats;
            if (stats != null && !stats.ended()) {
                stats.resume(SystemClock.elapsedRealtime(), DisplayLink.frames() + linkFrames - linkBaseline);
            }
        }
    }

    void sampleFrames() {
        // Record the panel display's current refresh rate alongside each frame sample.
        Display display = getDisplay();
        int hz = display == null ? 0 : Math.round(display.getRefreshRate());
        synchronized (lock) {
            if (stats != null && stats == Kernel.stats && !stats.ended()) {
                stats.sample(SystemClock.elapsedRealtime(), DisplayLink.frames() + linkFrames - linkBaseline, hz);
            }
        }
    }

    private static void rotatePanelUv(float u, float v, int q, float[] out) {
        switch (q & 3) {
            case 1:  out[0] = 1f - v; out[1] = u;      break;
            case 2:  out[0] = 1f - u; out[1] = 1f - v; break;
            case 3:  out[0] = v;      out[1] = 1f - u; break;
            default: out[0] = u;      out[1] = v;      break;
        }
    }

    private void mapToPanel(float px, float py, float[] out) {
        float u, v;
        int q;
        synchronized (lock) {
            float adjY = nativeSizeLayout
                    ? PhoneDisplay.snapToHostRim(py, getHeight(), screen.top, screen.bottom,
                            16f * getResources().getDisplayMetrics().density)
                    : py;
            u = clamp01((px - screen.left) / screen.width());
            v = clamp01((adjY - screen.top) / screen.height());
            q = quarterTurns;
        }
        rotatePanelUv(u, v, q, out);
    }

    private void send(long nanos, int finger, int phase, float px, float py) {
        float[] mapped = new float[2];
        mapToPanel(px, py, mapped);
        link.touch(nanos, finger, phase, mapped[0], mapped[1]);
    }

    private void clearEdgeGuard() {
        edgeGuardZone = EDGE_GUARD_NONE;
        edgeGuardSwallowed = false;
        edgeGuardPointerId = -1;
    }

    private void flushEdgeGuardDown() {
        int pid = edgeGuardPointerId;
        float downX = edgeGuardDownX, downY = edgeGuardDownY;
        long downNanos = edgeGuardDownNanos;
        clearEdgeGuard();
        boostDisplayMode();
        int f = fingerOf(pid, true);
        if (f >= 0) send(downNanos, f, PanelLink.DOWN, downX, downY);
    }

    private void sendBackTouch(int finger, int phase, float u, float v) {
        int q;
        synchronized (lock) { q = quarterTurns; }
        float[] mapped = new float[2];
        rotatePanelUv(u, v, q, mapped);
        link.touch(0, finger, phase, mapped[0], mapped[1]);
    }

    private static final int SYNTHETIC = -2;
    private static final float BACK_COMMIT_X = 0.6f;
    private static final int BACK_END_STEPS = 4;
    private static final long BACK_END_STEP_MS = 12;
    private int backFinger = -1;
    private boolean backEnding;
    private boolean backFromRight;
    private float backX, backY;

    boolean backStart(float touchX, float touchY) {
        return backStart(touchX, touchY, false);
    }

    boolean backStart(float touchX, float touchY, boolean fromRight) {
        if (!showsIos()) return false;
        boostDisplayMode();
        if (backFinger >= 0) return true;
        int f = fingerOf(SYNTHETIC, true);
        if (f < 0) return true;
        backFinger = f;
        backEnding = false;
        backFromRight = fromRight;
        backX = fromRight ? 1f : 0f;
        backY = panelY(touchY);
        sendBackTouch(f, PanelLink.DOWN, backX, backY);
        backMove(touchX, touchY);
        return true;
    }

    void backMove(float touchX, float touchY) {
        if (!backHeld() || backEnding) return;
        boostDisplayMode();
        float x;
        synchronized (lock) {
            x = (touchX - screen.left) / screen.width();
        }
        backX = Math.max(0f, Math.min(1f, x));
        backY = panelY(touchY);
        sendBackTouch(backFinger, PanelLink.MOVE, backX, backY);
    }

    void backEnd(boolean commit) {
        if (!backHeld() || backEnding) return;
        backEnding = true;
        final int f = backFinger;
        final float from = backX;
        final float to = backFromRight
                ? (commit ? Math.min(backX, 1f - BACK_COMMIT_X) : 1f)
                : (commit ? Math.max(backX, BACK_COMMIT_X) : 0f);
        for (int s = 1; s <= BACK_END_STEPS; ++s) {
            final int step = s;
            postDelayed(() -> {
                if (backFinger != f || !backHeld()) return;
                backX = from + (to - from) * step / BACK_END_STEPS;
                sendBackTouch(f, PanelLink.MOVE, backX, backY);
                if (step == BACK_END_STEPS) {
                    sendBackTouch(f, PanelLink.UP, backX, backY);
                    pointerOfFinger[f] = -1;
                    backFinger = -1;
                }
            }, s * BACK_END_STEP_MS);
        }
    }

    void syntheticBackSwipe() {
        if (!showsIos() || backHeld()) return;
        float midY;
        synchronized (lock) {
            midY = (screen.top + screen.bottom) * 0.5f;
        }
        if (!backStart(0f, midY, false)) return;
        backEnd(true);
    }

    boolean showsIos() {
        if (!appRevealAllowed || link == null || !panelOn || waking) return false;
        synchronized (lock) {
            return connected && splashStart == 0;
        }
    }

    private boolean backHeld() {
        if (backFinger >= 0 && pointerOfFinger[backFinger] != SYNTHETIC) backFinger = -1;
        return backFinger >= 0;
    }

    private float panelY(float py) {
        synchronized (lock) {
            float adjY = nativeSizeLayout
                    ? PhoneDisplay.snapToHostRim(py, getHeight(), screen.top, screen.bottom,
                            16f * getResources().getDisplayMetrics().density)
                    : py;
            return Math.max(0f, Math.min(1f, (adjY - screen.top) / screen.height()));
        }
    }

    private final ScrollPacing scroll = new ScrollPacing();
    private VelocityTracker velocity;
    private boolean saverOn;

    private void endFling() {
        DisplayLink.fling(this, false);
        if (velocity != null) velocity.recycle();
        velocity = null;
    }

    private void trackScroll(MotionEvent e) {
        if (!DisplayLink.LOADED || Build.VERSION.SDK_INT < 31) return;
        int action = e.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            if (velocity != null) velocity.recycle();
            PowerManager pm = getContext().getSystemService(PowerManager.class);
            saverOn = pm != null && pm.isPowerSaveMode();
            DisplayLink.press(this, !saverOn && hasWindowFocus() ? requestedHz : 0);
            velocity = VelocityTracker.obtain();
            scroll.down(e.getX(), e.getY(), ViewConfiguration.get(getContext()).getScaledTouchSlop());
        } else if (action == MotionEvent.ACTION_CANCEL || action == MotionEvent.ACTION_POINTER_DOWN) {
            endFling();
        }
        if (velocity == null) return;
        velocity.addMovement(e);
        if (action == MotionEvent.ACTION_MOVE) {
            if (scroll.move(e.getX(), e.getY(), e.getEventTime())
                    && !saverOn && requestedHz >= 90 && hasWindowFocus()) {
                DisplayLink.drag(this, requestedHz);
            }
        } else if (action == MotionEvent.ACTION_UP) {
            ViewConfiguration config = ViewConfiguration.get(getContext());
            velocity.computeCurrentVelocity(1000);
            double speed = Math.hypot(velocity.getXVelocity(), velocity.getYVelocity());
            DisplayLink.fling(this, scroll.fling(e.getX(), e.getY(), e.getEventTime(), speed,
                    config.getScaledMinimumFlingVelocity()));
            velocity.recycle();
            velocity = null;
        }
    }

    private static boolean isStylus(MotionEvent e, int pointerIndex) {
        int tt = e.getToolType(pointerIndex);
        return tt == MotionEvent.TOOL_TYPE_STYLUS || tt == MotionEvent.TOOL_TYPE_ERASER;
    }

    private static float clamp01(float v) {
        return v < 0f ? 0f : (v > 1f ? 1f : v);
    }

    private void sendStylusSample(long nanos, int phase, boolean inRange, boolean touching,
                                  MotionEvent e, int i, int historyIndex) {
        float px = historyIndex < 0 ? e.getX(i) : e.getHistoricalX(i, historyIndex);
        float py = historyIndex < 0 ? e.getY(i) : e.getHistoricalY(i, historyIndex);
        float pressure = historyIndex < 0 ? e.getPressure(i) : e.getHistoricalPressure(i, historyIndex);
        float tiltRad = historyIndex < 0
                ? e.getAxisValue(MotionEvent.AXIS_TILT, i)
                : e.getHistoricalAxisValue(MotionEvent.AXIS_TILT, i, historyIndex);
        float orientRad = historyIndex < 0
                ? e.getAxisValue(MotionEvent.AXIS_ORIENTATION, i)
                : e.getHistoricalAxisValue(MotionEvent.AXIS_ORIENTATION, i, historyIndex);
        float u, v;
        int q;
        synchronized (lock) {
            float sw = screen.width(), sh = screen.height();
            u = sw > 0f ? clamp01((px - screen.left) / sw) : 0.5f;
            v = sh > 0f ? clamp01((py - screen.top) / sh) : 0.5f;
            q = quarterTurns & 3;
        }
        float[] mapped = new float[2];
        rotatePanelUv(u, v, q, mapped);
        float x = mapped[0];
        float y = mapped[1];
        float clampedPressure = clamp01(pressure);
        float halfPi = (float) (Math.PI * 0.5);
        float twoPi = (float) (Math.PI * 2.0);
        float tiltFromVerticalRad = Math.max(0f, Math.min(halfPi, tiltRad));
        float azimuthRad = ((orientRad + (1 + q) * halfPi) % twoPi + twoPi) % twoPi;
        int flags = 0;
        if (inRange) flags |= PanelLink.STYLUS_FLAG_IN_RANGE;
        if (touching) {
            flags |= PanelLink.STYLUS_FLAG_TOUCH;
            stylusX = x;
            stylusY = y;
        }
        if (e.getToolType(i) == MotionEvent.TOOL_TYPE_ERASER) flags |= PanelLink.STYLUS_FLAG_ERASER;
        int buttons = e.getButtonState();
        if ((buttons & (MotionEvent.BUTTON_STYLUS_PRIMARY | MotionEvent.BUTTON_STYLUS_SECONDARY)) != 0) {
            flags |= PanelLink.STYLUS_FLAG_BARREL;
        }
        link.stylus(nanos, phase, flags, x, y, clampedPressure, tiltFromVerticalRad, azimuthRad);
    }

    @Override
    public boolean onHoverEvent(MotionEvent e) {
        if (link == null || !showsIos()) return super.onHoverEvent(e);
        if (e.getPointerCount() <= 0 || !isStylus(e, 0)) return super.onHoverEvent(e);
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_HOVER_ENTER:
                sendStylusSample(timeOf(e), PanelLink.STYLUS_HOVER_ENTER, true, false, e, 0, -1);
                return true;
            case MotionEvent.ACTION_HOVER_MOVE:
                for (int h = 0; h < e.getHistorySize(); ++h) {
                    sendStylusSample(timeOf(e, h), PanelLink.STYLUS_HOVER_MOVE, true, false, e, 0, h);
                }
                sendStylusSample(timeOf(e), PanelLink.STYLUS_HOVER_MOVE, true, false, e, 0, -1);
                return true;
            case MotionEvent.ACTION_HOVER_EXIT:
                sendStylusSample(timeOf(e), PanelLink.STYLUS_HOVER_EXIT, false, false, e, 0, -1);
                return true;
            default:
                return super.onHoverEvent(e);
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        if (link == null) return false;
        int action = e.getActionMasked();
        // Ask ViewRootImpl for every move right as the gesture starts, without queueing them
        // behind the next choreographer frame callback.
        if (action == MotionEvent.ACTION_DOWN) {
            requestUnbufferedDispatch(e);
        }
        synchronized (lock) {
            if (splashStart != 0) {
                if (up(SystemClock.uptimeMillis()) && splashFade == 0 && action == MotionEvent.ACTION_DOWN) {
                    splashFade = SystemClock.uptimeMillis();
                    post(this::keepMoving);
                }
                return true;
            }
        }
        if (action == MotionEvent.ACTION_DOWN && !panelOn) {
            clearEdgeGuard();
            waking = true;
            refreshGestureExclusion();
            link.key(PanelLink.USAGE_POWER, true);
        }
        if (waking) {
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                waking = false;
                refreshGestureExclusion();
                link.key(PanelLink.USAGE_POWER, false);
            }
            return true;
        }
        trackScroll(e);
        if (action != MotionEvent.ACTION_DOWN && edgeGuardZone != EDGE_GUARD_NONE) {
            if (edgeGuardSwallowed) {
                if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                    clearEdgeGuard();
                }
                return true;
            }
            if (action == MotionEvent.ACTION_MOVE) {
                int idx = e.findPointerIndex(edgeGuardPointerId);
                if (idx < 0) {
                    clearEdgeGuard();
                    return true;
                }
                float dx = e.getX(idx) - edgeGuardDownX;
                float dy = e.getY(idx) - edgeGuardDownY;
                int slop = ViewConfiguration.get(getContext()).getScaledTouchSlop();
                if (dx * dx + dy * dy < (float) slop * slop) {
                    return true;
                }
                boolean pullFromTop = edgeGuardZone == EDGE_GUARD_TOP && dy > 0f && dy >= Math.abs(dx);
                boolean pullFromBottom = edgeGuardZone == EDGE_GUARD_BOTTOM && dy < 0f && -dy >= Math.abs(dx);
                if (pullFromTop || pullFromBottom) {
                    edgeGuardSwallowed = true;
                    return true;
                }
                flushEdgeGuardDown();
            } else if (action == MotionEvent.ACTION_UP) {
                int pid = edgeGuardPointerId;
                float downX = edgeGuardDownX, downY = edgeGuardDownY;
                long downNanos = edgeGuardDownNanos;
                int idx = e.findPointerIndex(pid);
                float upX = idx >= 0 ? e.getX(idx) : downX;
                float upY = idx >= 0 ? e.getY(idx) : downY;
                long upNanos = timeOf(e);
                clearEdgeGuard();
                if ((e.getFlags() & MotionEvent.FLAG_CANCELED) == 0) {
                    boostDisplayMode();
                    int f = fingerOf(pid, true);
                    if (f >= 0) {
                        send(downNanos, f, PanelLink.DOWN, downX, downY);
                        send(upNanos, f, PanelLink.UP, upX, upY);
                        pointerOfFinger[f] = -1;
                    }
                }
                return true;
            } else if (action == MotionEvent.ACTION_CANCEL) {
                clearEdgeGuard();
                return true;
            } else if (action == MotionEvent.ACTION_POINTER_DOWN) {
                flushEdgeGuardDown();
            }
        }
        switch (action) {
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_POINTER_DOWN: {
                int i = e.getActionIndex();
                if (action == MotionEvent.ACTION_DOWN) clearEdgeGuard();
                float ny;
                boolean hasScreen;
                synchronized (lock) {
                    hasScreen = screen.height() > 0f;
                    ny = hasScreen ? (e.getY(i) - screen.top) / screen.height() : 1f;
                }
                // Swallow Android top/bottom system edge swipes while still allowing edge button taps.
                if (action == MotionEvent.ACTION_DOWN && hasScreen && !isStylus(e, i)
                        && (ny < TOP_EDGE_GUARD_FRACTION || ny > 1f - BOTTOM_EDGE_GUARD_FRACTION)) {
                    edgeGuardZone = ny < TOP_EDGE_GUARD_FRACTION ? EDGE_GUARD_TOP : EDGE_GUARD_BOTTOM;
                    edgeGuardSwallowed = false;
                    edgeGuardPointerId = e.getPointerId(i);
                    edgeGuardDownX = e.getX(i);
                    edgeGuardDownY = e.getY(i);
                    edgeGuardDownNanos = timeOf(e);
                    return true;
                }
                boostDisplayMode();
                if (isStylus(e, i)) {
                    int pid = e.getPointerId(i);
                    if (stylusPointerId >= 0 && stylusPointerId != pid) {
                        link.stylus(timeOf(e), PanelLink.STYLUS_CANCEL, 0, stylusX, stylusY, 0f, 0f, 0f);
                    }
                    stylusPointerId = pid;
                    sendStylusSample(timeOf(e), PanelLink.STYLUS_DOWN, true, true, e, i, -1);
                } else {
                    int f = fingerOf(e.getPointerId(i), true);
                    if (f >= 0) send(timeOf(e), f, PanelLink.DOWN, e.getX(i), e.getY(i));
                }
                break;
            }
            case MotionEvent.ACTION_MOVE:
                boostDisplayMode();
                for (int h = 0; h <= e.getHistorySize(); ++h) {
                    boolean last = h == e.getHistorySize();
                    long at = last ? timeOf(e) : timeOf(e, h);
                    for (int i = 0; i < e.getPointerCount(); ++i) {
                        if (isStylus(e, i)) {
                            if (stylusPointerId >= 0 && e.getPointerId(i) == stylusPointerId) {
                                sendStylusSample(at, PanelLink.STYLUS_MOVE, true, true, e, i, last ? -1 : h);
                            }
                            continue;
                        }
                        int f = fingerOf(e.getPointerId(i), false);
                        if (f < 0) continue;
                        if (last) send(at, f, PanelLink.MOVE, e.getX(i), e.getY(i));
                        else send(at, f, PanelLink.MOVE, e.getHistoricalX(i, h), e.getHistoricalY(i, h));
                    }
                }
                break;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_POINTER_UP: {
                int i = e.getActionIndex();
                // Palm rejection can cancel just this pointer while the others keep drawing.
                boolean canceled = (e.getFlags() & MotionEvent.FLAG_CANCELED) != 0;
                if (isStylus(e, i)) {
                    if (stylusPointerId >= 0 && e.getPointerId(i) == stylusPointerId) {
                        int phase = canceled ? PanelLink.STYLUS_CANCEL : PanelLink.STYLUS_UP;
                        sendStylusSample(timeOf(e), phase, false, false, e, i, -1);
                        stylusPointerId = -1;
                    }
                } else {
                    int f = fingerOf(e.getPointerId(i), false);
                    if (f >= 0) {
                        int phase = canceled ? PanelLink.CANCEL : PanelLink.UP;
                        send(timeOf(e), f, phase, e.getX(i), e.getY(i));
                        pointerOfFinger[f] = -1;
                    }
                }
                break;
            }
            case MotionEvent.ACTION_CANCEL:
                for (int i = 0; i < e.getPointerCount(); ++i) {
                    if (isStylus(e, i)) {
                        if (stylusPointerId >= 0 && e.getPointerId(i) == stylusPointerId) {
                            sendStylusSample(timeOf(e), PanelLink.STYLUS_CANCEL, false, false, e, i, -1);
                            stylusPointerId = -1;
                        }
                        continue;
                    }
                    int f = fingerOf(e.getPointerId(i), false);
                    if (f >= 0) {
                        send(timeOf(e), f, PanelLink.CANCEL, e.getX(i), e.getY(i));
                        pointerOfFinger[f] = -1;
                    }
                }
                break;
            default:
                break;
        }
        return true;
    }

    private final class CutoutView extends View {
        private final RectF pill = new RectF();

        CutoutView(Context context) {
            super(context);
            setClickable(false);
            setFocusable(false);
            setVisibility(INVISIBLE);
        }

        @Override
        protected void onDraw(Canvas c) {
            int style;
            int q;
            synchronized (lock) {
                if (islandPill.isEmpty()) return;
                pill.set(islandPill);
                style = cutout;
                q = cutoutQuadrant;
            }
            if (style == ContainerSettings.CUTOUT_OFF) return;
            c.translate(PanelView.this.getLeft() - getLeft(), PanelView.this.getTop() - getTop());
            if (style == ContainerSettings.CUTOUT_NOTCH) {
                boolean landscape = (q & 1) != 0;
                float r = (landscape ? pill.width() : pill.height()) * NOTCH_CORNER;
                c.drawRoundRect(pill, r, r, islandPaint);
                if (landscape) {
                    if (q == 1) c.drawRect(pill.left, pill.top, pill.left + r, pill.bottom, islandPaint);
                    else c.drawRect(pill.right - r, pill.top, pill.right, pill.bottom, islandPaint);
                } else if (q == 2) {
                    c.drawRect(pill.left, pill.bottom - r, pill.right, pill.bottom, islandPaint);
                } else {
                    c.drawRect(pill.left, pill.top, pill.right, pill.top + r, islandPaint);
                }
            } else {
                float r = Math.min(pill.width(), pill.height()) / 2f;
                c.drawRoundRect(pill, r, r, islandPaint);
            }
        }
    }
}
