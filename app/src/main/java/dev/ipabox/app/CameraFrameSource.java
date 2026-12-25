// SPDX-License-Identifier: GPL-3.0-or-later

package dev.ipabox.app;

import android.util.Size;

/**
 * Source of NV12 camera frames feeding {@link CameraLink}'s guest socket.
 * Implementations run lifecycle methods on CameraLink's dedicated frame HandlerThread.
 */
interface CameraFrameSource {
    interface FrameSink {
        void onConfigured(
                int wirePreviewW, int wirePreviewH,
                int wireStillW, int wireStillH,
                int sourcePreviewW, int sourcePreviewH,
                int sourceStillW, int sourceStillH);
        byte[] acquirePacketBuffer(int totalBytes, boolean isStill);
        void onFrame(byte[] packet, int length, boolean isStill);
        void onError(boolean recoverable);
    }

    int HEADER_BYTES = 1 + Long.BYTES;

    boolean requiresCameraPermission();

    void start(boolean front, Size lockedPreview, Size lockedStill, FrameSink sink);

    void requestStill();

    void updateTransform();

    default void updateMetering(CameraMetering.Point point, int bias, boolean triggerScan) {}

    void stop();
}
