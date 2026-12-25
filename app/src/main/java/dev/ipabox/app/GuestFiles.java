// SPDX-License-Identifier: GPL-3.0-or-later

package dev.ipabox.app;

import android.content.Context;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Installs guest audio HAL, daemon/installer binary, launchd job entry, and shallow 8-bit
 * framebuffer preference into the container root at boot.
 */
final class GuestFiles {
    private static final String TAG = "IpaBox";
    private static final String STAMP_FILE = "guest-files.stamp";

    private GuestFiles() { }

    @SuppressWarnings("deprecation")
    static String installStamp(Context c) {
        String lite = ContainerSettings.isLiteModeEnabled(c) ? "1" : "0";
        String single = FastAppMode.isConfigured(c) ? "1" : "0";
        String back = ContainerSettings.isBackBridgeEnabled(c) ? "1" : "0";
        String mic = MicLink.desired(c) ? "1" : "0";
        String sileo = ContainerSettings.isSileoEnabled(c) ? "1" : "0";
        String carplay = (ContainerDevice.current(c).isPhone()
                && (CarPlay.enabled(c) || ContainerSettings.isCarPlayEnabled(c))) ? "1" : "0";
        String extra = " lite=" + lite + " single=" + single + " back=" + back
                + " mic=" + mic + " sileo=" + sileo + " carplay=" + carplay;
        try {
            android.content.pm.PackageInfo info = c.getPackageManager().getPackageInfo(c.getPackageName(), 0);
            long ver = android.os.Build.VERSION.SDK_INT >= 28 ? info.getLongVersionCode() : info.versionCode;
            return info.lastUpdateTime + " " + ver + " " + android.os.Build.FINGERPRINT + extra;
        } catch (Exception e) {
            return android.os.Build.FINGERPRINT + extra;
        }
    }

    private static boolean isUpToDate(Context c, File root) {
        File stamp = new File(Kernel.home(c), STAMP_FILE);
        if (!stamp.isFile()) return false;
        try {
            String saved = new String(readAll(stamp), StandardCharsets.UTF_8).trim();
            if (!installStamp(c).equals(saved)) return false;
        } catch (IOException e) {
            return false;
        }
        return new File(root, "Library/Audio/Plug-Ins/HAL/iDroidAudio.driver/iDroidAudio").isFile()
                && new File(root, "usr/libexec/idroid-installd").isFile()
                && new File(root, "usr/libexec/ipa-register.dylib").isFile()
                && new File(root, "usr/libexec/ipabox-flutter.dylib").isFile()
                && new File(root, "usr/libexec/ipabox-back.dylib").isFile()
                && (!ContainerDevice.current(c).isPhone()
                        || new File(root, "System/Library/CoreServices/IPABoard.app/ipa-board").isFile())
                && (!ContainerBridge.hasDirectLaunchDaemon(c)
                        || new File(root, "usr/libexec/ipabox-daemon").isFile())
                && new File(root, "usr/libexec/idroid-dns").isFile()
                && new File(root, "private/var/Managed Preferences/mobile/.GlobalPreferences.plist").isFile()
                && (!CarPlay.enabled(c)
                        || new File(root, "System/Library/VideoEncoders/H264H7.videoencoder").isFile());
    }

    private static void writeStamp(File stampFile, String value) {
        try {
            File fresh = new File(stampFile.getPath() + ".new");
            try (OutputStream out = new FileOutputStream(fresh)) {
                out.write((value + "\n").getBytes(StandardCharsets.UTF_8));
            }
            fresh.renameTo(stampFile);
        } catch (IOException ignored) { }
    }

    static void install(Context c, File root) {
        install(c, root, true, false);
    }

    static void install(Context c, File root, boolean allowCamera) {
        install(c, root, allowCamera, false);
    }

    static void install(Context c, File root, boolean allowCamera, boolean enableSileo) {
        LazyStore.start(c, root);
        timeZone(root);
        FastAppMode.syncBackBridgeMarker(c, root);
        boolean cameraEnabled = allowCamera && ContainerSettings.isCameraEnabled(c);
        if (isUpToDate(c, root)) {
            if (cameraEnabled && !new File(root, "System/Library/MediaCapture/ISP.mediacapture").isFile()) {
                camera(c, root);
            }
            FastAppMode.syncBeforeFwprepJob(c, root, !allowCamera);
            prepareSileo(c, root, enableSileo);
            boolean jobsReady = daemonJobs(c, root, enableSileo && SileoBootstrap.isInstalled(root));
            if (!jobsReady && CarPlay.enabled(c)) {
                Log.w(TAG, "CarPlay disabled for this boot: the guest services could not be prepared");
                CarPlay.stop();
            }
            return;
        }
        MicLink.prepare(c, Kernel.home(c));
        copy(c, "assets/audio/iDroidAudio.driver/", new File(root, "Library/Audio/Plug-Ins/HAL/iDroidAudio.driver"));
        installDaemons(c, root);
        if (ContainerDevice.current(c).isPhone()) {
            copy(c, "assets/board/IPABoard.app/", new File(root, "System/Library/CoreServices/IPABoard.app"));
        }
        FastAppMode.syncBeforeFwprepJob(c, root, !allowCamera);
        // The HEVC (screen mirroring) and ftvc (mirroring, CarPlay) encoders in H264H7.videoencoder.
        // The cache patch mirroring needs is the phone's (tools/fwprep/cache.go).
        int videoEncoders = ContainerDevice.current(c).isPhone()
                ? copy(c, "assets/airplay/", new File(root, "System/Library/VideoEncoders")) : 0;
        if (CarPlay.enabled(c) && videoEncoders == 0) {
            Log.w(TAG, "CarPlay disabled for this boot: the display encoder could not be installed");
            CarPlay.stop();
        }
        shallowFramebuffer(root);
        registry(c, root);
        if (cameraEnabled) {
            camera(c, root);
        }
        prepareSileo(c, root, enableSileo);
        boolean jobsReady = daemonJobs(c, root, enableSileo && SileoBootstrap.isInstalled(root));
        if (!jobsReady && CarPlay.enabled(c)) {
            Log.w(TAG, "CarPlay disabled for this boot: the guest services could not be prepared");
            CarPlay.stop();
        }
        writeStamp(new File(Kernel.home(c), STAMP_FILE), installStamp(c));
    }

    private static void prepareSileo(Context c, File root, boolean enableSileo) {
        File downloads = SileoDownload.dir(root.getParentFile());
        try {
            File fwprep = new File(c.getApplicationInfo().nativeLibraryDir, "libfwprep.so");
            SileoBootstrap.installOrRefresh(
                    enableSileo ? SileoDownload.archive(fwprep, downloads) : null,
                    root,
                    enableSileo,
                    GuestFiles::setGuestMode);
            if (SileoBootstrap.isInstalled(root)) SileoDownload.clear(downloads);
        } catch (IOException e) {
            Log.w(TAG, "cannot prepare rootless bootstrap", e);
            if (!SileoBootstrap.isInstalled(root)) SileoDownload.reject(downloads);
        }
    }

    // A transient Camera2 failure leaves the installed ISP usable. Rebuild its profile
    // with the last lens inventory so a microphone setting change still takes effect.
    static ProcessBuilder cameraCommand(File fwprep, File root, File provider, File inventory,
                                        org.json.JSONObject lenses, boolean microphone) throws IOException {
        android.util.AtomicFile file = new android.util.AtomicFile(inventory);
        if (lenses != null && lenses.length() != 0) {
            FileOutputStream out = file.startWrite();
            try {
                out.write(lenses.toString().getBytes(StandardCharsets.UTF_8));
                file.finishWrite(out);
            } catch (IOException e) {
                file.failWrite(out);
                throw e;
            }
        } else if (!new File(root, "System/Library/MediaCapture/ISP.mediacapture").isFile()
                || !inventory.isFile()) {
            return null;
        }
        ProcessBuilder camera = new ProcessBuilder(Pin.wrap(fwprep.getPath(), "camera", root.getPath(),
                provider.getPath(), inventory.getPath()));
        if (microphone) camera.command().add("-microphone");
        return camera;
    }

    private static void camera(Context c, File root) {
        File staging = new File(Kernel.home(c), "camera-provider");
        if (copy(c, "assets/camera/", staging) == 0) return;
        File fwprep = new File(c.getApplicationInfo().nativeLibraryDir, "libfwprep.so");
        if (!fwprep.exists()) return;
        org.json.JSONObject lenses = null;
        try {
            lenses = CameraLink.capabilities(c);
        } catch (android.hardware.camera2.CameraAccessException | org.json.JSONException | SecurityException e) {
            Log.w(TAG, "Cannot refresh camera inventory", e);
        }
        File inventory = new File(Kernel.home(c), "camera-capabilities.json");
        boolean hasCached = new File(root, "System/Library/MediaCapture/ISP.mediacapture").isFile()
                && inventory.isFile();
        if ((lenses == null || lenses.length() == 0) && !hasCached) {
            Log.w(TAG, "Falling back to virtual camera capabilities");
            try {
                lenses = CameraLink.defaultVirtualCapabilities();
            } catch (org.json.JSONException e) {
                Log.w(TAG, "Cannot build default virtual camera capabilities", e);
                return;
            }
        }
        try {
            ProcessBuilder camera = cameraCommand(fwprep, root,
                    new File(staging, "ISP.mediacapture"), inventory, lenses, MicLink.available(c));
            if (camera == null) return;
            Process p = camera.redirectErrorStream(true)
                    .redirectOutput(new File(Kernel.home(c), "fwprep-camera.log")).start();
            if (!BootWait.exited(p, 30)) {
                p.destroyForcibly();
                Log.w(TAG, "Camera preparation timed out");
            } else if (p.exitValue() != 0) Log.w(TAG, "Camera preparation failed (files/fwprep-camera.log)");
        } catch (IOException e) {
            Log.w(TAG, "Cannot prepare camera", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    static boolean needsDaemonUpdate(Context c, File root) {
        if (isUpToDate(c, root)) return false;
        return true;
    }

    private static void installDaemons(Context c, File root) {
        File libexec = new File(root, "usr/libexec");
        int count = copy(c, "assets/daemons/", libexec);
        if (count == 0) {
            copy(c, "assets/installer/", libexec);
        }
        if (ContainerBridge.hasDirectLaunchDaemon(c)) {
            byte[] bytes = readApkAsset(c, "assets/daemon/ipabox-daemon");
            if (bytes != null) {
                File target = new File(libexec, "ipabox-daemon");
                boolean hadPrevious = target.isFile();
                boolean changed = !hadPrevious || target.length() != bytes.length;
                if (!changed) {
                    try {
                        changed = !Arrays.equals(bytes, readAll(target));
                    } catch (IOException e) {
                        changed = true;
                    }
                }
                if (writeExecutable(target, bytes) && hadPrevious && changed) {
                    ContainerBridge.queuePendingRebuild(c);
                }
            }
        }
    }

    private static boolean writeExecutable(File target, byte[] bytes) {
        try {
            target.getParentFile().mkdirs();
            if (target.exists() && target.length() == bytes.length && Arrays.equals(bytes, readAll(target))) {
                chmod(target, 0755);
                return true;
            }
            File fresh = new File(target.getPath() + ".new");
            try (OutputStream out = new FileOutputStream(fresh)) {
                out.write(bytes);
            }
            chmod(fresh, 0755);
            if (!fresh.renameTo(target)) return false;
            return true;
        } catch (IOException e) {
            Log.w(TAG, "cannot install daemon", e);
            return false;
        }
    }

    private static void shallowFramebuffer(File root) {
        File f = new File(root, "private/var/Managed Preferences/mobile/.GlobalPreferences.plist");
        String key = "CAEnableDeepFramebuffer";
        try {
            if (f.exists() && new String(readAll(f), StandardCharsets.ISO_8859_1).contains(key)) return;
            if (!f.getParentFile().isDirectory() && !f.getParentFile().mkdirs()) throw new IOException("no " + f.getParent());
            String plist = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                    + "<!DOCTYPE plist PUBLIC \"-//Apple//DTD PLIST 1.0//EN\" \"http://www.apple.com/DTDs/PropertyList-1.0.dtd\">\n"
                    + "<plist version=\"1.0\">\n<dict>\n\t<key>" + key + "</key>\n\t<false/>\n</dict>\n</plist>\n";
            File fresh = new File(f.getPath() + ".new");
            try (OutputStream out = new FileOutputStream(fresh)) {
                out.write(plist.getBytes(StandardCharsets.UTF_8));
            }
            fresh.setReadable(true, false);
            if (!fresh.renameTo(f)) throw new IOException("cannot put " + f + " in place");
        } catch (IOException e) {
            Log.w(TAG, "cannot set CAEnableDeepFramebuffer", e);
        }
    }

    private static void timeZone(File root) {
        String zone = java.util.TimeZone.getDefault().getID();
        if (!zone.matches("[A-Za-z0-9_+-]+(/[A-Za-z0-9_+-]+)*")) return;
        if (!new File(root, "usr/share/zoneinfo.default/" + zone).isFile()) {
            Log.w(TAG, "iOS's zone data has no " + zone + ": time zone stays as it is");
            return;
        }
        File link = new File(root, "private/var/db/timezone/localtime");
        String target = "/var/db/timezone/zoneinfo/" + zone;
        try {
            if (target.equals(android.system.Os.readlink(link.getPath()))) return;
        } catch (android.system.ErrnoException ignored) { }
        try {
            File fresh = new File(link.getPath() + ".new");
            fresh.delete();
            link.getParentFile().mkdirs();
            android.system.Os.symlink(target, fresh.getPath());
            android.system.Os.rename(fresh.getPath(), link.getPath());
        } catch (android.system.ErrnoException e) {
            Log.w(TAG, "cannot set iOS's time zone", e);
        }
    }

    private static void registry(Context c, File root) {
        File fwprep = new File(c.getApplicationInfo().nativeLibraryDir, "libfwprep.so");
        if (!fwprep.exists()) return;
        File tree = new File(FirmwareDownload.dir(c), ContainerDevice.current(c).deviceTreeName());
        java.util.List<String> cmd = new java.util.ArrayList<>(
                Arrays.asList(fwprep.getPath(), "registry", "-root", root.getPath()));
        if (tree.exists()) cmd.add(tree.getPath());
        try {
            Pin.wrap(cmd);
            Process p = new ProcessBuilder(cmd)
                    .redirectErrorStream(true)
                    .redirectOutput(new File(root.getParentFile(), "fwprep-registry.log"))
                    .start();
            if (!BootWait.exited(p, 30)) p.destroy();
            else if (p.exitValue() != 0) Log.w(TAG, "fwprep registry failed (files/fwprep-registry.log)");
        } catch (IOException e) {
            Log.w(TAG, "cannot update IOKit registry", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    static String islandFillArg(boolean isPhone, int cutoutStyle) {
        return isPhone && cutoutStyle == ContainerSettings.CUTOUT_ISLAND ? "yes" : "no";
    }

    private static boolean daemonJobs(Context c, File root, boolean packages) {
        if (!new File(root, "System/Library/xpc/launchd.plist").exists()
                && !new File(root, "System/Library/xpc/launchd.plist.orig").exists()) return false;
        try {
            File fwprep = new File(c.getApplicationInfo().nativeLibraryDir, "libfwprep.so");
            if (!fwprep.exists()) {
                Log.w(TAG, "no fwprep in this build: cannot register guest daemons");
                return false;
            }
            java.util.List<String> cmd = new java.util.ArrayList<>(
                    Arrays.asList(fwprep.getPath(), "job", "-root", root.getPath()));
            if (ContainerSettings.isLiteModeEnabled(c) && fwprepJobSupportsLite(fwprep)) {
                cmd.add("-lite");
            }
            if (CarPlay.enabled(c) && fwprepJobSupportsCarPlay(fwprep)) {
                cmd.add("-carplay");
            }
            if (fwprepJobSupportsIslandFill(fwprep)) {
                cmd.add("-island-fill");
                cmd.add(islandFillArg(ContainerDevice.current(c).isPhone(), ContainerSettings.getCutoutStyle(c)));
            }
            if (packages) cmd.add("-packages");
            Pin.wrap(cmd);
            Process p = new ProcessBuilder(cmd)
                    .redirectErrorStream(true)
                    .redirectOutput(new File(root.getParentFile(), "fwprep-job.log"))
                    .start();
            if (!BootWait.exited(p, 30)) p.destroy();
            else if (p.exitValue() == 0) return true;
            else Log.w(TAG, "fwprep job failed (files/fwprep-job.log)");
        } catch (IOException e) {
            Log.w(TAG, "cannot register guest daemons", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return false;
    }

    private static volatile String cachedFwprepKey;
    private static volatile boolean cachedFwprepLite;
    private static volatile boolean cachedFwprepIslandFill;
    private static volatile boolean cachedFwprepCarPlay;

    private static synchronized void probeFwprepJob(File fwprep) {
        String key = fwprep.getPath() + ":" + fwprep.length() + ":" + fwprep.lastModified();
        if (key.equals(cachedFwprepKey)) return;
        boolean lite = false;
        boolean islandFill = false;
        boolean carPlay = false;
        try {
            Process p = new ProcessBuilder(Pin.wrap(fwprep.getPath(), "job", "-h"))
                    .redirectErrorStream(true)
                    .start();
            byte[] out = readAll(p.getInputStream());
            if (!BootWait.exited(p, 5)) p.destroy();
            String help = new String(out, StandardCharsets.UTF_8);
            lite = help.contains("  -lite");
            islandFill = help.contains("  -island-fill");
            carPlay = help.contains("  -carplay");
        } catch (IOException ignored) {
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        cachedFwprepKey = key;
        cachedFwprepLite = lite;
        cachedFwprepIslandFill = islandFill;
        cachedFwprepCarPlay = carPlay;
        if (!lite) Log.w(TAG, "libfwprep.so job lacks -lite; skipping");
    }

    private static boolean fwprepJobSupportsLite(File fwprep) {
        probeFwprepJob(fwprep);
        return cachedFwprepLite;
    }

    private static boolean fwprepJobSupportsIslandFill(File fwprep) {
        probeFwprepJob(fwprep);
        return cachedFwprepIslandFill;
    }

    private static boolean fwprepJobSupportsCarPlay(File fwprep) {
        probeFwprepJob(fwprep);
        return cachedFwprepCarPlay;
    }

    private static byte[] readApkAsset(Context c, String entryName) {
        try (ZipFile apk = new ZipFile(c.getApplicationInfo().sourceDir)) {
            ZipEntry e = apk.getEntry(entryName);
            if (e == null) return null;
            try (InputStream in = apk.getInputStream(e)) {
                return readAll(in);
            }
        } catch (IOException e) {
            return null;
        }
    }

    /**
     * Applies host owner-writable permissions while persisting restrictive guest modes (e.g. 0440
     * read-only configuration files) in user.idroid.mode, matching kernel/darwin.cpp.
     */
    static void setGuestMode(File f, int mode, boolean directory) throws IOException {
        int guestPerms = mode & 07777;
        int hostPerms = (guestPerms & 0777) | (directory ? 0700 : 0600);
        chmod(f, hostPerms);
        try {
            if (guestPerms != hostPerms) {
                byte[] raw = new byte[] {
                    (byte) (guestPerms & 0xff),
                    (byte) ((guestPerms >> 8) & 0xff),
                };
                android.system.Os.setxattr(f.getPath(), "user.idroid.mode", raw, 0);
            } else {
                try {
                    android.system.Os.removexattr(f.getPath(), "user.idroid.mode");
                } catch (android.system.ErrnoException ignored) {
                }
            }
        } catch (android.system.ErrnoException e) {
            throw new IOException("setxattr user.idroid.mode " + Integer.toOctalString(guestPerms) + " " + f, e);
        }
    }

    /** Applies exact POSIX permissions (e.g. 0755 or 0644), propagating errors as IOException. */
    static void chmod(File f, int mode) throws IOException {
        try {
            android.system.Os.chmod(f.getPath(), mode);
        } catch (android.system.ErrnoException e) {
            throw new IOException("chmod " + Integer.toOctalString(mode) + " " + f, e);
        }
    }

    static int copy(Context c, String prefix, File to) {
        try {
            return BundleAssets.install(
                    new File(c.getApplicationInfo().sourceDir), prefix, to, true, GuestFiles::chmod);
        } catch (IOException e) {
            Log.w(TAG, "cannot install " + prefix, e);
            return 0;
        }
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream all = new ByteArrayOutputStream();
        byte[] buf = new byte[65536];
        for (int n; (n = in.read(buf)) > 0; ) all.write(buf, 0, n);
        return all.toByteArray();
    }

    private static byte[] readAll(File f) throws IOException {
        try (InputStream in = new FileInputStream(f)) {
            return readAll(in);
        }
    }
}
