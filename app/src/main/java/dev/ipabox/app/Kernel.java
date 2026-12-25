// SPDX-License-Identifier: GPL-3.0-or-later

package dev.ipabox.app;

import android.content.Context;
import android.os.Build;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.util.Log;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Container process lifecycle manager: boots ikernel + GPU host, tracks running status,
 * and gracefully stops gpu-host via SIGTERM so Vulkan pipeline caches flush to disk.
 */
final class Kernel {
    private static final String TAG = "IpaBox";
    private static final long HOST_EXIT_MS = 3000;
    private static final long PHANTOM_SETTLE_MS = 300;
    static final String DEFAULT_SERIAL = "F2LXJ0NN0D27";
    private static final String DEFAULT_PAD_SERIAL = "F2LXJ0NN0J31";
    static final int MAX_SERIAL_LENGTH = 32;
    private static final String SERIAL_FIRST = "CDFGHJKMNP";
    private static final String SERIAL_CHARS = "0123456789ACDEFGHJKLMNPQRTUVWXYZ";
    private static volatile File lastPanelSocket;
    private static final String AVC_DECODER = "--avc-decoder";
    private static final String HEVC_DECODER = "--hevc-decoder";
    private static final String BOOT_MODE_FILE = ".boot-mode";
    private static Process process;
    private static VideoDecoderLink video;
    private static volatile boolean bootedWithGpu;
    private static volatile boolean bootedInSafeMode;
    private static volatile int generation;
    private static volatile int carPlayBluetoothBoot = -1;
    private static final Object exitLock = new Object();
    private static int analyzedBoot;
    private static int phantomKilledBoot;
    static volatile BootStats stats;

    enum State { NO_FIRMWARE, RUNNING, FAILED }

    private Kernel() { }

    static boolean expectedExit(int code) {
        return code == 0 || code == 143;
    }

    static File home(Context c) {
        return ContainerDevice.current(c).home(c);
    }

    static boolean hasFirmware(Context c) {
        return new File(home(c), "root/sbin/launchd").exists();
    }

    static boolean isRunning() {
        File sock = lastPanelSocket;
        return process != null ? process.isAlive() : (sock != null && panelAnswers(sock));
    }

    static boolean isRunning(Context c) {
        return process != null ? process.isAlive() : panelAnswers(c);
    }

    static boolean isGpuHostRunning() {
        if (GpuHost.isHostAlive()) return true;
        File[] entries = new File("/proc").listFiles();
        if (entries == null) return false;
        int self = android.os.Process.myPid();
        int uid = android.os.Process.myUid();
        for (File e : entries) {
            int pid;
            try {
                pid = Integer.parseInt(e.getName());
            } catch (NumberFormatException x) {
                continue;
            }
            if (pid == self) continue;
            try {
                if (Os.stat(e.getPath()).st_uid != uid) continue;
                String exe = Os.readlink("/proc/" + pid + "/exe");
                if (exe.endsWith("/" + GpuHost.HOST)) return true;
            } catch (ErrnoException ignored) { }
        }
        return false;
    }

    private static void writeBootMode(File home, String mode) {
        if (home == null || mode == null) return;
        try {
            java.nio.file.Files.write(
                    new File(home, BOOT_MODE_FILE).toPath(),
                    (mode + "\n").getBytes(StandardCharsets.UTF_8));
        } catch (IOException ignored) { }
    }

    private static String readBootMode(File home) {
        if (home == null) return null;
        List<String> lines = lines(new File(home, BOOT_MODE_FILE));
        return lines.isEmpty() ? null : lines.get(0);
    }

    private static void clearBootMode(File home) {
        if (home == null) return;
        new File(home, BOOT_MODE_FILE).delete();
    }

    static boolean expectsGpu(boolean hasProcess, boolean safeMode, boolean bootedWithGpu,
                              String persistedMode, boolean gpuSettingOn,
                              boolean hostExists, boolean noGpuFile) {
        if (safeMode) return false;
        if (hasProcess) return bootedWithGpu;
        if ("cpu".equals(persistedMode) || "safe".equals(persistedMode)) return false;
        if ("gpu".equals(persistedMode)) return true;
        return gpuSettingOn && hostExists && !noGpuFile;
    }

    static boolean expectsGpu(Context c) {
        File home = home(c);
        return expectsGpu(
                process != null,
                bootedInSafeMode,
                bootedWithGpu,
                process == null ? readBootMode(home) : null,
                ContainerSettings.isGpuEnabled(c),
                new File(c.getApplicationInfo().nativeLibraryDir, GpuHost.HOST).exists(),
                new File(home, "no-gpu").exists());
    }

    static boolean isHealthy(Context c) {
        if (!isRunning(c)) return false;
        return !expectsGpu(c) || isGpuHostRunning();
    }

    static boolean isRunningWithGpu(Context c) {
        return isRunning(c) && expectsGpu(c);
    }

    static boolean isRunningOnCpu(Context c) {
        return isRunning(c) && !expectsGpu(c);
    }

    static PhoneDisplay phoneDisplay(Context c) {
        if (!ContainerDevice.current(c).isPhone()) return null;
        return phoneDisplay(c, lines(new File(home(c), "ikernel.args")));
    }

    private static PhoneDisplay phoneDisplay(Context c, List<String> extra) {
        if (!ContainerDevice.current(c).isPhone()) return null;
        return PhoneDisplay.configured(c).effective(extra);
    }

    static synchronized State boot(Context c) {
        return boot(c, false);
    }

    static synchronized State safeBoot(Context c) throws IOException {
        if (!hasFirmware(c) || Setup.needed(c)) {
            throw new IOException(c.getString(R.string.settings_safe_mode_setup));
        }
        if (DownloadService.running() || DownloadService.installing()) {
            throw new IOException(c.getString(R.string.settings_shutdown_busy));
        }
        shutdown(c);
        return boot(c, true);
    }

    private static synchronized State boot(Context c, boolean safe) {
        if (!hasFirmware(c)) return State.NO_FIRMWARE;
        ExitReport.finish();
        NetworkLink.start(c, home(c));
        AndroidFolder.start(c);
        WifiLink.start(c);
        boolean daemonUpdateNeeded = GuestFiles.needsDaemonUpdate(c, new File(home(c), "root"));
        if (!safe && !daemonUpdateNeeded && isHealthy(c)) {
            if (video == null) video = VideoDecoderLink.reattach(home(c));
            if (ContainerSettings.isKeepAliveEnabled(c)) ContainerKeepAliveService.start(c);
            return State.RUNNING;
        }
        killAll();
        generation++;
        BootStats boot = new BootStats(android.os.SystemClock.elapsedRealtime(), DisplayLink.frames());
        stats = boot;
        BatteryLink.start(c);
        TorchLink.start(c);
        ContainerDevice device = ContainerDevice.current(c);
        File home = device.home(c);
        home.mkdirs();
        List<String> extra = safe ? java.util.Collections.emptyList() : lines(new File(home, "ikernel.args"));
        boolean carPlay = BootStats.takeCarPlay(extra) || (!safe && ContainerSettings.isCarPlayEnabled(c));
        boolean wirelessIap = BootStats.takeCarPlayBluetooth(extra);
        List<String> program = safe ? java.util.Collections.emptyList() : lines(new File(home, "ikernel.run"));
        List<String> decoders = takeDecoderOptions(extra);
        if (!safe && ContainerSettings.isHwVideoDecodeEnabled(c)) {
            if (!decoders.contains(AVC_DECODER)) decoders.add(AVC_DECODER);
            if (!decoders.contains(HEVC_DECODER)) decoders.add(HEVC_DECODER);
        }
        PhoneDisplay display = null;
        if (device.isPhone()) {
            try {
                display = phoneDisplay(c, extra);
            } catch (IllegalArgumentException e) {
                Log.w(TAG, "invalid --phone-display", e);
            }
            int scale = display == null ? 3 : display.scale;
            int previous = ContainerSettings.getDisplayBootScale(c);
            if (previous != scale) {
                if (PhoneDisplay.refreshScale(new File(home, "root"), previous, scale)) {
                    ContainerSettings.setDisplayBootScale(c, scale);
                } else {
                    Log.w(TAG, "could not refresh MobileGestalt scale");
                }
            }
        }
        SafeModeNotice.forget(c);
        AskDialog.forget(c);
        HomeReady.forget(c);
        OrientationLockSync.forget(c);
        ContainerBridge.clearAllPendingCommands(c);
        ContainerBridge.clearLastLaunchResult(c);
        ContainerBridge.clearForegroundState(c);
        ContainerBridge.clearNowPlayingState(c);
        String ikernel = c.getApplicationInfo().nativeLibraryDir + "/libikernel.so";
        File panelSocket = PanelLink.socketPath(c);
        lastPanelSocket = panelSocket;
        List<String> cmd = new ArrayList<>();
        cmd.add(ikernel);
        cmd.add("--root");
        cmd.add(new File(home, "root").getPath());
        cmd.add("--panel-port");
        cmd.add("0");
        cmd.add("--panel-socket");
        cmd.add(panelSocket.getPath());
        cmd.add("--audio-socket");
        cmd.add(AudioLink.socketPath(c).getPath());
        cmd.add("--battery-socket");
        cmd.add(BatteryLink.socketPath(c).getPath());
        cmd.add("--wifi-socket");
        cmd.add(WifiLink.socketPath(c).getPath());
        File ikernelFile = new File(ikernel);
        if (binaryContainsCString(ikernelFile, "--torch-socket")) {
            cmd.add("--torch-socket");
            cmd.add(TorchLink.socketPath(c).getPath());
        } else {
            Log.w(TAG, "libikernel.so lacks --torch-socket; skipping");
        }
        boolean bluetooth = device.isPhone() && !safe && BluetoothLink.supported(c);
        boolean regularPhone = bluetooth && Build.VERSION.SDK_INT >= 36 && program.isEmpty();
        CarPlay.configure(c, regularPhone && carPlay);
        if (bluetooth) {
            if (binaryContainsCString(ikernelFile, "--bluetooth-socket")) {
                cmd.add("--bluetooth-socket");
                cmd.add(BluetoothLink.path(c).getPath());
            } else {
                Log.w(TAG, "libikernel.so lacks --bluetooth-socket; skipping");
            }
        }
        if (display != null && !PhoneDisplay.overrides(extra)) {
            cmd.add("--phone-display");
            cmd.add(display.spec());
        }
        String deviceModel = ContainerSettings.getDeviceModel(c);
        if (!safe && !device.model.equals(deviceModel)
                && !extra.contains("--device-model")) {
            if (binaryContainsCString(ikernelFile, "--device-model")) {
                cmd.add("--device-model");
                cmd.add(deviceModel);
            } else {
                Log.w(TAG, "libikernel.so lacks --device-model; skipping " + deviceModel);
            }
        }
        String customSerial = safe ? null : serial(c);
        if (customSerial != null && !extra.contains("--serial")) {
            cmd.add("--serial");
            cmd.add(customSerial);
        }
        File root = new File(home, "root");
        boolean sileoSetting = !safe && ContainerSettings.isSileoEnabled(c);
        String defaultSer = defaultSerial(c);
        String bootSerial = safe ? defaultSer : resolveBootSerial(defaultSer, customSerial, extra);
        String bootModel = (safe ? device.model : deviceModel) + "\t3";
        Runnable guestPrep = () -> {
            if (!safe) {
                syncAppliedSerial(home, bootSerial);
                syncAppliedModel(home, bootModel);
            }
            MicLink.prepare(c, home);
            GuestFiles.install(c, root, !safe, sileoSetting);
            Locales.apply(c, root);
        };
        List<String> gpu;
        if (safe) {
            guestPrep.run();
            gpu = java.util.Collections.emptyList();
        } else {
            Thread prepThread = new Thread(guestPrep, "guest-prep");
            prepThread.start();
            Runnable awaitPrep = () -> BootWait.joinUninterruptibly(prepThread);
            try {
                gpu = GpuHost.start(c, home, display, awaitPrep);
            } finally {
                awaitPrep.run();
            }
        }
        boolean displayReady = CarPlay.enabled(c);
        boolean enableIap = regularPhone && (wirelessIap || displayReady);
        if (enableIap) {
            String flag = displayReady ? "--carplay" : "--carplay-bluetooth";
            if (binaryContainsCString(ikernelFile, flag)) {
                cmd.add(flag);
            } else {
                Log.w(TAG, "libikernel.so lacks " + flag + "; skipping");
                enableIap = false;
                if (displayReady) CarPlay.stop();
            }
        }
        boolean sileo = sileoSetting && SileoBootstrap.isInstalled(root);
        boolean tweaks = sileo && ContainerSettings.isTweaksEnabled(c);
        bootedInSafeMode = safe;
        bootedWithGpu = !gpu.isEmpty();
        FastAppMode.recordBootState(!safe && FastAppMode.hasActiveConfigFile(root));
        writeBootMode(home, safe ? "safe" : (bootedWithGpu ? "gpu" : "cpu"));
        cmd.addAll(gpu);
        boolean cpuCompositor = gpu.isEmpty() || gpu.contains("backboardd");
        if (cpuCompositor) {
            cmd.add("--system-env");
            cmd.add("CA_DISABLE_ASYNCHRONOUS=1");
        }
        if (!safe) {
            Locales.reduceTransparency(c, root, cpuCompositor || ContainerSettings.isLiteModeEnabled(c));
        }
        if (sileo && !extra.contains("--sileo")) cmd.add("--sileo");
        if (tweaks && !extra.contains("--tweaks")) cmd.add("--tweaks");
        boolean repair = !safe && IconCache.eligible(true, program, gpu, extra)
                && ContainerSettings.isRebuildIconsRequested(c, device.model);
        if (repair) {
            try {
                File discarded = IconCache.prepare(home, cmd);
                if (discarded != null && !FirmwareInstall.deleteTree(discarded)) {
                    Log.w(TAG, "Cannot remove old icon cache " + discarded);
                }
            } catch (IOException e) {
                Log.w(TAG, "Cannot rebuild icons", e);
                repair = false;
            }
        }
        int beforeExtra = cmd.size();
        cmd.addAll(extra);
        if (program.isEmpty()) cmd.add("/sbin/launchd"); else cmd.addAll(program);
        if (!safe && device.isPhone() && program.isEmpty() && !extra.contains("--panel-socket") && Setup.firstBoot(c)) {
            try {
                if (ContainerDatabase.setAsideIfZero(root.toPath())) {
                    Log.w(TAG, "First boot: saved zero-filled references.sqlite3 as references.sqlite3.zero");
                }
            } catch (IOException | SecurityException | UnsupportedOperationException e) {
                Log.w(TAG, "Cannot check the first boot's container database", e);
            }
        }
        video = VideoDecoderLink.forBoot(home, !decoders.isEmpty());
        if (video != null) cmd.addAll(beforeExtra, decoders);
        try {
            File kernelLog = new File(home, "ikernel.log");
            if (kernelLog.length() > 0) {
                LogShare.keepTail(home, "ikernel.log", "ikernel.log.prev", 2 << 20);
            }
            Pin.wrap(cmd);  // S20: keep ikernel and its guests off the M5 cores (#1961)
            process = new ProcessBuilder(cmd)
                    .directory(home)
                    .redirectErrorStream(true)
                    .redirectOutput(kernelLog)
                    .start();
            if (enableIap) carPlayBluetoothBoot = generation;
            synchronized (boot) {
                boot.launched = android.os.SystemClock.elapsedRealtime();
                boot.child = process;
                boot.gpu = bootedWithGpu;
                boot.serviceGpu = gpu.contains("--gpu-only");
            }
            if (repair && !ContainerSettings.clearRebuildIconsRequested(c, device.model)) {
                Log.w(TAG, "Cannot clear icon rebuild request");
            }
            ExitReport.watch(c, process);
            watchUnexpectedExit(c, process, generation);
            Log.i(TAG, "booted: " + ikernel);
            MediaBridge.start(c);
            TorchLink.poke();
            if (ContainerSettings.isKeepAliveEnabled(c)) ContainerKeepAliveService.start(c);
            return State.RUNNING;
        } catch (IOException e) {
            synchronized (boot) {
                boot.failed = true;
            }
            ExitReport.save(c, 0, 0, 0);
            closeVideo();
            Log.e(TAG, "cannot start ikernel", e);
            return State.FAILED;
        }
    }

    private static List<String> takeDecoderOptions(List<String> args) {
        List<String> requested = new ArrayList<>();
        for (int i = 0; i < args.size() && args.get(i).startsWith("-"); ) {
            if (BootStats.decoderFlag(args.get(i))) {
                String flag = args.remove(i);
                if (AVC_DECODER.equals(flag) || HEVC_DECODER.equals(flag)) requested.add(flag);
            } else {
                int width = BootStats.optionWidth(args.get(i));
                i += width;
            }
        }
        return requested;
    }

    private static void closeVideo() {
        if (video != null) {
            video.close();
            video = null;
        }
    }

    static synchronized int generation() {
        return generation;
    }

    static boolean carPlayBluetooth() {
        return carPlayBluetoothBoot == generation && started() && !ended();
    }

    static void end(int boot) {
        synchronized (Kernel.class) {
            if (boot != generation) return;
        }
        shutdown();
    }

    static boolean started() {
        return process != null;
    }

    static boolean ended() {
        return process != null && !process.isAlive();
    }

    private static void watchUnexpectedExit(Context c, Process p, int boot) {
        Context app = c.getApplicationContext();
        Thread t = new Thread(() -> {
            boolean phantom = false;
            try {
                try {
                    p.waitFor();
                } catch (InterruptedException e) {
                    return;
                }
                int status;
                synchronized (Kernel.class) {
                    if (process != p || generation != boot) return;
                    status = p.exitValue();
                }
                if (!expectedExit(status)) {
                    phantom = inspectUnexpectedExit(app, p, boot, status);
                }
            } finally {
                synchronized (exitLock) {
                    if (phantom) phantomKilledBoot = boot;
                    if (analyzedBoot < boot) analyzedBoot = boot;
                    exitLock.notifyAll();
                }
            }
        }, "ikernel-phantom");
        t.setDaemon(true);
        t.start();
    }

    /**
     * Waits briefly for {@link #watchUnexpectedExit} to finish checking whether `boot` was stopped
     * by Android's phantom process limit. Returns true if it was.
     */
    static boolean awaitPhantomKill(int boot, long timeoutMs) {
        long deadline = android.os.SystemClock.uptimeMillis() + timeoutMs;
        synchronized (exitLock) {
            while (analyzedBoot < boot) {
                synchronized (Kernel.class) {
                    if (boot != generation) break;
                }
                long left = deadline - android.os.SystemClock.uptimeMillis();
                if (left <= 0) break;
                try {
                    exitLock.wait(left);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            return phantomKilledBoot == boot;
        }
    }

    private static boolean stillOwnsBoot(Process p, int boot) {
        synchronized (Kernel.class) {
            return process == p && generation == boot;
        }
    }

    private static boolean inspectUnexpectedExit(Context c, Process p, int boot, int status) {
        if (Build.VERSION.SDK_INT >= 31 && status == ExitSummary.SIGKILL_STATUS) {
            // PhantomProcessList trims excess child processes one by one; let the pass finish
            // before counting survivors so a fast wake-up does not read the pre-trim total.
            android.os.SystemClock.sleep(PHANTOM_SETTLE_MS);
            if (!stillOwnsBoot(p, boot)) return false;
            int surviving = countOwnProcesses();
            String why = why(c);
            Setup.Phantom limit = Setup.phantom(c);
            boolean monitorEnabled = limit == Setup.Phantom.ON || limit == Setup.Phantom.ADB;
            boolean phantom = ExitSummary.likelyPhantomKill(
                    Build.VERSION.SDK_INT, monitorEnabled, status, why, surviving);
            synchronized (Kernel.class) {
                if (process != p || generation != boot) return false;
                if (phantom) Setup.clearPhantomAdb(c);
            }
            Log.w(TAG, "ikernel ended unexpectedly: status=" + status
                    + ", surviving=" + surviving
                    + ", phantom=" + Setup.phantomSummary(limit)
                    + (phantom ? " (suspected Android phantom process limit)" : ""));
            return phantom;
        }
        Log.w(TAG, "ikernel ended unexpectedly: status=" + status);
        return false;
    }

    /** Counts live managed child processes of this app (ikernel and GPU helpers) in /proc. */
    private static int countOwnProcesses() {
        File[] entries = new File("/proc").listFiles();
        if (entries == null) return -1;
        int self = android.os.Process.myPid();
        int uid = android.os.Process.myUid();
        int count = 0;
        for (File e : entries) {
            int pid;
            try {
                pid = Integer.parseInt(e.getName());
            } catch (NumberFormatException x) {
                continue;
            }
            if (pid == self) continue;
            try {
                if (Os.stat(e.getPath()).st_uid != uid) continue;
                String exe = exePath(Os.readlink("/proc/" + pid + "/exe"));
                if (isManagedProgram(exe)) ++count;
            } catch (ErrnoException x) {
                // not ours, or gone
            }
        }
        return count;
    }

    private static boolean isManagedProgram(String exe) {
        if (exe.endsWith("/libikernel.so")) return true;
        for (String program : GpuHost.PROGRAMS)
            if (exe.endsWith("/" + program)) return true;
        return false;
    }

    /** Strips Linux's unlinked-binary suffix so upgraded-APK orphans still match by basename. */
    private static String exePath(String path) {
        final String suffix = " (deleted)";
        return path.endsWith(suffix) ? path.substring(0, path.length() - suffix.length()) : path;
    }

    static String why(Context c) {
        File log = new File(home(c), "ikernel.log");
        final int tail = 64 * 1024;
        try (RandomAccessFile f = new RandomAccessFile(log, "r")) {
            long from = Math.max(0, f.length() - tail);
            f.seek(from);
            byte[] b = new byte[(int) (f.length() - from)];
            f.readFully(b);
            String[] lines = new String(b, StandardCharsets.UTF_8).split("\n");
            for (int i = lines.length - 1; i >= 0; i--) {
                String line = lines[i].trim();
                if (line.isEmpty()) continue;
                if (line.contains("guest breakpoint") || line.contains("exits, status")
                        || line.contains("panic") || line.contains("abort")) {
                    return line.length() > 200 ? line.substring(0, 200) : line;
                }
            }
        } catch (IOException e) {
            Log.w(TAG, "cannot read the end of " + log, e);
        }
        return null;
    }

    static List<String> lines(File f) {
        List<String> args = new ArrayList<>();
        if (!f.exists()) return args;
        try (BufferedReader r = new BufferedReader(new FileReader(f))) {
            for (String line; (line = r.readLine()) != null; )
                if (!line.trim().isEmpty()) args.add(line.trim());
        } catch (IOException e) {
            Log.w(TAG, "cannot read " + f, e);
        }
        return args;
    }

    static synchronized void shutdown() {
        AudioLink.stopLive();
        BluetoothOutput.stopLive();
        ContainerKeepAliveService.stopRunningInstance();
        WifiLink.stop();
        VolumeSync.stop();
        AndroidFolder.stop();
        TorchLink.turnOff();
        ContainerActivity.clearTrackedSessions();
        ExitReport.suppress();
        killAll();
        LazyStore.stop();
        FastAppMode.recordBootState(false);
        process = null;
        bootedWithGpu = false;
        bootedInSafeMode = false;
    }

    static synchronized void shutdown(Context c) {
        shutdown();
        clearBootMode(home(c));
        SafeModeNotice.forget(c);
        AskDialog.forget(c);
        HomeReady.forget(c);
        OrientationLockSync.forget(c);
        ContainerBridge.clearAllPendingCommands(c);
        ContainerBridge.clearLastLaunchResult(c);
        ContainerBridge.clearForegroundState(c);
        ContainerBridge.clearNowPlayingState(c);
        MediaBridge.stop(c);
    }

    /** Accepts a delayed package reboot only while its original guest boot still owns it. */
    static synchronized boolean restartIfCurrent(Context c, int expectedGeneration) {
        if (generation != expectedGeneration || !hasFirmware(c)) return false;
        shutdown(c);
        boot(c);
        return true;
    }

    /** Switches the active guest device profile, stopping any running container first. */
    static synchronized void switchDevice(Context c, ContainerDevice target) {
        if (target == null || target == ContainerDevice.current(c)) return;
        shutdown(c);
        ContainerActivity.finishAllTasks();
        ContainerDevice.select(c, target);
        generation++;
    }

    /** Staging directory for deferred/retried deletion of a removed iOS system root. */
    static File trash(Context c) {
        return new File(c.getFilesDir(), "deleting");
    }

    /**
     * Stops the running container and moves installed iOS system directories aside into {@link #trash}
     * so setup sees no firmware immediately; {@link #finishDeleting} then frees the disk space.
     */
    static synchronized boolean deleteSystem(Context c) {
        shutdown(c);
        ContainerActivity.finishAllTasks();
        Setup.clearDone(c);
        File home = home(c), trash = trash(c);
        trash.mkdirs();
        boolean moved = true;
        for (String name : new String[] {
                "root", "root.new", "firmware", "setup-by-script", "first-boot-done",
                "store.source", "store.prefetch", "store.prefetch.done", "store.progress",
                "store.log", "store-fetch.log", "store-names.log", "ios.index.gz",
                "ios.ipsw", "net-install.total", "web.profile"
        }) {
            File f = new File(home, name);
            if (!f.exists()) continue;
            File to = new File(trash, name + "-" + System.nanoTime());
            if (!f.renameTo(to)) {
                Log.w(TAG, "cannot move " + f + " aside");
                moved = false;
            }
        }
        return moved;
    }

    /** Removes anything {@link #deleteSystem} moved aside, including leftovers from an interrupted delete. */
    static boolean finishDeleting(Context c) {
        File trash = trash(c);
        return !trash.exists() || FirmwareInstall.deleteTree(trash);
    }

    private static boolean panelAnswers(Context c) {
        return panelAnswers(PanelLink.socketPath(c));
    }

    private static boolean panelAnswers(File path) {
        if (path == null) return false;
        lastPanelSocket = path;
        if (!path.exists()) return false;
        if (DisplayLink.LOADED) return DisplayLink.listening(path.getPath());
        try {
            HostSocket.connect(path).close();
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private static void killAll() {
        closeVideo();
        AudioLink.stopLive();
        BluetoothOutput.stopLive();
        long began = android.os.SystemClock.uptimeMillis();
        GpuHost.clearHostProcess();
        File[] entries = new File("/proc").listFiles();
        if (entries == null) return;
        int self = android.os.Process.myPid();
        int uid = android.os.Process.myUid();
        int mine = 0;
        List<Integer> hosts = new ArrayList<>();
        for (File e : entries) {
            int pid;
            try {
                pid = Integer.parseInt(e.getName());
            } catch (NumberFormatException x) {
                continue;
            }
            if (pid == self) continue;
            try {
                if (Os.stat(e.getPath()).st_uid != uid) continue;
            } catch (ErrnoException x) {
                continue;
            }
            ++mine;
            try {
                String exe = Os.readlink("/proc/" + pid + "/exe");
                if (exe.endsWith(" (deleted)")) {
                    exe = exe.substring(0, exe.length() - " (deleted)".length());
                }
                if (exe.endsWith("/libikernel.so")) {
                    android.os.Process.killProcess(pid);
                } else if (exe.endsWith("/" + GpuHost.HOST)) {
                    hosts.add(pid);
                } else {
                    for (String program : GpuHost.PROGRAMS)
                        if (exe.endsWith("/" + program)) android.os.Process.killProcess(pid);
                }
            } catch (ErrnoException x) {
                // ignore
            }
        }
        Log.i(TAG, "killAll: " + entries.length + " entries, " + mine + " ours, "
                + (android.os.SystemClock.uptimeMillis() - began) + " ms");
        for (int pid : hosts) {
            try {
                Os.kill(pid, OsConstants.SIGTERM);
            } catch (ErrnoException ignored) { }
        }
        long deadline = android.os.SystemClock.uptimeMillis() + HOST_EXIT_MS;
        for (int pid : hosts) {
            while (new File("/proc/" + pid).exists() && android.os.SystemClock.uptimeMillis() < deadline) {
                try {
                    Thread.sleep(50);
                } catch (InterruptedException x) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            if (new File("/proc/" + pid).exists()) {
                android.os.Process.killProcess(pid);
                long killDeadline = android.os.SystemClock.uptimeMillis() + 500;
                while (new File("/proc/" + pid).exists() && android.os.SystemClock.uptimeMillis() < killDeadline) {
                    try {
                        Thread.sleep(25);
                    } catch (InterruptedException x) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        }
    }

    /** Whether `value` is a valid non-empty ASCII alphanumeric serial number. */
    static boolean isValidSerial(String value) {
        if (value == null || value.isEmpty() || value.length() > MAX_SERIAL_LENGTH) return false;
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            boolean ok = (ch >= '0' && ch <= '9') || (ch >= 'A' && ch <= 'Z') || (ch >= 'a' && ch <= 'z');
            if (!ok) return false;
        }
        return true;
    }

    /** Generates a random 12-character Apple-style uppercase alphanumeric serial number. */
    static String randomSerial() {
        java.security.SecureRandom rng = new java.security.SecureRandom();
        StringBuilder sb = new StringBuilder(12);
        sb.append(SERIAL_FIRST.charAt(rng.nextInt(SERIAL_FIRST.length())));
        for (int i = 1; i < 12; i++) sb.append(SERIAL_CHARS.charAt(rng.nextInt(SERIAL_CHARS.length())));
        return sb.toString();
    }

    private static File serialFile(Context c) {
        return new File(home(c), "serial");
    }

    private static File appliedSerialFile(File home) {
        return new File(home, "serial.applied");
    }

    /** The user-configured serial number for the current device, or null if using the default. */
    static String serial(Context c) {
        List<String> saved = lines(serialFile(c));
        if (saved.isEmpty()) return null;
        String s = saved.get(0).trim().toUpperCase(java.util.Locale.US);
        return isValidSerial(s) ? s : null;
    }

    /** Default serial number for the current device profile. */
    static String defaultSerial(Context c) {
        return ContainerDevice.current(c) == ContainerDevice.PAD ? DEFAULT_PAD_SERIAL : DEFAULT_SERIAL;
    }

    /** The serial number that the guest OS will see on the next boot. */
    static String effectiveSerial(Context c) {
        String s = serial(c);
        return s != null ? s : defaultSerial(c);
    }

    /**
     * Saves (or resets, when blank or equal to the device's default) the current device's serial
     * number, and clears MobileGestalt's on-disk cache so the new value is picked up on next boot.
     */
    static void setSerial(Context c, String value) throws IOException {
        String trimmed = value == null ? "" : value.trim().toUpperCase(java.util.Locale.US);
        File home = home(c);
        File f = new File(home, "serial");
        if (trimmed.isEmpty() || defaultSerial(c).equals(trimmed)) {
            if (f.exists() && !f.delete()) throw new IOException("cannot remove " + f.getName());
        } else {
            if (!isValidSerial(trimmed)) throw new IllegalArgumentException("invalid serial number");
            writeLineAtomic(f, trimmed);
        }
        clearMobileGestaltCache(new File(home, "root"));
        appliedSerialFile(home).delete();
    }

    /**
     * Resolves the serial number ikernel will actually use for this boot, matching kernel/main.cpp's
     * option precedence: the saved setting (or device default), overridden by any `--serial` in
     * ikernel.args (last value wins; an empty value clears the override back to default).
     */
    static String resolveBootSerial(String defaultSerial, String savedSerial, List<String> extra) {
        String effective = savedSerial != null ? savedSerial : defaultSerial;
        for (int i = 0; i < extra.size(); ) {
            String arg = extra.get(i++);
            if (!arg.startsWith("-")) break;
            int width = BootStats.optionWidth(arg);
            if (width == 1) continue;
            if (i + width - 1 > extra.size()) break;
            if (width == 2 && "--serial".equals(arg)) {
                String v = extra.get(i);
                if (v.length() > 63) v = v.substring(0, 63);  // kernel/iokit.cpp g_serial_override[64]
                effective = v.isEmpty() ? defaultSerial : v;
            }
            i += width - 1;
        }
        return effective;
    }

    static void syncAppliedSerial(File home, String want) {
        File stamp = appliedSerialFile(home);
        List<String> prev = lines(stamp);
        if (!prev.isEmpty() && want.equals(prev.get(0))) return;
        clearMobileGestaltCache(new File(home, "root"));
        try {
            writeLineAtomic(stamp, want);
        } catch (IOException e) {
            Log.w(TAG, "cannot record applied serial", e);
        }
    }

    private static File appliedModelFile(File home) {
        return new File(home, "device-model.applied");
    }

    static void syncAppliedModel(File home, String want) {
        File stamp = appliedModelFile(home);
        List<String> prev = lines(stamp);
        if (!prev.isEmpty() && want.equals(prev.get(0))) return;
        clearMobileGestaltCache(new File(home, "root"));
        try {
            writeLineAtomic(stamp, want);
        } catch (IOException e) {
            Log.w(TAG, "cannot record applied device model", e);
        }
    }

    private static void writeLineAtomic(File dst, String line) throws IOException {
        File parent = dst.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs())
            throw new IOException("cannot create " + parent);
        File fresh = new File(dst.getPath() + ".new");
        try (java.io.FileOutputStream out = new java.io.FileOutputStream(fresh)) {
            out.write((line + "\n").getBytes(StandardCharsets.UTF_8));
        }
        if (!fresh.renameTo(dst)) {
            fresh.delete();
            throw new IOException("cannot replace " + dst.getName());
        }
    }

    /**
     * Removes on-disk MobileGestalt caches strictly inside the selected guest root, skipping any
     * symlinked directory component so a guest-controlled link cannot redirect deletion outside.
     */
    static void clearMobileGestaltCache(File root) {
        Path base = root.toPath();
        if (!Files.isDirectory(base, LinkOption.NOFOLLOW_LINKS)) return;
        deleteGuestRegularFile(base, "private", "var", "mobile", "Library", "Caches", "com.apple.MobileGestalt.plist");
        deleteGuestRegularFile(base, "private", "var", "root", "Library", "Caches", "com.apple.MobileGestalt.plist");
        Path sg = walkRealDirs(base, "private", "var", "containers", "Shared", "SystemGroup");
        if (sg == null) return;
        try (DirectoryStream<Path> groups = Files.newDirectoryStream(sg)) {
            for (Path g : groups) {
                if (!Files.isDirectory(g, LinkOption.NOFOLLOW_LINKS)) continue;
                deleteGuestRegularFile(g, "Library", "Caches", "com.apple.MobileGestalt.plist");
            }
        } catch (IOException e) {
            Log.w(TAG, "cannot scan SystemGroup for MobileGestalt cache", e);
        }
    }

    private static Path walkRealDirs(Path base, String... dirs) {
        if (!Files.isDirectory(base, LinkOption.NOFOLLOW_LINKS)) return null;
        Path cur = base;
        for (String d : dirs) {
            cur = cur.resolve(d);
            if (!Files.isDirectory(cur, LinkOption.NOFOLLOW_LINKS)) return null;
        }
        return cur;
    }

    private static void deleteGuestRegularFile(Path base, String... components) {
        if (components.length == 0 || !Files.isDirectory(base, LinkOption.NOFOLLOW_LINKS)) return;
        Path cur = base;
        for (int i = 0; i < components.length - 1; i++) {
            cur = cur.resolve(components[i]);
            if (!Files.isDirectory(cur, LinkOption.NOFOLLOW_LINKS)) return;
        }
        Path target = cur.resolve(components[components.length - 1]);
        if (Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
            try {
                Files.deleteIfExists(target);
            } catch (IOException e) {
                Log.w(TAG, "cannot remove MobileGestalt cache " + target, e);
            }
        }
    }

    private static volatile String cachedBinaryKey;
    private static final java.util.Map<String, Boolean> cachedBinaryFlags = new java.util.HashMap<>();

    private static synchronized boolean binaryContainsCString(File binary, String flag) {
        if (binary == null || !binary.isFile()) return false;
        String key = binary.getPath() + ":" + binary.length() + ":" + binary.lastModified();
        if (!key.equals(cachedBinaryKey)) {
            cachedBinaryFlags.clear();
            cachedBinaryKey = key;
        }
        Boolean hit = cachedBinaryFlags.get(flag);
        if (hit != null) return hit;
        byte[] needle = (flag + "\0").getBytes(StandardCharsets.US_ASCII);
        boolean found = false;
        try (java.io.FileInputStream in = new java.io.FileInputStream(binary)) {
            byte[] buf = new byte[65536];
            int carry = 0;
            int n;
            while ((n = in.read(buf, carry, buf.length - carry)) > 0) {
                int len = carry + n;
                int limit = len - needle.length;
                for (int i = 0; i <= limit; i++) {
                    int j = 0;
                    while (j < needle.length && buf[i + j] == needle[j]) j++;
                    if (j == needle.length) {
                        found = true;
                        break;
                    }
                }
                if (found) break;
                carry = Math.min(needle.length - 1, len);
                System.arraycopy(buf, len - carry, buf, 0, carry);
            }
        } catch (IOException e) {
            Log.w(TAG, "cannot probe binary flags in " + binary, e);
            return false;
        }
        cachedBinaryFlags.put(flag, found);
        return found;
    }
}
