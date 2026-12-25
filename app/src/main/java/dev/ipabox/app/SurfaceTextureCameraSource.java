// SPDX-License-Identifier: GPL-3.0-or-later

package dev.ipabox.app;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Rect;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.MeteringRectangle;
import android.hardware.camera2.params.OutputConfiguration;
import android.hardware.camera2.params.SessionConfiguration;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.os.Build;
import android.os.Handler;
import android.util.Log;
import android.util.Range;
import android.util.Rational;
import android.util.Size;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Collections;

/**
 * Real camera source using a single Camera2 {@code TEMPLATE_PREVIEW} stream into an OES
 * {@link SurfaceTexture} and transforming/packing NV12 on the GPU via {@link GlNv12Renderer}.
 */
final class SurfaceTextureCameraSource implements CameraFrameSource {
    private static final String TAG = "IpaBoxCamera";

    private final Context appContext;
    private final Handler handler;

    private int generation;
    private boolean running;
    private boolean front;
    private Float zoomRatio;
    private FrameSink sink;

    private GlNv12Renderer renderer;
    private int oesTexId;
    private SurfaceTexture surfaceTexture;
    private Surface surface;

    private CameraDevice camera;
    private CameraCaptureSession session;

    private int srcW;
    private int srcH;
    private int sensorOrientation;
    private int rotationDegrees;
    private int extraRotation;
    private int mirrorMode;
    private int scaleMode;
    private int pendingShots;
    private boolean torchOn;
    private final CameraMetering.Point meteringPoint = new CameraMetering.Point();
    private int meteringBias;
    private boolean scanning;
    private final TorchLink.CameraTorch torch = this::setCameraTorch;
    private CameraCharacteristics activeCharacteristics;
    private boolean loggedFirstFrame;
    private final float[] stMatrix = new float[16];

    SurfaceTextureCameraSource(Context appContext, Handler handler) {
        this.appContext = appContext;
        this.handler = handler;
    }

    @Override
    public boolean requiresCameraPermission() {
        return true;
    }

    @Override
    public void updateTransform() {
        extraRotation = VirtualCameraConfig.getExtraRotation(appContext);
        mirrorMode = VirtualCameraConfig.getMirror(appContext);
        scaleMode = VirtualCameraConfig.getScaleMode(appContext);
    }

    @Override
    public void updateMetering(CameraMetering.Point point, int bias, boolean triggerScan) {
        if (point != null) {
            meteringPoint.command = point.command;
            meteringPoint.cropWidth = point.cropWidth;
            meteringPoint.cropHeight = point.cropHeight;
        }
        meteringBias = bias;
        if (session == null || camera == null || surface == null || activeCharacteristics == null) return;
        boolean clear = point != null && !point.hasPoint();
        if (clear && scanning) {
            handler.removeCallbacks(releaseFocus);
            releaseFocus.run();
            return;
        }
        try {
            repeatPreview(triggerScan);
        } catch (CameraAccessException | IllegalStateException | IllegalArgumentException e) {
            Log.w(TAG, "Cannot update metering", e);
        }
    }

    private final Runnable releaseFocus = () -> {
        if (session == null || camera == null || surface == null || activeCharacteristics == null) {
            scanning = false;
            return;
        }
        try {
            try {
                triggerFocus(CaptureRequest.CONTROL_AF_TRIGGER_CANCEL);
            } finally {
                scanning = false;
                repeatPreview(false);
            }
        } catch (CameraAccessException | IllegalStateException | IllegalArgumentException e) {
            Log.w(TAG, "Cannot release focus", e);
        }
    };

    private CaptureRequest.Builder requestBuilder() throws CameraAccessException {
        CaptureRequest.Builder builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
        builder.addTarget(surface);
        applyCaptureDefaults(builder, activeCharacteristics, zoomRatio);
        if (torchOn) builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_TORCH);
        applyMetering(builder);
        return builder;
    }

    private void triggerFocus(int action) throws CameraAccessException {
        CaptureRequest.Builder builder = requestBuilder();
        builder.set(CaptureRequest.CONTROL_AF_TRIGGER, action);
        session.capture(builder.build(), null, handler);
    }

    private void repeatPreview(boolean focus) throws CameraAccessException {
        boolean scan = focus && supported(activeCharacteristics.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF))
                && CameraMetering.hasMode(activeCharacteristics.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES),
                        CaptureRequest.CONTROL_AF_MODE_AUTO);
        if (scan) {
            handler.removeCallbacks(releaseFocus);
            scanning = true;
            handler.postDelayed(releaseFocus, 3000);
        }
        session.setRepeatingRequest(requestBuilder().build(), null, handler);
        if (scan) {
            triggerFocus(CaptureRequest.CONTROL_AF_TRIGGER_CANCEL);
            triggerFocus(CaptureRequest.CONTROL_AF_TRIGGER_START);
        }
    }

    private static boolean supported(Integer count) {
        return count != null && count > 0;
    }

    private void applyMetering(CaptureRequest.Builder builder) {
        CameraCharacteristics info = activeCharacteristics;
        if (info == null) return;
        if (meteringBias != 0) {
            Range<Integer> range = info.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE);
            Rational step = info.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP);
            if (range != null && step != null && step.floatValue() > 0) {
                builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION,
                        range.clamp(Math.round((meteringBias - 96) / (6 * step.floatValue()))));
            }
        }
        if (scanning) builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO);
        if (!meteringPoint.hasPoint()) return;
        Rect sensor = info.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
        if (sensor == null || sensor.isEmpty()) return;
        CameraMetering box = new CameraMetering(sensor.width(), sensor.height(),
                VirtualCameraConfig.UNIFIED_WIDTH, VirtualCameraConfig.UNIFIED_HEIGHT,
                meteringPoint.cropWidth, meteringPoint.cropHeight, rotationDegrees, meteringPoint.command);
        MeteringRectangle[] regions = {new MeteringRectangle(sensor.left + box.left, sensor.top + box.top,
                box.size, box.size, MeteringRectangle.METERING_WEIGHT_MAX)};
        if (supported(info.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE))) {
            builder.set(CaptureRequest.CONTROL_AE_REGIONS, regions);
        }
        if (supported(info.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF))) {
            builder.set(CaptureRequest.CONTROL_AF_REGIONS, regions);
        }
    }

    @Override
    public void requestStill() {
        if (!running) return;
        pendingShots++;
    }

    @Override
    @SuppressLint("MissingPermission")
    public void start(boolean front, Size lockedPreview, Size lockedStill, FrameSink sink) {
        stop();
        this.front = front;
        this.sink = sink;
        this.running = true;
        this.pendingShots = 0;
        this.loggedFirstFrame = false;
        updateTransform();
        final int opened = ++generation;

        CameraManager manager = appContext.getSystemService(CameraManager.class);
        if (manager == null) {
            sink.onError(false);
            return;
        }

        try {
            String camId;
            zoomRatio = null;
            if (!front && ContainerDevice.current(appContext).isPhone()
                    && ContainerSettings.isCameraPreferWideEnabled(appContext)) {
                CameraSelection<String> selection = new CameraSelection<>(CameraSelection.Request.PREFER_WIDE);
                String chosenId = null;
                Float chosenZoom = null;
                for (String id : manager.getCameraIdList()) {
                    CameraCharacteristics info;
                    try {
                        info = manager.getCameraCharacteristics(id);
                    } catch (IllegalArgumentException e) {
                        continue;
                    }
                    Integer facing = info.get(CameraCharacteristics.LENS_FACING);
                    if (facing == null || facing != CameraCharacteristics.LENS_FACING_BACK) continue;
                    StreamConfigurationMap map = info.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
                    Size[] sizes = map != null ? map.getOutputSizes(SurfaceTexture.class) : null;
                    if (sizes == null || sizes.length == 0) continue;
                    Float zoom = CameraLink.widestZoom(info);
                    if (!selection.needs(false, zoom != null)) continue;
                    selection.add(id, false, zoom != null);
                    if (id.equals(selection.selected())) {
                        chosenId = id;
                        chosenZoom = zoom;
                    }
                    if (selection.complete()) break;
                }
                camId = chosenId != null ? chosenId : selectCameraId(manager, front);
                zoomRatio = chosenId != null ? chosenZoom : null;
            } else {
                camId = selectCameraId(manager, front);
            }
            if (camId == null) {
                Log.w(TAG, "No SurfaceTexture camera found for front=" + front);
                sink.onError(false);
                return;
            }
            CameraCharacteristics info = manager.getCameraCharacteristics(camId);
            activeCharacteristics = info;
            StreamConfigurationMap map = info.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            Size[] sizes = map != null ? map.getOutputSizes(SurfaceTexture.class) : null;
            if (sizes == null || sizes.length == 0) {
                sink.onError(false);
                return;
            }
            Size chosen = CameraLink.selectSize(sizes, 1920, 1440);
            if (chosen == null) chosen = CameraLink.selectSize(sizes, 1920, 1080);
            if (chosen == null) chosen = sizes[0];

            srcW = chosen.getWidth();
            srcH = chosen.getHeight();
            Integer mount = info.get(CameraCharacteristics.SENSOR_ORIENTATION);
            sensorOrientation = mount != null ? mount : (front ? 270 : 90);
            rotationDegrees = (sensorOrientation + 270) % 360;

            renderer = new GlNv12Renderer(VirtualCameraConfig.UNIFIED_WIDTH, VirtualCameraConfig.UNIFIED_HEIGHT);
            oesTexId = renderer.createOesTexture();
            surfaceTexture = new SurfaceTexture(oesTexId);
            surfaceTexture.setDefaultBufferSize(srcW, srcH);
            surfaceTexture.setOnFrameAvailableListener(st -> onFrameAvailable(opened), handler);
            surface = new Surface(surfaceTexture);

            manager.openCamera(camId, new CameraDevice.StateCallback() {
                @Override
                public void onOpened(CameraDevice device) {
                    if (opened != generation || !running) {
                        device.close();
                        return;
                    }
                    camera = device;
                    configureCaptureSession(opened, info);
                }

                @Override
                public void onDisconnected(CameraDevice device) {
                    if (opened != generation) {
                        device.close();
                        return;
                    }
                    Log.w(TAG, "Android took the camera away");
                    releaseCameraOnly();
                    if (sink != null) sink.onError(true);
                }

                @Override
                public void onError(CameraDevice device, int error) {
                    if (opened != generation) {
                        device.close();
                        return;
                    }
                    Log.w(TAG, "Camera error " + error);
                    releaseCameraOnly();
                    if (sink != null) sink.onError(true);
                }
            }, handler);
        } catch (CameraAccessException | SecurityException e) {
            Log.w(TAG, "Cannot open SurfaceTexture camera", e);
            stop();
            sink.onError(e instanceof CameraAccessException);
        } catch (RuntimeException e) {
            Log.w(TAG, "GL/camera initialization failed", e);
            stop();
            sink.onError(false);
        }
    }

    private void configureCaptureSession(int opened, CameraCharacteristics info) {
        try {
            CaptureRequest previewReq = requestBuilder().build();

            CameraCaptureSession.StateCallback sessionCallback = new CameraCaptureSession.StateCallback() {
                @Override
                public void onConfigured(CameraCaptureSession configured) {
                    if (opened != generation || !running) {
                        configured.close();
                        return;
                    }
                    session = configured;
                    try {
                        sink.onConfigured(
                                VirtualCameraConfig.UNIFIED_WIDTH,
                                VirtualCameraConfig.UNIFIED_HEIGHT,
                                VirtualCameraConfig.UNIFIED_WIDTH,
                                VirtualCameraConfig.UNIFIED_HEIGHT,
                                VirtualCameraConfig.UNIFIED_WIDTH,
                                VirtualCameraConfig.UNIFIED_HEIGHT,
                                VirtualCameraConfig.UNIFIED_WIDTH,
                                VirtualCameraConfig.UNIFIED_HEIGHT);
                        Log.i(TAG, "SurfaceTexture Camera2 " + camera.getId()
                                + " src " + srcW + "x" + srcH
                                + " -> " + VirtualCameraConfig.UNIFIED_WIDTH + "x"
                                + VirtualCameraConfig.UNIFIED_HEIGHT
                                + " sensorOrientation=" + sensorOrientation);
                        configured.setRepeatingRequest(previewReq, null, handler);
                        TorchLink.cameraStreaming(camera.getId(), torch);
                    } catch (CameraAccessException | IllegalStateException e) {
                        Log.w(TAG, "Repeating request failed", e);
                        releaseCameraOnly();
                        sink.onError(true);
                    }
                }

                @Override
                public void onConfigureFailed(CameraCaptureSession failed) {
                    if (opened != generation || !running) return;
                    Log.w(TAG, "SurfaceTexture session configure failed");
                    releaseCameraOnly();
                    sink.onError(false);
                }
            };
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                OutputConfiguration outConfig = new OutputConfiguration(surface);
                outConfig.setMirrorMode(OutputConfiguration.MIRROR_MODE_NONE);
                camera.createCaptureSession(new SessionConfiguration(
                        SessionConfiguration.SESSION_REGULAR,
                        Collections.singletonList(outConfig),
                        handler::post,
                        sessionCallback));
            } else {
                camera.createCaptureSession(Collections.singletonList(surface), sessionCallback, handler);
            }
        } catch (CameraAccessException | IllegalStateException e) {
            Log.w(TAG, "Preview setup failed", e);
            releaseCameraOnly();
            sink.onError(true);
        }
    }

    private void onFrameAvailable(int opened) {
        SurfaceTexture st = surfaceTexture;
        if (st == null) return;
        try {
            st.updateTexImage();
        } catch (RuntimeException e) {
            return;
        }
        if (opened != generation || !running || renderer == null || sink == null) return;

        int outW = VirtualCameraConfig.UNIFIED_WIDTH;
        int outH = VirtualCameraConfig.UNIFIED_HEIGHT;
        int totalBytes = HEADER_BYTES + outW * outH * 3 / 2;
        boolean isStill = pendingShots > 0;
        byte[] packet = isStill ? sink.acquirePacketBuffer(totalBytes, true) : null;
        if (packet == null) {
            isStill = false;
            packet = sink.acquirePacketBuffer(totalBytes, false);
        }
        if (packet == null) return;

        st.getTransformMatrix(stMatrix);
        int baseRot = (sensorOrientation + 270) % 360;
        int totalRot = VirtualCameraConfig.normalizeRotation(baseRot + extraRotation);
        if (!loggedFirstFrame) {
            loggedFirstFrame = true;
            int stRotCw = VirtualCameraConfig.detectStMatrixRotationCw(stMatrix);
            int shaderRot = VirtualCameraConfig.normalizeRotation(totalRot - stRotCw);
            boolean mirrored = VirtualCameraConfig.detectStMatrixMirrored(stMatrix);
            Log.i(TAG, String.format(java.util.Locale.US,
                    "SurfaceTexture first frame src=%dx%d m=[%.2f,%.2f; %.2f,%.2f] stRot=%d desired=%d shaderRot=%d mirrored=%b",
                    srcW, srcH, stMatrix[0], stMatrix[1], stMatrix[4], stMatrix[5],
                    stRotCw, totalRot, shaderRot, mirrored));
        }
        boolean mirror = mirrorMode == VirtualCameraConfig.MIRROR_ON;

        long frameTs = st.getTimestamp();
        if (frameTs <= 0) frameTs = System.nanoTime();
        if (!renderer.renderOesToNv12(
                oesTexId, stMatrix, srcW, srcH, totalRot, mirror, scaleMode,
                frameTs, packet, HEADER_BYTES, isStill)) {
            return;
        }

        packet[0] = (byte) (isStill ? 1 : 0);
        if (isStill) pendingShots--;
        long outTs = renderer.lastFrameTimestampNs();
        if (outTs <= 0) outTs = frameTs;
        ByteBuffer.wrap(packet, 1, Long.BYTES).order(ByteOrder.LITTLE_ENDIAN).putLong(outTs);
        sink.onFrame(packet, totalBytes, isStill);
    }

    @Override
    public void stop() {
        running = false;
        generation++;
        pendingShots = 0;
        loggedFirstFrame = false;
        releaseCameraOnly();
        if (surface != null) {
            surface.release();
            surface = null;
        }
        if (surfaceTexture != null) {
            surfaceTexture.setOnFrameAvailableListener(null);
            surfaceTexture.release();
            surfaceTexture = null;
        }
        if (renderer != null) {
            if (oesTexId != 0) {
                renderer.deleteTexture(oesTexId);
                oesTexId = 0;
            }
            renderer.release();
            renderer = null;
        }
    }

    private void setCameraTorch(boolean on) {
        handler.post(() -> {
            if (session == null || camera == null || surface == null || activeCharacteristics == null) return;
            if (torchOn != on) {
                torchOn = on;
                try {
                    session.setRepeatingRequest(requestBuilder().build(), null, handler);
                } catch (CameraAccessException | IllegalStateException | IllegalArgumentException e) {
                    Log.w(TAG, "Cannot change camera torch", e);
                    releaseCameraOnly();
                    if (sink != null) sink.onError(true);
                    return;
                }
            }
            TorchLink.cameraTorchSet(torch, torchOn);
        });
    }

    private void releaseCameraOnly() {
        handler.removeCallbacks(releaseFocus);
        scanning = false;
        torchOn = false;
        TorchLink.cameraClosed(torch);
        activeCharacteristics = null;
        if (session != null) {
            try { session.close(); } catch (Exception ignored) { }
            session = null;
        }
        if (camera != null) {
            try { camera.close(); } catch (Exception ignored) { }
            camera = null;
        }
    }

    private static String selectCameraId(CameraManager manager, boolean front)
            throws CameraAccessException {
        int wantedFacing = front
                ? CameraCharacteristics.LENS_FACING_FRONT
                : CameraCharacteristics.LENS_FACING_BACK;
        String fallbackId = null;
        for (String id : manager.getCameraIdList()) {
            CameraCharacteristics info;
            try {
                info = manager.getCameraCharacteristics(id);
            } catch (IllegalArgumentException e) {
                continue;
            }
            Integer facing = info.get(CameraCharacteristics.LENS_FACING);
            if (facing == null || facing != wantedFacing) continue;
            StreamConfigurationMap map = info.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            Size[] sizes = map != null ? map.getOutputSizes(SurfaceTexture.class) : null;
            if (sizes == null || sizes.length == 0) continue;
            if (!supportsBackwardCompatible(info)) {
                if (fallbackId == null) fallbackId = id;
                continue;
            }
            if (front) return id;
            Float minFocus = info.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE);
            if (minFocus != null && minFocus > 0f) return id;
            if (fallbackId == null) fallbackId = id;
        }
        return fallbackId;
    }

    private static boolean supportsBackwardCompatible(CameraCharacteristics info) {
        int[] caps = info.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES);
        if (caps == null) return true;
        for (int c : caps) {
            if (c == CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE) {
                return true;
            }
        }
        return false;
    }

    private static void applyCaptureDefaults(CaptureRequest.Builder builder, CameraCharacteristics info, Float zoom) {
        builder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO);
        builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON);
        builder.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && zoom != null) {
            builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, zoom);
        }

        int[] afModes = info.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES);
        if (afModes != null) {
            int chosenAf = -1;
            for (int m : afModes) {
                if (m == CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE) {
                    chosenAf = m;
                    break;
                }
                if (m == CaptureRequest.CONTROL_AF_MODE_AUTO && chosenAf < 0) {
                    chosenAf = m;
                }
            }
            if (chosenAf >= 0) {
                builder.set(CaptureRequest.CONTROL_AF_MODE, chosenAf);
            }
        }

        Range<Integer>[] fpsRanges = info.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
        if (fpsRanges != null && fpsRanges.length > 0) {
            Range<Integer> best = null;
            for (Range<Integer> r : fpsRanges) {
                int lo = r.getLower();
                int hi = r.getUpper();
                if (hi > 30) continue;
                if (best == null) {
                    best = r;
                } else if (hi > best.getUpper() || (hi == best.getUpper() && lo > best.getLower())) {
                    best = r;
                }
            }
            if (best != null) {
                builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, best);
            }
        }
    }
}
