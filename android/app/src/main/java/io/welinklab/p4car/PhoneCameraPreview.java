package io.welinklab.p4car;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Matrix;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.util.Size;
import android.view.Surface;
import android.view.TextureView;

import java.util.Collections;

/** Local preview only. TextureView keeps the camera in the same composition as the controls. */
final class PhoneCameraPreview extends TextureView implements TextureView.SurfaceTextureListener {
    interface Listener { void cameraReady(boolean ready, String error); }

    private final Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable firstFrameTimeout = this::onFirstFrameTimeout;
    private Handler worker;
    private boolean active;
    private volatile boolean released;
    private volatile Preview requested;
    private Preview running; // Camera thread only, from openCamera through onClosed.

    PhoneCameraPreview(Context context, Listener listener) {
        super(context);
        this.listener = listener;
        setSurfaceTextureListener(this);
    }

    void setActive(boolean active) {
        if (released || this.active == active) return;
        this.active = active;
        if (active) {
            if (isAvailable()) start(getSurfaceTexture());
        } else {
            main.removeCallbacks(firstFrameTimeout);
            requested = null;
            if (worker != null) worker.post(this::syncCamera);
        }
        listener.cameraReady(false, null);
    }

    void release() {
        main.removeCallbacks(firstFrameTimeout);
        active = false;
        requested = null;
        released = true;
        if (worker != null) worker.post(this::syncCamera);
    }

    private void start(SurfaceTexture texture) {
        if (!active || texture == null || requested != null) return;
        if (worker == null) {
            HandlerThread thread = new HandlerThread("P4 phone camera");
            thread.start();
            worker = new Handler(thread.getLooper());
        }
        requested = new Preview(texture);
        main.postDelayed(firstFrameTimeout, 8_000);
        worker.post(this::syncCamera);
    }

    private void onFirstFrameTimeout() {
        if (requested == null || requested.ready) return;
        requested = null;
        worker.post(this::syncCamera);
        listener.cameraReady(false, "手机摄像头启动超时");
    }

    // An in-flight open cannot be cancelled. Wait for its callback and close that device
    // before opening another one, even on a fast pause/resume or a surface replacement.
    private void syncCamera() {
        Preview next = requested;
        if (running != null) {
            if (running != next) running.close();
        } else if (next != null && !next.closing) {
            running = next;
            next.open();
        } else if (released) {
            worker.getLooper().quitSafely();
        }
    }

    @Override public void onSurfaceTextureAvailable(SurfaceTexture texture, int width, int height) {
        start(texture);
    }

    @Override public void onSurfaceTextureSizeChanged(SurfaceTexture texture, int width, int height) {
        Preview preview = requested;
        if (preview != null && preview.size != null) preview.fit();
    }

    @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture texture) {
        if (requested != null && requested.texture == texture) {
            main.removeCallbacks(firstFrameTimeout);
            requested = null;
            listener.cameraReady(false, null);
        }
        // Retain ownership only if the camera thread can release it after camera shutdown.
        return worker == null || !worker.post(() -> {
            if (running != null && running.texture == texture) running.releaseTexture = true;
            else texture.release();
            syncCamera();
        });
    }

    @Override public void onSurfaceTextureUpdated(SurfaceTexture texture) {
        Preview preview = requested;
        if (preview == null || preview.texture != texture || !preview.streaming) return;
        if (!preview.ready) {
            main.removeCallbacks(firstFrameTimeout);
            preview.ready = true;
            listener.cameraReady(true, null);
        }
    }

    private static Size chooseSize(Size[] sizes) {
        Size best = null;
        int bestDistance = Integer.MAX_VALUE;
        // A 4:3 stream loses less field of view when cropped across a portrait screen.
        for (Size size : sizes) {
            int distance = Math.abs(size.getWidth() - 1280) + 3 * Math.abs(size.getHeight() - 960);
            if (distance < bestDistance) {
                bestDistance = distance;
                best = size;
            }
        }
        return best;
    }

    private final class Preview extends CameraDevice.StateCallback {
        final SurfaceTexture texture;
        CameraCharacteristics characteristics;
        volatile Size size;
        CameraDevice device;
        Surface surface;
        boolean closing;
        boolean releaseTexture;
        volatile boolean streaming;
        boolean ready;

        Preview(SurfaceTexture texture) {
            this.texture = texture;
        }

        void open() {
            try {
                Context context = getContext();
                if (context.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                    fail("请允许使用手机摄像头");
                    return;
                }
                CameraManager manager = context.getSystemService(CameraManager.class);
                String selected = null;
                Size selectedSize = null;
                for (String id : manager.getCameraIdList()) {
                    CameraCharacteristics info = manager.getCameraCharacteristics(id);
                    Integer facing = info.get(CameraCharacteristics.LENS_FACING);
                    boolean rear = facing != null && facing == CameraCharacteristics.LENS_FACING_BACK;
                    if (!rear && selected != null) continue;
                    StreamConfigurationMap map = info.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
                    Size[] sizes = map == null ? null : map.getOutputSizes(SurfaceTexture.class);
                    if (sizes == null || sizes.length == 0) continue;
                    selected = id;
                    selectedSize = chooseSize(sizes);
                    characteristics = info;
                    if (rear) break;
                }
                if (selected == null) {
                    fail("未找到可用的手机摄像头");
                    return;
                }
                if (requested != this) {
                    running = null;
                    syncCamera();
                    return;
                }
                size = selectedSize;
                main.post(() -> { if (requested == this) fit(); });
                manager.openCamera(selected, this, worker);
            } catch (SecurityException e) {
                fail("请允许使用手机摄像头");
            } catch (CameraAccessException | RuntimeException e) {
                fail("手机摄像头暂时不可用");
            }
        }

        void fit() {
            float width = getWidth(), height = getHeight();
            if (width == 0 || height == 0 || getDisplay() == null) return;
            // TextureView already applies the sensor rotation, stretching that result to
            // the view. Undo the stretch, fill the viewport, then compensate display rotation.
            Integer sensor = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION);
            boolean swap = sensor != null && sensor % 180 != 0;
            float w = swap ? size.getHeight() : size.getWidth();
            float h = swap ? size.getWidth() : size.getHeight();
            int degrees = getDisplay().getRotation() * 90;
            float scale = degrees % 180 == 0 ? Math.max(width / w, height / h)
                    : Math.max(height / w, width / h);
            Matrix transform = new Matrix();
            transform.setScale(w * scale / width, h * scale / height, width / 2, height / 2);
            transform.postRotate(-degrees, width / 2, height / 2);
            setTransform(transform);
        }

        @SuppressWarnings("deprecation") // The handler overload also supports Android 8.
        @Override public void onOpened(CameraDevice camera) {
            device = camera;
            if (requested != this) {
                close();
                return;
            }
            try {
                texture.setDefaultBufferSize(size.getWidth(), size.getHeight());
                surface = new Surface(texture);
                camera.createCaptureSession(Collections.singletonList(surface), sessionCallback, worker);
            } catch (CameraAccessException | RuntimeException e) {
                fail("手机摄像头预览失败");
            }
        }

        private final CameraCaptureSession.StateCallback sessionCallback = new CameraCaptureSession.StateCallback() {
            @Override public void onConfigured(CameraCaptureSession session) {
                if (closing || requested != Preview.this) {
                    session.close();
                    return;
                }
                try {
                    CaptureRequest.Builder request = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
                    request.addTarget(surface);
                    int[] modes = characteristics.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES);
                    if (modes != null) {
                        for (int mode : modes) {
                            if (mode == CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO) {
                                request.set(CaptureRequest.CONTROL_AF_MODE, mode);
                                break;
                            }
                        }
                    }
                    session.setRepeatingRequest(request.build(), null, worker);
                    streaming = true;
                } catch (CameraAccessException | RuntimeException e) {
                    fail("手机摄像头预览失败");
                }
            }

            @Override public void onConfigureFailed(CameraCaptureSession session) {
                fail("手机摄像头预览失败");
            }
        };

        @Override public void onDisconnected(CameraDevice camera) {
            device = camera;
            fail("手机摄像头已断开");
        }

        @Override public void onError(CameraDevice camera, int error) {
            device = camera;
            fail(error == ERROR_CAMERA_IN_USE || error == ERROR_MAX_CAMERAS_IN_USE
                    ? "手机摄像头被占用" : "手机摄像头暂时不可用");
        }

        void fail(String message) {
            if (closing) return;
            main.post(() -> {
                if (requested != this) return;
                main.removeCallbacks(firstFrameTimeout);
                requested = null;
                listener.cameraReady(false, message);
            });
            if (device != null) close();
            else {
                closing = true;
                running = null;
                syncCamera();
            }
        }

        void close() {
            if (closing || device == null) return;
            closing = true;
            streaming = false;
            device.close();
        }

        @Override public void onClosed(CameraDevice camera) {
            if (surface != null) surface.release();
            if (releaseTexture) texture.release();
            if (running == this) {
                running = null;
                syncCamera();
            }
        }
    }
}
