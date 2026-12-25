// SPDX-License-Identifier: GPL-3.0-or-later

package dev.ipabox.app;

import android.app.Activity;
import android.content.ClipData;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.PowerManager;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.file.attribute.FileTime;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Date;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Bundles container, GPU host, setup, and logcat diagnostics into a ZIP file.
 */
final class LogShare {
    private static final long LOG_TAIL = 16L << 20, LOGCAT_TAIL = 4L << 20, CRASH_TAIL = 1L << 20;
    private static final int CRASH_REPORTS = 30;
    private static final String[] LOGS = {
        "ikernel.log", "ikernel.log.prev", "gpu-host.log", "gpu-host.log.prev",
        "gpu-probe.log", "fwprep.log", "fwprep-job.log",
        "fwprep-registry.log", "fwprep-camera.log", "fwprep-locale.log",
        "store.log", "store-fetch.log", "store-names.log",
    };
    private static final String[] SETTINGS = {"ikernel.args", "ikernel.run", "gpu-host.args", "gpu-driver"};
    private static final String[] CRASH_DIRS = {
        "root/private/var/mobile/Library/Logs/CrashReporter", "root/private/var/root/Library/Logs/CrashReporter",
    };

    private LogShare() { }

    static File collect(Context c) throws IOException {
        return archive(LogProvider.dir(c), out -> {
            File home = Kernel.home(c);
            text(out, "device.txt", "Collected " + new Date() + "\n\n" + SettingsActivity.device(c)
                    + ThermalSnapshot.describe(new File("/sys"), thermalStatus(c)) + "\n"
                    + "- Saved IPv4 default route: " + NetworkSummary.ipv4(new File(home, "network-v4"))
                    + "\n- GPU driver: " + GpuHost.driverSummary(c, home)
                    + ExitReport.archiveDetail(c, ExitReport.guestSystem(c))
                    + "\n\n" + listing(home));
            for (String name : LOGS) tail(out, name, new File(home, name), LOG_TAIL);
            for (String name : SETTINGS) tail(out, name, new File(home, name), LOG_TAIL);
            tail(out, "ipabox-daemon.log", new File(home, "root/private/var/mobile/Media/IpaBoxControl/.daemon.log"), CRASH_TAIL);
            tail(out, "ipa-register.log", new File(home, "root/private/var/tmp/ipa-register.log"), 64 << 10);
            tail(out, "ipa-board.log", new File(home, "root/private/var/tmp/ipa-board.log"), 128 << 10);
            tail(out, "last-launch.txt", new File(home, "root/private/var/mobile/Media/IpaBoxControl/.last-launch"), 4096);
            tail(out, "foreground.txt", new File(home, "root/private/var/mobile/Media/IpaBoxControl/.foreground"), 4096);
            logcat(out);
            for (String d : CRASH_DIRS) crashReports(out, new File(home, d));
        });
    }

    private static int thermalStatus(Context c) {
        if (Build.VERSION.SDK_INT >= 29) {
            try {
                PowerManager power = c.getSystemService(PowerManager.class);
                if (power != null) return power.getCurrentThermalStatus();
            } catch (RuntimeException ignored) {
                // Failure of the thermal service must not prevent sharing the logs.
            }
        }
        return -1;
    }

    interface Contents {
        void write(ZipOutputStream out) throws IOException;
    }

    private static File lastArchive;  // break ties on filesystems with coarse modification times

    // A recipient may still be opening the previous URI. Serialize collectors across
    // activity recreations, never reuse a name and rotate only after a successful close.
    static synchronized File archive(File dir, Contents contents) throws IOException {
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("no " + dir);
        String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(new Date());
        File zip = File.createTempFile("ipabox-logs-" + stamp + "-", ".zip", dir);
        try (ZipOutputStream out = new ZipOutputStream(new FileOutputStream(zip))) {
            contents.write(out);
        } catch (IOException | RuntimeException e) {
            zip.delete();
            throw e;
        }
        File previous = null;
        File[] files = dir.listFiles();
        if (files != null) for (File f : files) {
            String name = f.getName();
            if (f.equals(zip) || !name.startsWith("ipabox-logs-") || !name.endsWith(".zip")) continue;
            if (previous == null || f.equals(lastArchive)
                    || (!previous.equals(lastArchive) && f.lastModified() > previous.lastModified())) {
                if (previous != null) previous.delete();
                previous = f;
            } else {
                f.delete();
            }
        }
        lastArchive = zip;
        return zip;
    }

    static void share(Activity a, File zip) {
        Uri uri = LogProvider.uri(zip);
        Intent send = new Intent(Intent.ACTION_SEND)
                .setType("application/zip")
                .putExtra(Intent.EXTRA_STREAM, uri)
                .putExtra(Intent.EXTRA_SUBJECT, zip.getName())
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        send.setClipData(ClipData.newRawUri(zip.getName(), uri));
        Intent chooser = Intent.createChooser(send, a.getString(R.string.settings_logs));
        chooser.putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS,
                new ComponentName[] {new ComponentName(a, InstallActivity.class)});
        a.startActivity(chooser);
    }

    static void shareSummary(Activity a, String text) {
        Intent send = new Intent(Intent.ACTION_SEND)
                .setType("text/plain")
                .putExtra(Intent.EXTRA_TEXT, text);
        Intent chooser = Intent.createChooser(send, a.getString(R.string.exit_share));
        chooser.putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS,
                new ComponentName[] {new ComponentName(a, InstallActivity.class)});
        a.startActivity(chooser);
    }

    private static String listing(File home) {
        StringBuilder s = new StringBuilder("files/:\n");
        File[] files = home.listFiles();
        if (files == null) return s.append("  (cannot list)\n").toString();
        Arrays.sort(files);
        SimpleDateFormat time = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT);
        for (File f : files)
            s.append("  ").append(f.getName()).append(f.isDirectory() ? "/"
                    : "  " + f.length() + " bytes  " + time.format(new Date(f.lastModified()))).append('\n');
        return s.toString();
    }

    private static void text(ZipOutputStream out, String name, String text) throws IOException {
        out.putNextEntry(new ZipEntry(name));
        out.write(text.getBytes("UTF-8"));
        out.closeEntry();
    }

    // A new boot may already have replaced the path. Date the file we actually opened.
    private static long modified(RandomAccessFile file, File fallback) {
        try {
            return android.system.Os.fstat(file.getFD()).st_mtime * 1000L;
        } catch (android.system.ErrnoException | IOException ignored) {
            return 0;
        } catch (RuntimeException ignored) {
            return fallback != null ? fallback.lastModified() : 0;
        }
    }

    /** Keeps the last bytes of a log, in whole lines, under another name. */
    static void keepTail(File home, String log, String as, int bytes) {
        File previous = new File(home, as);
        File src = new File(home, log);
        File tmp = null;
        try (RandomAccessFile in = new RandomAccessFile(src, "r")) {
            long time = modified(in, src);
            long end = in.length();
            long start = Math.max(0, end - bytes);
            in.seek(start == 0 ? 0 : start - 1);
            int preceding = start == 0 ? '\n' : in.read();
            byte[] data = new byte[(int) (end - start)];
            in.readFully(data);
            int at = 0;
            if (preceding != '\n') {
                while (at < data.length && data[at] != '\n') at++;
                at++;
            }
            if (at >= data.length) {
                previous.delete();
                return;
            }
            tmp = File.createTempFile(as + ".", ".tmp", home);
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(data, at, data.length - at);
            }
            // Copying the tail on restart should not date the old failure to this boot.
            if (time > 0) tmp.setLastModified(time);
            if (!tmp.renameTo(previous)) tmp.delete();
            tmp = null;
        } catch (IOException e) {
            if (tmp != null) tmp.delete();
            previous.delete();
        }
    }

    private static void tail(ZipOutputStream out, String name, File f, long max) throws IOException {
        if (!f.isFile()) return;
        try (RandomAccessFile r = new RandomAccessFile(f, "r")) {
            long len = r.length(), from = Math.max(0, len - max);
            ZipEntry entry = new ZipEntry(name);
            long time = modified(r, f);
            if (time > 0) entry.setLastModifiedTime(FileTime.fromMillis(time));
            out.putNextEntry(entry);
            if (from > 0) out.write(("[the first " + from + " of " + len + " bytes are left out]\n").getBytes("UTF-8"));
            // A boot can truncate the file and a running guest can keep appending.
            // Stop at EOF or the original end. Include the preceding byte in the scan
            // so a line starting exactly at the limit is kept.
            boolean skip = from > 0;
            long start = skip ? from - 1 : from;
            r.seek(start);
            byte[] buf = new byte[64 << 10];
            for (long left = len - start; left > 0; ) {
                int n = r.read(buf, 0, (int) Math.min(buf.length, left));
                if (n <= 0) break;
                left -= n;
                int i = 0;
                while (skip && i < n) skip = buf[i++] != '\n';
                if (i < n) out.write(buf, i, n - i);
            }
            out.closeEntry();
        } catch (IOException e) {
            out.closeEntry();
        }
    }

    private static void logcat(ZipOutputStream out) throws IOException {
        Process p;
        try {
            p = new ProcessBuilder("logcat", "-d", "-v", "threadtime").redirectErrorStream(true).start();
        } catch (IOException | SecurityException e) {
            text(out, "logcat.txt", "logcat did not start: " + e + "\n");
            return;
        }
        try {
            writeLogcat(out, p.getInputStream(), (int) LOGCAT_TAIL);
        } finally {
            p.destroy();
        }
    }

    static void writeLogcat(ZipOutputStream out, InputStream source, int limit) throws IOException {
        byte[] ring = new byte[limit];
        long total = 0;
        boolean complete = true, startsLine = true;
        try (InputStream in = source) {
            byte[] buf = new byte[64 << 10];
            for (int n; (n = in.read(buf)) > 0; total += n)
                for (int i = 0; i < n; ) {
                    int at = (int) ((total + i) % ring.length), k = Math.min(n - i, ring.length - at);
                    // The last overwritten byte immediately precedes the retained tail.
                    if (total + i >= limit) startsLine = ring[at + k - 1] == '\n';
                    System.arraycopy(buf, i, ring, at, k);
                    i += k;
                }
        } catch (IOException ignored) {
            complete = false;  // Keep the bytes already read and the other files in the ZIP.
        }
        int size = (int) Math.min(total, limit);
        int start = total > limit ? (int) (total % limit) : 0;
        out.putNextEntry(new ZipEntry("logcat.txt"));
        out.write(ring, start, size - start);
        if (start > 0) out.write(ring, 0, start);
        out.closeEntry();

        String range;
        try {
            range = logcatRange(ring, start, size, startsLine);
        } catch (RuntimeException ignored) {
            range = "unavailable"; // Optional diagnostics must never cost the raw log.
        }
        text(out, "logcat-coverage.txt", "Bytes omitted by IpaBox: " + (total - size)
                + "\nRead completed: " + complete + "\nFirst and last threadtime (device local): " + range
                + "\nAndroid may already have discarded earlier entries.\n");
    }

    // Only inspect fixed-width threadtime prefixes of complete lines. Never decode the log body.
    private static String logcatRange(byte[] ring, int start, int size, boolean startsLine) {
        String mask = "##-## ##:##:##.### ";
        byte[] stamp = new byte[mask.length()];
        byte[] first = null, last = new byte[mask.length() - 1];
        int length = startsLine ? 0 : -1;
        int at = start;
        for (int i = 0; i < size; i++) {
            byte b = ring[at++];
            if (at == ring.length) at = 0;
            if (b == '\n') {
                if (length == stamp.length) {
                    System.arraycopy(stamp, 0, last, 0, last.length);
                    if (first == null) first = last.clone();
                }
                length = 0;
            } else if (length >= 0 && length < stamp.length) {
                char expected = mask.charAt(length);
                if (expected == '#' ? b >= '0' && b <= '9' : b == expected) stamp[length++] = b;
                else length = -1;
            }
        }
        if (first == null) return "unavailable";
        return new String(first, java.nio.charset.StandardCharsets.US_ASCII) + " to "
                + new String(last, java.nio.charset.StandardCharsets.US_ASCII);
    }

    private static void crashReports(ZipOutputStream out, File dir) throws IOException {
        File[] files = dir.listFiles(File::isFile);
        if (files == null || files.length == 0) return;
        Arrays.sort(files, (x, y) -> Long.compare(y.lastModified(), x.lastModified()));
        String prefix = "crash/" + dir.getParentFile().getParentFile().getParentFile().getName() + "/";
        for (int i = 0; i < Math.min(files.length, CRASH_REPORTS); i++)
            tail(out, prefix + files[i].getName(), files[i], CRASH_TAIL);
    }
}
