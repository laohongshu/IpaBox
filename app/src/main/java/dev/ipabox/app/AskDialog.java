// SPDX-License-Identifier: GPL-3.0-or-later

package dev.ipabox.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Map;

/**
 * Displays iOS system permission alerts (camera, microphone, photos, location, etc.) captured by
 * ipa-board over com.apple.SBUserNotification (/private/var/idroid/ask-0..7) as native Android
 * dialogs when running in Fast Single-App Mode.
 */
final class AskDialog {
    private static final String TAG = "IpaBox";
    private static final int SLOTS = 8;
    private static final long POLL_MS = 300L;

    private final Activity activity;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final AlertDialog[] dialogs = new AlertDialog[SLOTS];
    private final long[] shownStamp = new long[SLOTS];

    AskDialog(Activity activity) {
        this.activity = activity;
    }

    private static File dir(Context c) {
        return new File(Kernel.home(c), "root/private/var/idroid");
    }

    static void forget(Context c) {
        File d = dir(c);
        for (int i = 0; i < SLOTS; i++) {
            new File(d, "ask-" + i).delete();
            new File(d, "answer-" + i).delete();
        }
    }

    void start() {
        stop();
        main.post(poll);
    }

    void stop() {
        main.removeCallbacks(poll);
        for (int i = 0; i < SLOTS; i++) dismiss(i);
    }

    private final Runnable poll = new Runnable() {
        @Override
        public void run() {
            if (!FastAppMode.isBoardBootActive(activity)) {
                main.postDelayed(this, 1000L);
                return;
            }
            File d = dir(activity);
            for (int i = 0; i < SLOTS; i++) {
                long mtime = new File(d, "ask-" + i).lastModified();
                if (mtime == shownStamp[i]) continue;
                dismiss(i);
                if (mtime != 0L) showSlot(d, i, mtime);
            }
            main.postDelayed(this, POLL_MS);
        }
    };

    private void dismiss(int i) {
        if (dialogs[i] != null) {
            try {
                dialogs[i].dismiss();
            } catch (RuntimeException ignored) { }
        }
        dialogs[i] = null;
        shownStamp[i] = 0L;
    }

    private void showSlot(File d, int i, long mtime) {
        if (activity.isFinishing() || activity.isDestroyed()) return;
        Map<String, String> alert;
        try {
            alert = IpaPayload.read(Files.readAllBytes(new File(d, "ask-" + i).toPath()));
        } catch (IOException e) {
            return;
        }
        shownStamp[i] = mtime;
        if (alert == null) {
            answer(d, i, 3);
            return;
        }
        final int slot = i;
        AlertDialog.Builder b = new AlertDialog.Builder(activity)
                .setTitle(alert.get("AlertHeader"))
                .setMessage(alert.get("AlertMessage"))
                .setCancelable(false);
        String yes = alert.get("DefaultButtonTitle");
        String no = alert.get("AlternateButtonTitle");
        String other = alert.get("OtherButtonTitle");
        if (yes == null && other == null && no == null) {
            yes = activity.getString(android.R.string.ok);
        }
        if (yes != null) b.setPositiveButton(yes, (dlg, w) -> answer(d, slot, 0));
        if (no != null) b.setNegativeButton(no, (dlg, w) -> answer(d, slot, 1));
        if (other != null && yes != null) b.setNeutralButton(other, (dlg, w) -> answer(d, slot, 2));
        else if (other != null) b.setPositiveButton(other, (dlg, w) -> answer(d, slot, 2));
        try {
            dialogs[i] = b.show();
        } catch (RuntimeException e) {
            Log.w(TAG, "cannot show guest alert dialog", e);
        }
    }

    private void answer(File d, int i, int button) {
        dialogs[i] = null;
        try {
            Files.write(new File(d, "answer-" + i).toPath(),
                    Integer.toString(button).getBytes(StandardCharsets.US_ASCII));
        } catch (IOException e) {
            Log.w(TAG, "cannot write guest alert answer", e);
            return;
        }
        AppBack.signalFifo(new File(d, "app-open"), (byte) 'A');
    }
}
