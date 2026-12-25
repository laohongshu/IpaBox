// SPDX-License-Identifier: GPL-3.0-or-later

package dev.ipabox.app;

import android.content.Context;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Host-to-guest command channel over /private/var/mobile/Media/IpaBoxControl.
 */
final class ContainerBridge {
    private static final String TAG = "IpaBox";
    private static final AtomicInteger CMD_SEQ = new AtomicInteger();
    private static Boolean cachedHasDaemon;

    private ContainerBridge() { }

    static synchronized boolean hasDirectLaunchDaemon(Context c) {
        if (cachedHasDaemon != null) return cachedHasDaemon;
        boolean found = false;
        try (ZipFile apk = new ZipFile(c.getApplicationInfo().sourceDir)) {
            found = apk.getEntry("assets/daemon/ipabox-daemon") != null;
        } catch (IOException ignored) { }
        cachedHasDaemon = found;
        return found;
    }

    static boolean requestLaunch(Context c, String bundleId) {
        clearPendingLaunchCommands(c);
        boolean queued = sendCommand(c, "launch " + bundleId + "\n");
        if (queued) Log.i(TAG, "queued launch " + bundleId);
        return queued;
    }

    static boolean requestTerminate(Context c, String bundleId) {
        if (bundleId == null || bundleId.isEmpty()
                || bundleId.indexOf('\n') >= 0
                || bundleId.indexOf('\r') >= 0
                || bundleId.indexOf(' ') >= 0) {
            return false;
        }
        boolean queued = sendCommand(c, "terminate " + bundleId + "\n");
        if (queued) Log.i(TAG, "queued terminate " + bundleId);
        return queued;
    }

    static boolean requestUninstall(Context c, String bundleId) {
        FastAppMode.clearTargetIfMatches(c, bundleId);
        clearUninstallResult(c);
        return sendCommand(c, "uninstall " + bundleId + "\n");
    }

    static boolean requestLaunchServicesRebuild(Context c, String reason) {
        clearUninstallResult(c);
        String tag = (reason == null || reason.trim().isEmpty()) ? "rebuild" : reason.trim();
        return sendCommand(c, "rebuild_ls " + tag + "\n");
    }

    static void clearUninstallResult(Context c) {
        File dir = controlDir(c);
        File f = new File(dir, ".uninstall-result");
        if (f.exists()) f.delete();
        File part = new File(dir, ".uninstall-result.part");
        if (part.exists()) part.delete();
    }

    static String readUninstallResult(Context c) {
        return readSmallFile(new File(controlDir(c), ".uninstall-result"));
    }

    static String waitForUninstallResult(Context c, String bundleId, long timeoutMs) {
        if (bundleId == null || bundleId.isEmpty()) return null;
        String okPrefix = "OK " + bundleId;
        String failPrefix = "FAIL " + bundleId;
        long deadline = System.currentTimeMillis() + Math.max(0L, timeoutMs);
        while (System.currentTimeMillis() <= deadline) {
            String res = readUninstallResult(c);
            if (isMatchingResult(res, okPrefix) || isMatchingResult(res, failPrefix)) {
                return res;
            }
            try {
                Thread.sleep(150L);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        String res = readUninstallResult(c);
        return (isMatchingResult(res, okPrefix) || isMatchingResult(res, failPrefix)) ? res : null;
    }

    static boolean isUninstallOk(String res, String bundleId) {
        if (bundleId == null || bundleId.isEmpty()) return false;
        return isMatchingResult(res, "OK " + bundleId);
    }

    private static boolean isMatchingResult(String res, String prefix) {
        return res != null && (res.equals(prefix) || res.startsWith(prefix + " "));
    }

    static synchronized boolean queuePendingUninstall(Context c, String bundleId) {
        if (bundleId == null || bundleId.isEmpty()) return false;
        FastAppMode.clearTargetIfMatches(c, bundleId);
        File dir = controlDir(c);
        if (!dir.isDirectory() && !dir.mkdirs()) return false;
        File pending = new File(dir, ".pending-uninstalls");
        try (FileOutputStream out = new FileOutputStream(pending, true)) {
            out.write((bundleId + "\n").getBytes(StandardCharsets.UTF_8));
            return true;
        } catch (IOException e) {
            Log.w(TAG, "cannot queue pending uninstall for " + bundleId, e);
            return false;
        }
    }

    static boolean queuePendingRebuild(Context c) {
        return queuePendingUninstall(c, "__REBUILD__");
    }

    static boolean sendOrientationLock(Context c, boolean locked) {
        return sendCommand(c, locked ? "orient_lock 1\n" : "orient_lock 0\n");
    }

    static void wakeInbox(Context c) {
        File inbox = new File(Kernel.home(c), "root/private/var/mobile/Media/iDroidInbox");
        wake(new File(inbox, ".wake"));
    }

    static File controlDir(Context c) {
        return new File(Kernel.home(c), "root/private/var/mobile/Media/IpaBoxControl");
    }

    static void clearAllPendingCommands(Context c) {
        File dir = controlDir(c);
        File[] files = dir.listFiles();
        if (files == null) return;
        for (File f : files) {
            String name = f.getName();
            if (name.endsWith(".cmd") || name.endsWith(".part")) {
                f.delete();
            }
        }
    }

    static void clearPendingLaunchCommands(Context c) {
        File dir = controlDir(c);
        File[] files = dir.listFiles();
        if (files == null) return;
        for (File f : files) {
            if (!f.getName().endsWith(".cmd")) continue;
            String text = readSmallFile(f);
            if (text != null && text.startsWith("launch ")) {
                f.delete();
            }
        }
    }

    static void clearLastLaunchResult(Context c) {
        File f = new File(controlDir(c), ".last-launch");
        if (f.exists()) f.delete();
    }

    static String readLastLaunchResult(Context c) {
        return readSmallFile(new File(controlDir(c), ".last-launch"));
    }

    static void clearForegroundState(Context c) {
        File f = new File(controlDir(c), ".foreground");
        if (f.exists()) f.delete();
    }

    static String readForegroundState(Context c) {
        return readSmallFile(new File(controlDir(c), ".foreground"));
    }

    static void clearForegroundStateIfMatches(Context c, String bundleId) {
        if (bundleId == null || bundleId.isEmpty()) return;
        String fg = readForegroundState(c);
        if (fg == null || fg.isEmpty()) return;
        String[] parts = fg.split("\\s+");
        if (parts.length >= 2 && bundleId.equals(parts[1])) {
            clearForegroundState(c);
        }
    }

    static void clearPhotoImportResult(Context c) {
        File f = new File(controlDir(c), ".photo-import");
        if (f.exists()) f.delete();
    }

    static boolean requestPhotoImport(Context c) {
        clearPhotoImportResult(c);
        return sendCommand(c, "import_photos 1\n");
    }

    static boolean requestMediaCommand(Context c, String action) {
        if (action == null || action.isEmpty()
                || action.indexOf('\n') >= 0
                || action.indexOf('\r') >= 0
                || action.indexOf(' ') >= 0) {
            return false;
        }
        return sendCommand(c, "media " + action + "\n");
    }

    static boolean requestMediaSeek(Context c, long positionMs) {
        return sendCommand(c, "media seek:" + Math.max(0L, positionMs) + "\n");
    }

    static boolean requestMediaRefresh(Context c) {
        return sendCommand(c, "media refresh\n");
    }

    static String readNowPlayingJson(Context c) {
        return readFileText(new File(controlDir(c), ".now-playing.json"), 16384);
    }

    static File nowPlayingArtFile(Context c) {
        return new File(controlDir(c), ".now-playing-art");
    }

    static void clearNowPlayingState(Context c) {
        File dir = controlDir(c);
        new File(dir, ".now-playing.json").delete();
        new File(dir, ".now-playing.json.part").delete();
        new File(dir, ".now-playing-art").delete();
        new File(dir, ".now-playing-art.part").delete();
    }

    static String readPhotoImportResult(Context c) {
        return readSmallFile(new File(controlDir(c), ".photo-import"));
    }

    static String waitForPhotoImportResult(Context c, long timeoutMs) {
        long deadline = System.currentTimeMillis() + Math.max(0L, timeoutMs);
        while (System.currentTimeMillis() <= deadline) {
            String res = readPhotoImportResult(c);
            if (res != null && !res.isEmpty()) return res;
            try {
                Thread.sleep(150L);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        return readPhotoImportResult(c);
    }

    private static String readSmallFile(File f) {
        return readFileText(f, 4096);
    }

    private static String readFileText(File f, int maxBytes) {
        if (!f.isFile() || f.length() == 0 || f.length() > maxBytes) return null;
        try (FileInputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[512];
            for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
            return out.toString("UTF-8").trim();
        } catch (IOException ignored) {
            return null;
        }
    }

    private static boolean sendCommand(Context c, String cmd) {
        File dir = controlDir(c);
        if (!dir.isDirectory() && !dir.mkdirs()) return false;
        String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.ROOT).format(new Date())
                + "-" + String.format(Locale.ROOT, "%06d", CMD_SEQ.getAndIncrement() & 0xFFFFFF);
        File part = new File(dir, stamp + ".part");
        File ready = new File(dir, stamp + ".cmd");
        try {
            try (FileOutputStream out = new FileOutputStream(part)) {
                out.write(cmd.getBytes(StandardCharsets.UTF_8));
            }
            if (!part.renameTo(ready)) {
                part.delete();
                return false;
            }
            wake(new File(dir, ".wake"));
            return true;
        } catch (IOException e) {
            Log.w(TAG, "cannot queue control command", e);
            part.delete();
            return false;
        }
    }

    private static void wake(File fifo) {
        try {
            FileDescriptor fd = Os.open(fifo.getPath(), OsConstants.O_WRONLY | OsConstants.O_NONBLOCK, 0);
            try {
                Os.write(fd, new byte[] {'\n'}, 0, 1);
            } finally {
                Os.close(fd);
            }
        } catch (ErrnoException | IOException e) {
            Log.i(TAG, "control daemon not reading yet (" + e.getMessage() + ")");
        }
    }
}
