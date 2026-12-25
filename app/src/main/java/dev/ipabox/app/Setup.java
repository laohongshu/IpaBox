// SPDX-License-Identifier: GPL-3.0-or-later

package dev.ipabox.app;

import android.app.ActivityManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Environment;
import android.os.PowerManager;
import android.os.StatFs;
import android.provider.Settings;
import android.system.ErrnoException;
import android.system.Os;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Device, kernel, child-process limit, and firmware readiness checks for IpaBox.
 */
final class Setup {
    private static final String PREFS = "setup";
    private static final String DONE = "done", PHANTOM_ADB = "phantom-adb", SAVED_STEP = "saved_step";

    static final long MEMORY_RECOMMENDED = 7L << 30;
    private static final String[] CPU_REQUIRED = {"atomics"};
    private static final String[] CPU_EMULATED = {"lrcpc", "jscvt", "paca", "pacg", "sha3"};

    private Setup() { }

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static String doneKey(Context c) {
        return DONE + ContainerDevice.current(c).prefsSuffix();
    }

    private static String stepKey(Context c) {
        return SAVED_STEP + ContainerDevice.current(c).prefsSuffix();
    }

    static boolean needed(Context c) {
        if (!Kernel.hasFirmware(c)) return true;
        if (new File(Kernel.home(c), "setup-by-script").exists()) return false;
        return !prefs(c).getBoolean(doneKey(c), false) || phantom(c) == Phantom.ON;
    }

    static void markDone(Context c) {
        prefs(c).edit().putBoolean(doneKey(c), true).remove(stepKey(c)).apply();
    }

    static String savedStep(Context c) {
        return prefs(c).getString(stepKey(c), null);
    }

    static void saveStep(Context c, String step) {
        prefs(c).edit().putString(stepKey(c), step).apply();
    }

    static void clearSavedStep(Context c) {
        prefs(c).edit().remove(stepKey(c)).apply();
    }

    static void clearDone(Context c) {
        prefs(c).edit().remove(doneKey(c)).remove(stepKey(c)).apply();
    }

    /**
     * Picks the setup wizard's starting step so an installed runtime blocked only by
     * Android's phantom-process limit always lands on BACKGROUND instead of looping
     * through FIRMWARE -> FIRST_BOOT when leftover firmware files remain on disk.
     */
    static String resolveInitialStepName(
            String fromBundle,
            boolean downloadOrInstallRunning,
            boolean hasFirmware,
            Phantom phantom,
            boolean hasDownloadedFiles,
            String persisted) {
        if (fromBundle != null) return fromBundle;
        if (downloadOrInstallRunning) return "FIRMWARE";
        if (hasFirmware && phantom == Phantom.ON) return "BACKGROUND";
        if (!hasFirmware && hasDownloadedFiles) return "FIRMWARE";
        return persisted != null ? persisted : "WELCOME";
    }

    static boolean firstBoot(Context c) {
        File home = Kernel.home(c);
        if (new File(home, "first-boot-done").exists()) return false;
        if (new File(home, "root/private/var/mobile/Library/SpringBoard/IconState.plist").exists()) return false;
        if ((FastAppMode.isConfigured(c) || LazyStore.isStreamedRoot(c)) && HomeReady.isReady(c)) {
            markFirstBootDone(c);
            return false;
        }
        return true;
    }

    static void markFirstBootDone(Context c) {
        try {
            new File(Kernel.home(c), "first-boot-done").createNewFile();
        } catch (IOException ignored) { }
    }

    static final class CpuCheck {
        final String missingRequired;
        final String emulated;
        final Boolean pauth;

        CpuCheck(String missingRequired, String emulated, Boolean pauth) {
            this.missingRequired = missingRequired;
            this.emulated = emulated;
            this.pauth = pauth;
        }
    }

    static CpuCheck checkCpu() {
        boolean arm64 = false;
        for (String abi : Build.SUPPORTED_64_BIT_ABIS) arm64 |= abi.equals("arm64-v8a");
        if (!arm64) return new CpuCheck("", null, true);
        List<String> have = new ArrayList<>();
        try (BufferedReader r = new BufferedReader(new FileReader("/proc/cpuinfo"))) {
            for (String line; (line = r.readLine()) != null; ) {
                if (!line.startsWith("Features")) continue;
                for (String f : line.substring(line.indexOf(':') + 1).trim().split("\\s+")) have.add(f);
                break;
            }
        } catch (IOException e) {
            return new CpuCheck(null, null, null);
        }
        if (have.isEmpty()) return new CpuCheck(null, null, null);
        return new CpuCheck(missingFeatures(have, CPU_REQUIRED), missingFeatures(have, CPU_EMULATED),
                have.contains("paca"));
    }

    private static String missingFeatures(List<String> have, String[] features) {
        StringBuilder missing = new StringBuilder();
        for (String f : features)
            if (!have.contains(f)) missing.append(missing.length() > 0 ? ", " : "").append(f);
        return missing.length() > 0 ? missing.toString() : null;
    }

    static String kernelRelease() {
        return Os.uname().release;
    }

    /**
     * Without PAuth, 4.19 has MAP_FIXED_NOREPLACE and ikernel can run without pidfds.
     * Otherwise the kernel needs PAC key control. When CPU features are unknown, use
     * the upstream version as the fallback if the probe fails.
     */
    static String kernelMinVersion(Boolean pauth) {
        return Boolean.FALSE.equals(pauth) ? "4.19" : "5.13";
    }

    static boolean kernelOk(Boolean pauth) {
        if (Boolean.FALSE.equals(pauth)) return kernelVersionOk(kernelRelease(), 4, 19);
        // 5.13+, or a kernel with the prctl backported (Android 5.10 GKI). No key is
        // selected, so this process's key state does not change.
        try {
            Os.prctl(60 /* PR_PAC_SET_ENABLED_KEYS */, 0, 0, 0, 0);
            return true;
        } catch (ErrnoException e) {
            return pauth == null && kernelVersionOk(kernelRelease(), 5, 13);
        }
    }

    static boolean kernelVersionOk(String release, int minMajor, int minMinor) {
        String[] v = release.split("[.-]");
        try {
            int major = Integer.parseInt(v[0]), minor = Integer.parseInt(v[1]);
            return major > minMajor || (major == minMajor && minor >= minMinor);
        } catch (RuntimeException e) {
            return true;
        }
    }

    static long totalMemory(Context c) {
        ActivityManager.MemoryInfo m = new ActivityManager.MemoryInfo();
        c.getSystemService(ActivityManager.class).getMemoryInfo(m);
        return m.totalMem;
    }

    static long freeStorage(Context c) {
        return new StatFs(Kernel.home(c).getPath()).getAvailableBytes();
    }

    /** Free space on the SD card volume that holds the downloaded firmware. */
    static long freeStorageFirmware(Context c) {
        return new StatFs(Environment.getExternalStorageDirectory().getPath()).getAvailableBytes();
    }

    /** Writing to /sdcard/ipabox needs all-files access on Android 11+. */
    static boolean allFilesAccessGranted(Context c) {
        return Build.VERSION.SDK_INT < 30 || Environment.isExternalStorageManager();
    }

    static long storageNeededTotal(Context c) {
        return ContainerDevice.current(c).storageNeeded;
    }

    static long storageNeededLocal(Context c) {
        return ContainerDevice.current(c).storageNeededLocal();
    }

    static long storageNeeded(Context c) {
        long total = FirmwareDownload.total(c);
        long have = Math.max(0L, Math.min(FirmwareDownload.have(c), total));
        return storageNeededTotal(c) - have;
    }

    static boolean storageOk(Context c) {
        return storageOk(c, storageNeeded(c));
    }

    static boolean storageOkLocal(Context c) {
        return storageOk(c, storageNeededLocal(c));
    }

    static boolean storageOkStreamed(Context c) {
        return StreamedFirmwareService.isAvailable(c) && StreamedFirmwareService.isStorageOk(c);
    }

    private static boolean storageOk(Context c, long needed) {
        return Kernel.hasFirmware(c) || freeStorage(c) >= needed
                || new File(Kernel.home(c), "setup-ignore-space").exists();
    }

    enum Phantom { NONE, OFF, ADB, ON }

    static boolean phantomComputerOnly(int sdkInt) {
        return sdkInt >= 31 && sdkInt < 33;
    }

    static Phantom phantom(Context c) {
        if (Build.VERSION.SDK_INT < 31) return Phantom.NONE;
        final String flag = "settings_enable_monitor_phantom_procs";
        String v = null;
        try {
            v = Settings.Global.getString(c.getContentResolver(), flag);
        } catch (RuntimeException ignored) { }
        if (v == null || v.isEmpty()) v = property("persist.sys.fflag.override." + flag);
        if (!flagOn(v)) return Phantom.OFF;
        return phantomComputerOnly(Build.VERSION.SDK_INT) && prefs(c).getBoolean(PHANTOM_ADB, false)
                ? Phantom.ADB : Phantom.ON;
    }

    private static boolean flagOn(String v) {
        return v == null || v.isEmpty() || !("false".equalsIgnoreCase(v) || "0".equals(v));
    }

    static void phantomLiftedWithAdb(Context c) {
        prefs(c).edit().putBoolean(PHANTOM_ADB, true).apply();
    }

    /** Clears the unverified ADB confirmation after a suspected phantom-process kill. */
    static void clearPhantomAdb(Context c) {
        if (prefs(c).getBoolean(PHANTOM_ADB, false))
            prefs(c).edit().remove(PHANTOM_ADB).apply();
    }

    /** Short English summary of the child-process limit state for device.txt and exit logs. */
    static String phantomSummary(Context c) {
        return phantomSummary(phantom(c));
    }

    static String phantomSummary(Phantom p) {
        switch (p) {
            case NONE: return "not needed";
            case OFF: return "lifted (monitor off)";
            case ADB: return "ADB confirmed (monitor on)";
            default: return "monitor on";
        }
    }

    static final String PHANTOM_ADB_COMMANDS =
            "adb shell device_config set_sync_disabled_for_tests persistent\n"
            + "adb shell device_config put activity_manager max_phantom_processes 2147483647\n"
            + "adb shell settings put global settings_enable_monitor_phantom_procs false";

    static boolean developerOptions(Context c) {
        return Settings.Global.getInt(c.getContentResolver(), Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) != 0;
    }

    static boolean batteryUnrestricted(Context c) {
        return c.getSystemService(PowerManager.class).isIgnoringBatteryOptimizations(c.getPackageName());
    }

    private static String property(String name) {
        try {
            Process p = new ProcessBuilder("/system/bin/getprop", name).redirectErrorStream(true).start();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                String line = r.readLine();
                return line == null ? null : line.trim();
            } finally {
                p.destroy();
            }
        } catch (IOException e) {
            return null;
        }
    }

    static String bytes(long n) {
        if (n >= 1_000_000_000L) return String.format(Locale.ROOT, "%.1f GB", n / 1e9);
        if (n >= 1_000_000L) return String.format(Locale.ROOT, "%.0f MB", n / 1e6);
        return String.format(Locale.ROOT, "%.0f KB", n / 1e3);
    }

    static String duration(Context c, long seconds) {
        if (seconds < 60) return c.getString(R.string.seconds);
        long minutes = (seconds + 59) / 60;
        if (minutes < 60) return c.getString(R.string.minutes, (int) minutes);
        return c.getString(R.string.hours_minutes, (int) (minutes / 60), (int) (minutes % 60));
    }
}
