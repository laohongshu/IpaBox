// SPDX-License-Identifier: GPL-3.0-or-later

package dev.ipabox.app;

import android.content.Context;
import android.util.DisplayMetrics;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * Coordinates optional Fast Single-App Mode (ipa-board replacing SpringBoard on iPhone containers)
 * while allowing clean, reversible switching back to Full SpringBoard Mode at any container reboot.
 */
final class FastAppMode {
    private static final String TAG = "IpaBox";
    static final String NONE = "-";
    private static volatile boolean bootedWithBoard;
    private static volatile String pendingBootBundleId;

    private FastAppMode() { }

    /**
     * True when Fast Lite Mode can use the lightweight ipa-board single-app host:
     * enabled on iPhone containers unless CarPlay or Sileo tweak injection requires SpringBoard.
     */
    static boolean isConfigured(Context c) {
        if (!ContainerSettings.isLiteModeEnabled(c)) return false;
        if (!ContainerDevice.current(c).isPhone()) return false;
        if (CarPlay.enabled(c) || ContainerSettings.isCarPlayEnabled(c)) return false;
        if (ContainerSettings.isSileoEnabled(c) && ContainerSettings.isTweaksEnabled(c)) return false;
        return true;
    }

    /** True when the currently running container booted under ipa-board. */
    static boolean isBoardBootActive(Context c) {
        if (Kernel.isRunning()) return bootedWithBoard;
        return hasActiveConfigFile(new File(Kernel.home(c), "root"));
    }

    static void setPendingBootTarget(String bundleId) {
        pendingBootBundleId = (bundleId != null && !bundleId.trim().isEmpty()) ? bundleId.trim() : null;
    }

    static void recordBootState(boolean boardActive) {
        bootedWithBoard = boardActive;
    }

    static boolean hasActiveConfigFile(File root) {
        File cfg = new File(root, "private/var/idroid/app-mode");
        File exe = new File(root, "System/Library/CoreServices/IPABoard.app/ipa-board");
        return cfg.isFile() && cfg.length() > 0 && exe.isFile();
    }

    /**
     * Called during pre-boot preparation BEFORE fwprep job runs:
     * - When Fast Single-App Mode is ON (and not Safe Mode), writes target bundleId (or "-")
     *   to private/var/idroid/app-mode so fwprep job prunes to ~36 services and activates ipa-board.
     * - When OFF, removes private/var/idroid/app-mode so fwprep job restores full SpringBoard.
     */
    static void syncBeforeFwprepJob(Context c, File root, boolean safeMode) {
        File idroidDir = new File(root, "private/var/idroid");
        File cfg = new File(idroidDir, "app-mode");
        boolean enable = !safeMode && isConfigured(c)
                && new File(root, "System/Library/CoreServices/IPABoard.app/ipa-board").isFile();
        if (!enable) {
            cfg.delete();
            new File(idroidDir, "app-open").delete();
            new File(idroidDir, "app-back").delete();
            new File(idroidDir, "safe-area").delete();
            return;
        }
        syncSafeAreaConfig(c, root);
        String target = pendingBootBundleId;
        pendingBootBundleId = null;
        if (target == null || target.isEmpty()) {
            String existing = readCurrentTarget(root);
            target = (existing != null && !existing.isEmpty()) ? existing : NONE;
        }
        writeTarget(root, target);
    }

    static String readCurrentTarget(File root) {
        File cfg = new File(root, "private/var/idroid/app-mode");
        if (!cfg.isFile()) return null;
        try {
            String s = new String(Files.readAllBytes(cfg.toPath()), StandardCharsets.UTF_8).trim();
            return s.isEmpty() ? null : s;
        } catch (IOException e) {
            return null;
        }
    }

    static boolean writeTarget(File root, String bundleId) {
        if (bundleId == null || bundleId.isEmpty()) bundleId = NONE;
        File dir = new File(root, "private/var/idroid");
        dir.mkdirs();
        File part = new File(dir, "app-mode.new");
        File dst = new File(dir, "app-mode");
        try {
            try (FileOutputStream out = new FileOutputStream(part)) {
                out.write((bundleId.trim() + "\n").getBytes(StandardCharsets.UTF_8));
            }
            if (!part.renameTo(dst)) {
                part.delete();
                return false;
            }
            return true;
        } catch (IOException e) {
            Log.w(TAG, "cannot write app-mode target", e);
            part.delete();
            return false;
        }
    }

    /** Writes top/bottom safeArea insets (in iOS points) and artworkSubtype for ipa-board scenes. */
    static void syncSafeAreaConfig(Context c, File root) {
        if (c == null || root == null) return;
        File dir = new File(root, "private/var/idroid");
        if (!dir.isDirectory() && !dir.mkdirs()) return;
        PhoneDisplay pd = PhoneDisplay.configured(c);
        int ptsW = pd.points > 0 ? pd.points : 390;
        int cutout = ContainerSettings.getCutoutStyle(c);

        int statusPx = 0;
        int resId = c.getResources().getIdentifier("status_bar_height", "dimen", "android");
        if (resId > 0) {
            try {
                statusPx = c.getResources().getDimensionPixelSize(resId);
            } catch (RuntimeException ignored) { }
        }
        DisplayMetrics dm = PhoneDisplay.screenMetrics(c);
        int shortPx = Math.max(1, Math.min(dm.widthPixels, dm.heightPixels));
        int hostTopPts = statusPx > 0 ? (int) Math.ceil((double) statusPx * ptsW / shortPx) + 4 : 44;

        int topPts;
        long subtype;
        if (cutout == ContainerSettings.CUTOUT_ISLAND) {
            int pillBottomPts = (int) Math.ceil(ptsW * 0.145);
            topPts = Math.max(59, Math.max(pillBottomPts, hostTopPts));
            subtype = 2556L;
        } else if (cutout == ContainerSettings.CUTOUT_NOTCH) {
            int notchBottomPts = (int) Math.ceil(ptsW * 0.115);
            topPts = Math.max(47, Math.max(notchBottomPts, hostTopPts));
            subtype = 2532L;
        } else {
            topPts = Math.max(44, hostTopPts);
            subtype = 2532L;
        }
        int bottomPts = 34;

        File part = new File(dir, "safe-area.new");
        File dst = new File(dir, "safe-area");
        String line = topPts + " " + bottomPts + " " + subtype + "\n";
        try {
            try (FileOutputStream out = new FileOutputStream(part)) {
                out.write(line.getBytes(StandardCharsets.UTF_8));
            }
            if (!part.renameTo(dst)) part.delete();
        } catch (IOException e) {
            part.delete();
        }
    }

    /** Switches or opens {@code bundleId} inside a running ipa-board container via app-open FIFO. */
    static boolean requestOpenOrSwitch(Context c, String bundleId) {
        if (bundleId == null || bundleId.isEmpty()) return false;
        File root = new File(Kernel.home(c), "root");
        syncSafeAreaConfig(c, root);
        String fg = ContainerBridge.readForegroundState(c);
        String activePrefix = "ACTIVE " + bundleId;
        if (fg != null && (fg.equals(activePrefix) || fg.startsWith(activePrefix + " "))) {
            return true;
        }
        ContainerBridge.clearLastLaunchResult(c);
        ContainerBridge.clearForegroundState(c);
        if (!writeTarget(root, bundleId)) return false;
        boolean signaled = AppBack.signalFifo(new File(root, "private/var/idroid/app-open"), (byte) '\n');
        if (signaled) Log.i(TAG, "ipa-board switch -> " + bundleId);
        return signaled;
    }

    static void clearTargetIfMatches(Context c, String bundleId) {
        if (bundleId == null || bundleId.isEmpty()) return;
        File root = new File(Kernel.home(c), "root");
        String current = readCurrentTarget(root);
        if (bundleId.equals(current)) {
            writeTarget(root, NONE);
            if (isBoardBootActive(c)) {
                AppBack.signalFifo(new File(root, "private/var/idroid/app-open"), (byte) '\n');
            }
        }
    }

    static void syncBackBridgeMarker(Context c, File root) {
        File dir = new File(root, "private/var/idroid");
        dir.mkdirs();
        File marker = new File(dir, "no-back-bridge");
        if (ContainerSettings.isBackBridgeEnabled(c)) {
            marker.delete();
        } else {
            try {
                if (!marker.exists()) {
                    try (FileOutputStream out = new FileOutputStream(marker)) {
                        out.write(new byte[] {'1', '\n'});
                    }
                }
            } catch (IOException ignored) { }
        }
    }
}
