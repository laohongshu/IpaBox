// SPDX-License-Identifier: GPL-3.0-or-later

package dev.ipabox.app;

import android.content.Context;
import android.os.Process;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Reclaims idle on-demand iOS XPC helper processes in Lite Mode and Fast Single-App Mode so
 * child process count stays low under Android 12+'s phantom-process limit. launchd transparently
 * respawns any reclaimed helper on the next XPC request.
 */
final class IdleHelpers {
    private static final String TAG = "IpaBox";
    private static final int IDLE_TICKS_THRESHOLD = 2;      // 2 * 10s = 20s at 0 CPU ticks
    private static final int FETCHING_TICKS_THRESHOLD = 6;  // 6 * 10s = 60s while lazy-store fetches

    /** 15-char Linux comm names of stateless on-demand Apple XPC helpers. */
    private static final Set<String> HELPERS = new HashSet<>(Arrays.asList(
            "installd",
            "com.apple.Mobil",   // com.apple.MobileInstallationHelperService
            "iconservicesage",   // iconservicesagent
            "com.apple.datam",   // com.apple.datamigrator
            "ACCHWComponentA",   // ACCHWComponentAuthService
            "UserFontManager",
            "MobileGestaltHe",   // MobileGestaltHelper
            "PerfPowerTeleme"    // PerfPowerTelemetryClientRegistrationService
    ));

    private static final class Seen {
        String name;
        long ticks;
        int idleCount;
    }

    private Map<Integer, Seen> seen = new HashMap<>();
    private long lastFetchedBytes = -1;

    synchronized void reset() {
        seen.clear();
        lastFetchedBytes = -1;
    }

    synchronized void sweepIfEnabled(Context c) {
        if (!ContainerSettings.isLiteModeEnabled(c)) {
            if (!seen.isEmpty()) seen.clear();
            return;
        }
        if (!Kernel.isRunning(c)) {
            seen.clear();
            return;
        }
        LazyStore.Progress store = LazyStore.readProgress(c);
        long prevFetched = lastFetchedBytes;
        lastFetchedBytes = store == null ? -1 : store.fetchedBytes;
        if (DownloadService.running()
                || DownloadService.installing()
                || isGuestInstallBusy(Kernel.home(c))
                || (store != null && (store.isPrefetching() || store.isFailing()))) {
            seen.clear();
            return;
        }
        int threshold = (lastFetchedBytes != prevFetched && lastFetchedBytes >= 0)
                ? FETCHING_TICKS_THRESHOLD : IDLE_TICKS_THRESHOLD;

        Map<Integer, Seen> current = new HashMap<>();
        int uid = Process.myUid();
        String[] entries = new File("/proc").list();
        if (entries != null) {
            for (String entry : entries) {
                if (entry.isEmpty() || entry.charAt(0) < '0' || entry.charAt(0) > '9') continue;
                String dir = "/proc/" + entry;
                try {
                    if (Os.stat(dir).st_uid != uid) continue;
                    String comm = readFirstLine(new File(dir, "comm"));
                    if (comm == null || !HELPERS.contains(comm)) continue;
                    String exe = Os.readlink(dir + "/exe");
                    if (exe == null || !exe.contains("/libikernel.so")) continue;
                    long ticks = readCpuTicks(new File(dir, "stat"));
                    if (ticks < 0) continue;
                    int pid = Integer.parseInt(entry);
                    Seen next = new Seen();
                    next.name = comm;
                    next.ticks = ticks;
                    Seen prev = seen.get(pid);
                    if (prev != null && prev.name.equals(comm) && prev.ticks == ticks) {
                        next.idleCount = prev.idleCount + 1;
                    }
                    if (next.idleCount >= threshold) {
                        Os.kill(pid, OsConstants.SIGKILL);
                        Log.i(TAG, "reclaimed idle helper: " + comm + " (pid " + pid + ")");
                    } else {
                        current.put(pid, next);
                    }
                } catch (ErrnoException | IOException | RuntimeException ignored) {
                    // Process exited concurrently.
                }
            }
        }
        seen = current;
    }

    private static boolean isGuestInstallBusy(File home) {
        File inbox = new File(home, "root/private/var/mobile/Media/iDroidInbox");
        String[] inFiles = inbox.list();
        if (inFiles != null) {
            for (String name : inFiles) {
                if (!name.startsWith(".")) return true;
            }
        }
        File txDir = new File(home, "root/private/var/mobile/Library/iDroidInstallTransactions");
        File[] txs = txDir.listFiles();
        if (txs != null) {
            for (File tx : txs) {
                if (tx.isDirectory() && !new File(tx, ".done").isFile()) return true;
            }
        }
        return false;
    }

    static String readFirstLine(File f) throws IOException {
        byte[] buf = new byte[128];
        int n;
        try (FileInputStream in = new FileInputStream(f)) {
            n = in.read(buf);
        }
        if (n <= 0) return null;
        int end = 0;
        while (end < n && buf[end] != '\n' && buf[end] != '\r') end++;
        return new String(buf, 0, end, StandardCharsets.UTF_8).trim();
    }

    static long readCpuTicks(File statFile) throws IOException {
        byte[] buf = new byte[512];
        int n;
        try (FileInputStream in = new FileInputStream(statFile)) {
            n = in.read(buf);
        }
        if (n <= 0) return -1;
        String text = new String(buf, 0, n, StandardCharsets.US_ASCII);
        int closeParen = text.lastIndexOf(')');
        if (closeParen < 0 || closeParen + 2 >= text.length()) return -1;
        String[] fields = text.substring(closeParen + 2).trim().split("\\s+");
        // After ") ": [0]=state, ..., [11]=utime (field 14), [12]=stime (field 15)
        if (fields.length <= 12) return -1;
        return Long.parseLong(fields[11]) + Long.parseLong(fields[12]);
    }
}
