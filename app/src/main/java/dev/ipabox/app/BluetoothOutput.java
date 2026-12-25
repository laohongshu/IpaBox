// SPDX-License-Identifier: GPL-3.0-or-later

package dev.ipabox.app;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.EncryptionStatus;
import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioFocusRequest;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.net.LocalSocket;
import android.os.Build;
import android.os.PowerManager;
import android.os.Process;
import android.os.SystemClock;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructPollfd;

import java.io.FileDescriptor;
import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/** Guest A2DP media output on one connected Android A2DP route (API 37+), surviving backgrounding. */
final class BluetoothOutput implements BluetoothSink.Output, Runnable {
    private static final int BUFFER_MS = 320;
    private static final int START_THRESHOLD_MS = 30;
    private static final long ROUTE_CHECK_INTERVAL_MS = 250L;
    private static final long FOCUS_RETRY_MS = 1000L;
    private static final AudioAttributes MEDIA = new AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build();

    private static BluetoothOutput live;

    private final Context context;
    private final AudioManager audioManager;
    private final BluetoothDevice device;
    private final BluetoothCarPlay.Session car;
    private final LocalSocket socket;
    private final FileDescriptor fd;
    private final int generation;
    private volatile boolean stopped;
    private volatile boolean blurred; // the panel has lost its focus since this link opened
    private AudioTrack track;
    private long nextRouteCheckAtMs;
    private AudioFocusRequest focusRequest;
    private int focusGeneration;
    private boolean focusGranted;
    private boolean focusPending;
    private boolean focusLostForBurst;
    private long nextFocusRetryMs;
    private volatile float focusGain = 1f;
    private float appliedGain = -1f;
    private PowerManager.WakeLock wakeLock;
    private boolean keepAliveHeld;

    BluetoothOutput(Context context, BluetoothDevice device, LocalSocket socket) {
        this(context, device, socket, null);
    }

    BluetoothOutput(Context context, BluetoothDevice device, LocalSocket socket, BluetoothCarPlay.Session car) {
        this.context = context.getApplicationContext();
        this.audioManager = this.context.getSystemService(AudioManager.class);
        this.device = device;
        this.car = car;
        this.socket = socket;
        fd = socket.getFileDescriptor();
        generation = Kernel.generation();
    }

    boolean isCarPlay() {
        return car != null;
    }

    static synchronized void startLive(BluetoothOutput next) {
        BluetoothOutput prev = live;
        if (prev != null && prev != next) {
            live = null;
            prev.stop();
        }
        live = next;
        new Thread(next, "bt-audio").start();
    }

    static synchronized void stopLive() {
        BluetoothOutput prev = live;
        if (prev == null) return;
        live = null;
        prev.stop();
    }

    static synchronized void stopLive(int boot) {
        BluetoothOutput prev = live;
        if (prev == null || prev.generation != boot) return;
        live = null;
        prev.stop();
    }

    private static synchronized void clearLive(BluetoothOutput self) {
        if (live == self) live = null;
    }

    static boolean isActive() {
        synchronized (BluetoothOutput.class) {
            return live != null && !live.stopped;
        }
    }

    static boolean isCarPlayActive() {
        synchronized (BluetoothOutput.class) {
            return live != null && !live.stopped && live.car != null;
        }
    }

    private static boolean matches(AudioDeviceInfo port, BluetoothDevice device) {
        return port != null && port.getType() == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
                && device.getAddress().equalsIgnoreCase(port.getAddress());
    }

    // Before a player exists, getAudioDevicesForAttributes can predict
    // the speaker even with a connected A2DP port. Inspect the actual
    // output ports and reject multiple sinks or redacted addresses.
    private static AudioDeviceInfo port(Context context) {
        AudioManager manager = context.getSystemService(AudioManager.class);
        if (manager == null) return null;
        AudioDeviceInfo result = null;
        for (AudioDeviceInfo info : manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
            if (info.getType() != AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) continue;
            if (result != null) return null;
            result = info;
        }
        return result;
    }

    static BluetoothDevice active(Context context, BluetoothAdapter adapter) {
        AudioDeviceInfo info = port(context);
        if (info == null) return null;
        String address = info.getAddress().toUpperCase(Locale.ROOT);
        if (!BluetoothAdapter.checkBluetoothAddress(address)) return null;
        BluetoothDevice device = adapter.getRemoteDevice(address);
        return keySize(context, device) != 0 ? device : null;
    }

    // A bond by itself is not an audio connection. Do not change the host's
    // active device, connect a profile, or accept an ambiguous media route.
    static int keySize(Context context, BluetoothDevice device) {
        BluetoothAdapter adapter = BluetoothLink.adapter(context);
        if (adapter == null || adapter.getProfileConnectionState(BluetoothProfile.A2DP)
                != BluetoothProfile.STATE_CONNECTED || !matches(port(context), device)
                || device.getBondStatus(BluetoothDevice.TRANSPORT_BREDR) == null) return 0;
        EncryptionStatus status = device.getEncryptionStatus(BluetoothDevice.TRANSPORT_BREDR);
        int bytes = status == null ? 0 : status.getKeySize();
        return bytes >= 7 && bytes <= 16 ? bytes : 0;
    }

    private static void raiseAudioPriority() {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);
        } catch (SecurityException | IllegalArgumentException e) {
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO);
            } catch (SecurityException | IllegalArgumentException ignored) { }
        }
    }

    private synchronized void onFocusChange(int gen, int change) {
        if (stopped || focusRequest == null || gen != focusGeneration) return;
        switch (change) {
            case AudioManager.AUDIOFOCUS_GAIN:
                focusGranted = true;
                focusPending = false;
                focusLostForBurst = false;
                focusGain = 1f;
                break;
            case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK:
                focusGain = focusGranted ? 0.25f : 0f;
                break;
            case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT:
                focusGain = 0f;
                break;
            case AudioManager.AUDIOFOCUS_LOSS:
                focusGranted = false;
                focusPending = false;
                focusLostForBurst = true;
                focusGain = 0f;
                abandonFocusLocked();
                break;
            default:
                break;
        }
    }

    private synchronized void requestFocusLocked() {
        if (audioManager == null) {
            focusGain = 1f;
            return;
        }
        if (focusRequest != null) return;
        final int gen = ++focusGeneration;
        AudioFocusRequest req = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(MEDIA)
                .setOnAudioFocusChangeListener(change -> onFocusChange(gen, change))
                .setWillPauseWhenDucked(true)
                .setAcceptsDelayedFocusGain(true)
                .build();
        focusRequest = req;
        int r;
        try {
            r = audioManager.requestAudioFocus(req);
        } catch (RuntimeException e) {
            r = AudioManager.AUDIOFOCUS_REQUEST_FAILED;
        }
        focusGranted = r == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
        focusPending = r == AudioManager.AUDIOFOCUS_REQUEST_DELAYED;
        if (focusGranted) {
            focusGain = 1f;
            nextFocusRetryMs = 0L;
        } else if (focusPending) {
            focusGain = 0f;
            nextFocusRetryMs = 0L;
        } else {
            abandonFocusLocked();
            focusGain = 0f;
            nextFocusRetryMs = SystemClock.elapsedRealtime() + FOCUS_RETRY_MS;
        }
    }

    private synchronized void retryFocusIfNeededLocked(long nowMs) {
        if (audioManager == null || stopped || track == null) return;
        if (focusRequest != null || focusLostForBurst) return;
        if (nextFocusRetryMs != 0L && nowMs >= nextFocusRetryMs) {
            requestFocusLocked();
        }
    }

    private synchronized void abandonFocusLocked() {
        AudioFocusRequest req = focusRequest;
        focusRequest = null;
        focusGranted = false;
        focusPending = false;
        focusGain = audioManager == null ? 1f : 0f;
        appliedGain = -1f;
        nextFocusRetryMs = 0L;
        if (req != null && audioManager != null) {
            try {
                audioManager.abandonAudioFocusRequest(req);
            } catch (RuntimeException ignored) { }
        }
    }

    private synchronized void acquireKeepAliveLocked() {
        if (keepAliveHeld) return;
        try {
            if (wakeLock == null) {
                PowerManager pm = context.getSystemService(PowerManager.class);
                if (pm != null) {
                    wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "IpaBox:bt-audio");
                    wakeLock.setReferenceCounted(false);
                }
            }
            if (wakeLock != null && !wakeLock.isHeld()) {
                wakeLock.acquire();
            }
        } catch (RuntimeException ignored) { }
        requestFocusLocked();
        MediaBridge.onAudioStreamActive(context, true);
        keepAliveHeld = true;
    }

    private synchronized void releaseKeepAliveLocked() {
        if (keepAliveHeld) {
            MediaBridge.onAudioStreamActive(context, false);
            keepAliveHeld = false;
        }
        abandonFocusLocked();
        try {
            if (wakeLock != null && wakeLock.isHeld()) {
                wakeLock.release();
            }
        } catch (RuntimeException ignored) { }
    }

    // Android's own Wi-Fi prompt takes the panel's focus. A car can turn off
    // its access point as soon as this link closes, so keep the link for as
    // long as the approved request lasts, and no longer than that even if the
    // focus is back first. A speaker keeps running only when background audio is on.
    private boolean allowed() {
        if (car != null) return !blurred || car.joining();
        return !blurred || ContainerSettings.isBackgroundAudioEnabled(context);
    }

    /** Main thread. False if the link has to close with the focus. */
    boolean focus(boolean foreground) {
        if (!foreground) blurred = true;
        return allowed();
    }

    static synchronized void focusLive(boolean foreground) {
        if (live != null && !live.focus(foreground)) stopLive();
    }

    @Override public void run() {
        if (car == null) raiseAudioPriority();
        BluetoothSink sink = car == null ? new BluetoothSink(this) : new BluetoothSink(this, car, false);
        try (LocalSocket owned = socket) {
            StructPollfd p = new StructPollfd();
            p.fd = fd;
            p.events = (short) OsConstants.POLLIN;
            StructPollfd[] fds = {p};
            byte[] data = new byte[BluetoothSink.MTU + 5];
            long checkAt = 0;
            long discoverAt = car == null || !CarPlay.enabled(context) ? Long.MAX_VALUE
                    : SystemClock.elapsedRealtime() + 1500;
            while (!stopped && generation == Kernel.generation()) {
                long now = SystemClock.elapsedRealtime();
                if (now >= checkAt) {
                    if (!allowed()) break;
                    if (car != null) {
                        if (!Kernel.carPlayBluetooth() || !BluetoothLink.permitted(context) || car.keySize() < 0) break;
                    } else if (keySize(context, device) == 0) break;
                    checkAt = now + ROUTE_CHECK_INTERVAL_MS;
                }
                if (now >= discoverAt) {
                    discoverAt = Long.MAX_VALUE;
                    sink.startCarPlayClient();
                }
                if (car != null) car.pump();
                if (Os.poll(fds, car != null ? 10 : 250) == 0) continue;
                if (p.revents != OsConstants.POLLIN) break;
                int n = Os.read(fd, data, 0, data.length);
                if (n <= 0 || n == data.length || stopped) break;
                sink.receive(Arrays.copyOf(data, n));
            }
        } catch (ErrnoException | IOException | RuntimeException ignored) {
            // Peer closed, invalid packet or lost permission. Drop the guest link.
        } finally {
            sink.close();
            clearLive(this);
            stop();
        }
    }

    @Override public void send(byte[] pdu) throws IOException {
        try {
            if (stopped || Os.write(fd, pdu, 0, pdu.length) != pdu.length) throw new IOException();
        } catch (ErrnoException e) {
            throw new IOException(e);
        }
    }

    @Override public void play(int rate, short[] samples, int count) throws IOException {
        AudioTrack player;
        boolean checkRoute;
        float gain;
        boolean needVolumeUpdate;
        synchronized (this) {
            if (stopped) throw new IOException();
            if (track == null) {
                AudioDeviceInfo target = port(context);
                if (!matches(target, device)) throw new IOException();
                int minBytes = AudioTrack.getMinBufferSize(
                        rate, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT);
                int bufBytes = Math.max(Math.max(minBytes, 4), rate * BUFFER_MS / 1000 * 4);
                bufBytes += (4 - bufBytes % 4) % 4;
                track = new AudioTrack.Builder()
                        .setAudioAttributes(MEDIA)
                        .setAudioFormat(new AudioFormat.Builder()
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                                .setSampleRate(rate).build())
                        .setBufferSizeInBytes(bufBytes)
                        .setTransferMode(AudioTrack.MODE_STREAM)
                        .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_NONE)
                        .build();
                if (!track.setPreferredDevice(target)) throw new IOException();
                if (Build.VERSION.SDK_INT >= 31) {
                    int bufFrames = Math.max(1, track.getBufferSizeInFrames());
                    int startFrames = Math.min(
                            Math.max(1, rate * START_THRESHOLD_MS / 1000),
                            Math.max(1, bufFrames / 2));
                    track.setStartThresholdInFrames(startFrames);
                }
                focusLostForBurst = false;
                acquireKeepAliveLocked();
                appliedGain = -1f;
                track.setVolume(focusGain);
                appliedGain = focusGain;
                track.play();
                nextRouteCheckAtMs = 0L;
            } else {
                retryFocusIfNeededLocked(SystemClock.elapsedRealtime());
            }
            player = track;
            long now = SystemClock.elapsedRealtime();
            checkRoute = now >= nextRouteCheckAtMs;
            if (checkRoute) nextRouteCheckAtMs = now + ROUTE_CHECK_INTERVAL_MS;
            gain = focusGain;
            needVolumeUpdate = gain != appliedGain;
            if (needVolumeUpdate) appliedGain = gain;
        }
        // The preferred device is only a hint. Verify the actual routes immediately after
        // start and every 250ms thereafter to avoid per-packet AudioPolicyService Binder stalls.
        if (checkRoute) {
            List<AudioDeviceInfo> routes = player.getRoutedDevices();
            if (routes.size() != 1 || !matches(routes.get(0), device)) throw new IOException();
        }
        if (needVolumeUpdate) {
            try {
                player.setVolume(gain);
            } catch (IllegalStateException e) {
                throw new IOException(e);
            }
        }
        if (stopped || player.write(samples, 0, count) != count) throw new IOException();
    }

    @Override public synchronized void pause() {
        AudioTrack player = track;
        track = null;
        nextRouteCheckAtMs = 0L;
        releaseKeepAliveLocked();
        if (player != null) {
            try {
                player.pause();
                player.flush();
            } finally {
                player.release();
            }
        }
    }

    synchronized void stop() {
        stopped = true;
        pause();
        if (car != null) car.close();
        BluetoothLink.shutdown(fd);
    }
}
