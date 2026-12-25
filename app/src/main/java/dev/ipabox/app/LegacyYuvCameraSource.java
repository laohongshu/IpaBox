// SPDX-License-Identifier: GPL-3.0-or-later

package dev.ipabox.app;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureFailure;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.MeteringRectangle;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.hardware.display.DisplayManager;
import android.media.Image;
import android.media.ImageReader;
import android.os.Build;
import android.os.Handler;
import android.util.DisplayMetrics;
import android.util.Log;
import android.util.Range;
import android.util.Rational;
import android.util.Size;
import android.view.Display;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;

/**
 * Legacy Camera2 YUV_420_888 dual-ImageReader fallback source, upgraded to pack NV12 frames
 * via {@link CameraYuv} instead of byte-by-byte plane loops.
 */
final class LegacyYuvCameraSource implements CameraFrameSource {
    private static final String TAG = "IpaBoxCamera";

    private final Context appContext;
    private final Handler handler;

    private int generation;
    private boolean running;
    private FrameSink sink;

    private CameraDevice camera;
    private CameraCharacteristics cameraInfo;
    private CameraCaptureSession session;
    private ImageReader reader;
    private ImageReader stillReader;
    private Integer cameraRotation;
    private int copyRotation;
    private int rotationDegrees;
    private int pendingPreviewShots;
    private Float zoomRatio;
    private boolean torchOn;
    private final CameraMetering.Point meteringPoint = new CameraMetering.Point();
    private int meteringBias;
    private boolean scanning;
    private final TorchLink.CameraTorch torch = this::setCameraTorch;

    LegacyYuvCameraSource(Context appContext, Handler handler) {
        this.appContext = appContext;
        this.handler = handler;
    }

    @Override
    public boolean requiresCameraPermission() {
        return true;
    }

    @Override
    public void updateTransform() {
        // Legacy path uses fixed CameraCharacteristics sensor orientation.
    }

    @Override
    public void updateMetering(CameraMetering.Point point, int bias, boolean triggerScan) {
        if (point != null) {
            meteringPoint.command = point.command;
            meteringPoint.cropWidth = point.cropWidth;
            meteringPoint.cropHeight = point.cropHeight;
        }
        meteringBias = bias;
        if (session == null || camera == null || reader == null || cameraInfo == null) return;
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
        if (session == null || camera == null || reader == null || cameraInfo == null) {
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

    private void triggerFocus(int action) throws CameraAccessException {
        CaptureRequest.Builder builder = requestBuilder(CameraDevice.TEMPLATE_PREVIEW, reader.getSurface());
        builder.set(CaptureRequest.CONTROL_AF_TRIGGER, action);
        session.capture(builder.build(), null, handler);
    }

    private void repeatPreview(boolean focus) throws CameraAccessException {
        boolean scan = focus && supported(cameraInfo.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF))
                && CameraMetering.hasMode(cameraInfo.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES),
                        CaptureRequest.CONTROL_AF_MODE_AUTO);
        if (scan) {
            handler.removeCallbacks(releaseFocus);
            scanning = true;
            handler.postDelayed(releaseFocus, 3000);
        }
        CaptureRequest preview = request(CameraDevice.TEMPLATE_PREVIEW, reader.getSurface());
        session.setRepeatingRequest(preview, null, handler);
        if (scan) {
            triggerFocus(CaptureRequest.CONTROL_AF_TRIGGER_CANCEL);
            triggerFocus(CaptureRequest.CONTROL_AF_TRIGGER_START);
        }
    }

    private static boolean supported(Integer count) {
        return count != null && count > 0;
    }

    private void applyMetering(CaptureRequest.Builder builder) {
        CameraCharacteristics info = cameraInfo;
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
        if (!meteringPoint.hasPoint() || reader == null) return;
        Rect sensor = info.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
        if (sensor == null || sensor.isEmpty()) return;
        boolean swap = copyRotation == 90 || copyRotation == 270;
        CameraMetering box = new CameraMetering(sensor.width(), sensor.height(),
                swap ? reader.getHeight() : reader.getWidth(), swap ? reader.getWidth() : reader.getHeight(),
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
    @SuppressLint("MissingPermission")
    public void start(boolean front, Size lockedPreview, Size lockedStill, FrameSink sink) {
        stop();
        this.sink = sink;
        this.running = true;
        this.pendingPreviewShots = 0;
        final int opened = ++generation;

        CameraManager manager = appContext.getSystemService(CameraManager.class);
        if (manager == null) {
            sink.onError(false);
            return;
        }
        try {
            boolean preferWide = !front && ContainerDevice.current(appContext).isPhone()
                    && ContainerSettings.isCameraPreferWideEnabled(appContext);
            CameraSelection<String> selection = new CameraSelection<>(
                    front ? CameraSelection.Request.FRONT
                            : preferWide ? CameraSelection.Request.PREFER_WIDE : CameraSelection.Request.BACK);
            CameraCharacteristics chosenInfo = null;
            Size[] chosenSizes = null;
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
                if (facing == null || (facing != CameraCharacteristics.LENS_FACING_FRONT
                        && facing != CameraCharacteristics.LENS_FACING_BACK)) continue;
                boolean isFront = facing == CameraCharacteristics.LENS_FACING_FRONT;
                Float zoom = (!isFront && preferWide) ? CameraLink.widestZoom(info) : null;
                if (!selection.needs(isFront, zoom != null)) continue;
                Size[] sizes = yuvSizes(info);
                if (sizes == null || stillSize(appContext, info, sizes) == null) continue;
                selection.add(id, isFront, zoom != null);
                if (id.equals(selection.selected())) {
                    chosenId = id;
                    chosenInfo = info;
                    chosenSizes = sizes;
                    chosenZoom = zoom;
                }
                if (selection.complete()) break;
            }
            if (chosenId != null) {
                zoomRatio = chosenZoom;
                final CameraCharacteristics info = chosenInfo;
                final Size[] sizes = chosenSizes;
                Integer mount = info.get(CameraCharacteristics.SENSOR_ORIENTATION);
                int degrees = mount == null ? 0 : (mount + 270) % 360;
                Integer rotation = scalerRotation(info, degrees);
                int softwareRotation = rotation != null && rotation != CaptureRequest.SCALER_ROTATE_AND_CROP_NONE
                        ? 0 : degrees;
                manager.openCamera(chosenId, new CameraDevice.StateCallback() {
                    @Override
                    public void onOpened(CameraDevice device) {
                        if (opened != generation || !running) {
                            device.close();
                            return;
                        }
                        camera = device;
                        cameraInfo = info;
                        cameraRotation = rotation;
                        copyRotation = softwareRotation;
                        rotationDegrees = degrees;
                        startPreview(opened, sizes, info, lockedPreview, lockedStill);
                    }

                    @Override
                    public void onDisconnected(CameraDevice device) {
                        if (opened != generation) {
                            device.close();
                            return;
                        }
                        releaseCameraOnly();
                        Log.w(TAG, "Android took the camera away");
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
                return;
            }
        } catch (CameraAccessException | SecurityException e) {
            Log.w(TAG, "Cannot open legacy YUV camera", e);
            stop();
            sink.onError(e instanceof CameraAccessException);
            return;
        }
        sink.onError(false);
    }

    @Override
    public void requestStill() {
        if (!running || session == null) return;
        if (stillReader == null) {
            pendingPreviewShots++;
            return;
        }
        try {
            CaptureRequest shot = request(CameraDevice.TEMPLATE_STILL_CAPTURE, stillReader.getSurface());
            session.capture(shot, new CameraCaptureSession.CaptureCallback() {
                @Override
                public void onCaptureFailed(CameraCaptureSession s, CaptureRequest req, CaptureFailure failure) {
                    if (running && sink != null) sink.onError(false);
                }
            }, handler);
        } catch (CameraAccessException | IllegalStateException e) {
            if (sink != null) sink.onError(true);
        }
    }

    @Override
    public void stop() {
        running = false;
        generation++;
        pendingPreviewShots = 0;
        releaseCameraOnly();
    }

    private void setCameraTorch(boolean on) {
        handler.post(() -> {
            if (session == null || camera == null || reader == null) return;
            if (torchOn != on) {
                torchOn = on;
                try {
                    session.setRepeatingRequest(
                            request(CameraDevice.TEMPLATE_PREVIEW, reader.getSurface()), null, handler);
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
        cameraInfo = null;
        if (session != null) {
            try { session.close(); } catch (Exception ignored) { }
            session = null;
        }
        if (camera != null) {
            try { camera.close(); } catch (Exception ignored) { }
            camera = null;
        }
        if (reader != null) {
            try { reader.close(); } catch (Exception ignored) { }
            reader = null;
        }
        if (stillReader != null) {
            try { stillReader.close(); } catch (Exception ignored) { }
            stillReader = null;
        }
    }

    private void startPreview(
            int opened,
            Size[] sizes,
            CameraCharacteristics info,
            Size lockedPreview,
            Size lockedStill) {
        try {
            Size still = lockedStill != null ? lockedStill : stillSize(appContext, info, sizes);
            Size preview = lockedPreview != null ? lockedPreview : previewSize(appContext, sizes);
            if (preview == null) preview = still;
            reader = makeReader(opened, preview, 0);
            if (!still.equals(preview)) {
                stillReader = makeReader(opened, still, 1);
            }
            try {
                configureSession(opened, lockedPreview, lockedStill);
            } catch (IllegalArgumentException e) {
                retryPreviewOnly(opened, lockedPreview, lockedStill);
            }
        } catch (CameraAccessException | IllegalStateException | IllegalArgumentException e) {
            Log.w(TAG, "Legacy preview configuration failed", e);
            releaseCameraOnly();
            sink.onError(e instanceof CameraAccessException || e instanceof IllegalStateException);
        }
    }

    private void configureSession(int opened, Size lockedPreview, Size lockedStill)
            throws CameraAccessException {
        List<Surface> targets = new ArrayList<>();
        targets.add(reader.getSurface());
        if (stillReader != null) targets.add(stillReader.getSurface());
        CaptureRequest preview = request(CameraDevice.TEMPLATE_PREVIEW, reader.getSurface());
        camera.createCaptureSession(targets, new CameraCaptureSession.StateCallback() {
            @Override
            public void onConfigured(CameraCaptureSession configured) {
                if (opened != generation || !running) {
                    configured.close();
                    return;
                }
                session = configured;
                try {
                    ImageReader still = stillReader != null ? stillReader : reader;
                    boolean swap = copyRotation == 90 || copyRotation == 270;
                    int pW = swap ? reader.getHeight() : reader.getWidth();
                    int pH = swap ? reader.getWidth() : reader.getHeight();
                    int sW = swap ? still.getHeight() : still.getWidth();
                    int sH = swap ? still.getWidth() : still.getHeight();
                    sink.onConfigured(pW, pH, sW, sH,
                            reader.getWidth(), reader.getHeight(),
                            still.getWidth(), still.getHeight());
                    Log.i(TAG, "Legacy Camera2 " + camera.getId()
                            + " preview " + reader.getWidth() + "x" + reader.getHeight()
                            + " still " + still.getWidth() + "x" + still.getHeight()
                            + " copy rotation " + copyRotation);
                    configured.setRepeatingRequest(preview, null, handler);
                    TorchLink.cameraStreaming(camera.getId(), torch);
                } catch (CameraAccessException | IllegalStateException e) {
                    releaseCameraOnly();
                    sink.onError(true);
                }
            }

            @Override
            public void onConfigureFailed(CameraCaptureSession failed) {
                if (opened != generation || !running) return;
                try {
                    retryPreviewOnly(opened, lockedPreview, lockedStill);
                } catch (CameraAccessException | IllegalStateException | IllegalArgumentException e) {
                    releaseCameraOnly();
                    sink.onError(false);
                }
            }
        }, handler);
    }

    private void retryPreviewOnly(int opened, Size lockedPreview, Size lockedStill)
            throws CameraAccessException {
        if (stillReader == null || (lockedStill != null && lockedPreview != null && !lockedStill.equals(lockedPreview))) {
            releaseCameraOnly();
            sink.onError(false);
            return;
        }
        stillReader.close();
        stillReader = null;
        configureSession(opened, lockedPreview, lockedStill);
    }

    private ImageReader makeReader(int opened, Size size, int tag) {
        int width = size.getWidth();
        int height = size.getHeight();
        int rotation = copyRotation;
        int totalBytes = HEADER_BYTES + width * height * 3 / 2;
        CameraYuv packer = new CameraYuv(width, height, rotation);
        ImageReader images = ImageReader.newInstance(width, height, ImageFormat.YUV_420_888, 3);
        images.setOnImageAvailableListener(source -> {
            if (opened != generation || !running || sink == null) return;
            if (source != reader && source != stillReader) return;
            try (Image image = tag == 1 ? source.acquireNextImage() : source.acquireLatestImage()) {
                if (image == null) return;
                boolean isStill = tag == 1;
                if (!isStill && pendingPreviewShots > 0) {
                    isStill = true;
                }
                byte[] frame = sink.acquirePacketBuffer(totalBytes, isStill);
                if (frame == null) return;
                if (tag == 0 && isStill && pendingPreviewShots > 0) {
                    pendingPreviewShots--;
                }
                frame[0] = (byte) (isStill ? 1 : 0);
                ByteBuffer.wrap(frame, 1, Long.BYTES)
                        .order(ByteOrder.LITTLE_ENDIAN)
                        .putLong(image.getTimestamp());
                Image.Plane[] planes = image.getPlanes();
                ByteBuffer yBuf = planes[0].getBuffer();
                ByteBuffer uBuf = planes[1].getBuffer();
                ByteBuffer vBuf = planes[2].getBuffer();
                int yRow = planes[0].getRowStride();
                int yPix = planes[0].getPixelStride();
                int uRow = planes[1].getRowStride();
                int uPix = planes[1].getPixelStride();
                int vRow = planes[2].getRowStride();
                int vPix = planes[2].getPixelStride();
                if (rotation == 0 && yPix == 1
                        && CameraYuv.isInterleavedNv12(uBuf, uRow, uPix, vBuf, vRow, vPix, width, height)) {
                    packer.copyNv12Direct(frame, HEADER_BYTES, yBuf, yRow, uBuf, uRow, vBuf, vRow);
                } else {
                    packer.copy(frame, HEADER_BYTES, yBuf, yRow, yPix, uBuf, uRow, uPix, vBuf, vRow, vPix);
                }
                sink.onFrame(frame, totalBytes, isStill);
            }
        }, handler);
        return images;
    }

    private CaptureRequest request(int template, Surface target) throws CameraAccessException {
        return requestBuilder(template, target).build();
    }

    private CaptureRequest.Builder requestBuilder(int template, Surface target) throws CameraAccessException {
        CaptureRequest.Builder builder = camera.createCaptureRequest(template);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && cameraRotation != null) {
            builder.set(CaptureRequest.SCALER_ROTATE_AND_CROP, cameraRotation);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && zoomRatio != null) {
            builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, zoomRatio);
        }
        if (torchOn) builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_TORCH);
        applyMetering(builder);
        builder.addTarget(target);
        return builder;
    }

    static Size[] yuvSizes(CameraCharacteristics info) {
        StreamConfigurationMap map = info.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        return map == null ? null : map.getOutputSizes(ImageFormat.YUV_420_888);
    }

    static Size previewSize(Context context, Size[] sizes) {
        int w = 0, h = 0;
        DisplayManager dm = context.getSystemService(DisplayManager.class);
        Display display = dm == null ? null : dm.getDisplay(Display.DEFAULT_DISPLAY);
        if (display != null) {
            Display.Mode mode = display.getMode();
            w = mode.getPhysicalWidth();
            h = mode.getPhysicalHeight();
        }
        if (w <= 0 || h <= 0) {
            DisplayMetrics metrics = context.getResources().getDisplayMetrics();
            w = metrics.widthPixels;
            h = metrics.heightPixels;
        }
        if (w <= 0 || h <= 0) {
            w = 1920;
            h = 1080;
        }
        return CameraLink.selectSize(sizes, Math.min(1920, Math.max(w, h)),
                Math.min(1080, Math.min(w, h)));
    }

    static Size stillSize(Context context, CameraCharacteristics info, Size[] sizes) {
        int[] caps = info.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES);
        if (caps != null) {
            for (int cap : caps) {
                if (cap == CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_BURST_CAPTURE) {
                    return CameraLink.selectSize(sizes, 4096, 3072);
                }
            }
        }
        return previewSize(context, sizes);
    }

    private static Integer scalerRotation(CameraCharacteristics info, int degrees) {
        if (degrees == 0 || Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null;
        int[] modes = info.get(CameraCharacteristics.SCALER_AVAILABLE_ROTATE_AND_CROP_MODES);
        if (modes == null) return null;
        int wanted = degrees == 90 ? CaptureRequest.SCALER_ROTATE_AND_CROP_90
                : degrees == 180 ? CaptureRequest.SCALER_ROTATE_AND_CROP_180
                : CaptureRequest.SCALER_ROTATE_AND_CROP_270;
        for (int mode : modes) if (mode == wanted) return mode;
        return CaptureRequest.SCALER_ROTATE_AND_CROP_NONE;
    }
}
