// SPDX-License-Identifier: GPL-3.0-or-later

package dev.ipabox.app;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructPollfd;
import android.util.Log;

import java.io.File;
import java.io.FileDescriptor;
import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.IntConsumer;

/**
 * Bridges Android's back gesture / button into the foreground iOS app before minimizing the
 * container task. Uses ipa-board's /private/var/idroid/{app-open,app-back} FIFOs when Fast
 * Single-App Mode is active, or ipabox-daemon's IpaBoxControl/{.back-ask,.back-ans} FIFOs in
 * full SpringBoard mode.
 */
final class AppBack {
    private static final String TAG = "IpaBox";
    /** The iOS app navigated back one step (keyboard, alert, webview, Flutter, or nav pop). */
    static final int DONE = 'D';
    /** The iOS app wants a synthetic left-edge back swipe (e.g. Compose Multiplatform). */
    static final int SWIPE = 'S';
    /** The iOS app is at its root screen or did not answer. */
    static final int NONE = 'N';

    private static final int WAIT_MS = 1500;
    private static final int MAX_PENDING = 2;

    private static final ExecutorService THREAD =
            Executors.newSingleThreadExecutor(r -> new Thread(r, "ipabox-back"));
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static int pending;

    private AppBack() { }

    static void ask(Context c, IntConsumer answer) {
        if (pending >= MAX_PENDING) return;
        pending++;
        final Context appCtx = c.getApplicationContext();
        THREAD.execute(() -> {
            int res = queryGuest(appCtx);
            MAIN.post(() -> {
                pending--;
                answer.accept(res);
            });
        });
    }

    static boolean signalFifo(File fifo, byte value) {
        FileDescriptor fd = null;
        try {
            fd = Os.open(fifo.getPath(),
                    OsConstants.O_WRONLY | OsConstants.O_NONBLOCK | OsConstants.O_NOFOLLOW, 0);
            if (!OsConstants.S_ISFIFO(Os.fstat(fd).st_mode)) return false;
            return Os.write(fd, new byte[] {value}, 0, 1) == 1;
        } catch (ErrnoException | IOException e) {
            return false;
        } finally {
            if (fd != null) {
                try {
                    Os.close(fd);
                } catch (ErrnoException ignored) { }
            }
        }
    }

    private static int queryGuest(Context c) {
        File home = Kernel.home(c);
        File idroidDir = new File(home, "root/private/var/idroid");
        boolean boardMode = FastAppMode.isBoardBootActive(c);
        File askFifo = boardMode
                ? new File(idroidDir, "app-open")
                : new File(ContainerBridge.controlDir(c), ".back-ask");
        File ansFifo = boardMode
                ? new File(idroidDir, "app-back")
                : new File(ContainerBridge.controlDir(c), ".back-ans");

        int res = queryFifoPair(askFifo, ansFifo);
        if (res == -1 && !boardMode) {
            // Fallback in case ipa-board is running while settings changed before reboot.
            res = queryFifoPair(new File(idroidDir, "app-open"), new File(idroidDir, "app-back"));
        }
        return (res == DONE || res == SWIPE) ? res : NONE;
    }

    private static int queryFifoPair(File askFifo, File ansFifo) {
        FileDescriptor fd = null;
        try {
            fd = Os.open(ansFifo.getPath(),
                    OsConstants.O_RDONLY | OsConstants.O_NONBLOCK | OsConstants.O_NOFOLLOW, 0);
            if (!OsConstants.S_ISFIFO(Os.fstat(fd).st_mode)) return -1;
            // Drain any stale reply bytes before signaling a fresh back request.
            byte[] drain = new byte[16];
            while (true) {
                try {
                    if (Os.read(fd, drain, 0, drain.length) <= 0) break;
                } catch (ErrnoException e) {
                    break;
                }
            }
            if (!signalFifo(askFifo, (byte) 'B')) return -1;
            StructPollfd poll = new StructPollfd();
            poll.fd = fd;
            poll.events = (short) OsConstants.POLLIN;
            long end = SystemClock.elapsedRealtime() + WAIT_MS;
            for (long left = WAIT_MS; left > 0; left = end - SystemClock.elapsedRealtime()) {
                try {
                    if (Os.poll(new StructPollfd[] {poll}, (int) left) == 0) break;
                    byte[] b = new byte[1];
                    return Os.read(fd, b, 0, 1) == 1 && (b[0] == DONE || b[0] == SWIPE)
                            ? b[0] : NONE;
                } catch (ErrnoException e) {
                    if (e.errno != OsConstants.EINTR) throw e;
                }
            }
            return NONE;
        } catch (ErrnoException | IOException e) {
            Log.d(TAG, "back relay unavailable: " + e.getMessage());
            return -1;
        } finally {
            if (fd != null) {
                try {
                    Os.close(fd);
                } catch (ErrnoException ignored) { }
            }
        }
    }
}
