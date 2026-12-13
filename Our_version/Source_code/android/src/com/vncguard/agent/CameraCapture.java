package com.vncguard.agent;

import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.ImageFormat;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Size;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** One-shot Camera2 JPEG capture (front/back). */
public final class CameraCapture {
    private CameraCapture() {}

    public static JSONObject capture(Context c, String facing, int quality) {
        JSONObject out = new JSONObject();
        if (c.checkSelfPermission(android.Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            try { out.put("ok", false); out.put("error", "camera permission not granted"); } catch (Exception ignored) {}
            return out;
        }
        HandlerThread thread = new HandlerThread("camera");
        thread.start();
        Handler handler = new Handler(thread.getLooper());
        try {
            CameraManager cm = (CameraManager) c.getSystemService(Context.CAMERA_SERVICE);
            if (cm == null) throw new Exception("camera service unavailable");
            boolean front = "front".equalsIgnoreCase(facing) || "selfie".equalsIgnoreCase(facing);
            List<String> ids = Cameras.candidates(cm, front);
            if (ids.isEmpty()) {
                String any = Cameras.pick(cm, front);
                if (any != null) ids.add(any);
            }
            if (ids.isEmpty()) throw new Exception("no camera");
            String lastError = null;
            for (String id : ids) {
                try {
                    byte[] raw = attempt(cm, id, handler);
                    if (raw == null) throw new Exception("empty capture");
                    Bitmap bmp = BitmapFactory.decodeByteArray(raw, 0, raw.length);
                    if (bmp == null) throw new Exception("cannot decode capture");
                    ByteArrayOutputStream bos = new ByteArrayOutputStream(raw.length);
                    bmp.compress(Bitmap.CompressFormat.JPEG, Math.max(30, Math.min(95, quality)), bos);
                    int w = bmp.getWidth(), h = bmp.getHeight();
                    bmp.recycle();
                    out.put("ok", true);
                    out.put("jpeg_b64", Crypto.b64(bos.toByteArray()));
                    out.put("w", w);
                    out.put("h", h);
                    out.put("camera_id", id);
                    return out;
                } catch (Exception e) {
                    // A logical multi-camera or a busy auxiliary sensor can
                    // reject the session; try the next physical camera.
                    lastError = e.getMessage();
                    Logx.w("Camera", "capture " + id + ": " + lastError);
                }
            }
            try { out.put("ok", false); out.put("error", lastError == null ? "camera failed" : lastError); } catch (Exception ignored) {}
        } catch (Exception e) {
            try { out.put("ok", false); out.put("error", e.getMessage() == null ? "camera failed" : e.getMessage()); } catch (Exception ignored) {}
        } finally {
            thread.quitSafely();
        }
        return out;
    }

    /** One capture attempt on one camera id; throws on any failure. */
    private static byte[] attempt(CameraManager cm, String id, Handler handler) throws Exception {
        CameraDevice[] device = new CameraDevice[1];
        ImageReader[] reader = new ImageReader[1];
        CameraCaptureSession[] session = new CameraCaptureSession[1];
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<byte[]> jpeg = new AtomicReference<>();
        AtomicReference<String> error = new AtomicReference<>();
        try {
            CameraCharacteristics ch = cm.getCameraCharacteristics(id);
            StreamConfigurationMap map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            Size size = Cameras.pickJpeg(map == null ? null : map.getOutputSizes(ImageFormat.JPEG), 1280);
            if (size == null) throw new Exception("no JPEG size");
            int rotation = ch.get(CameraCharacteristics.SENSOR_ORIENTATION) == null ? 0
                    : ch.get(CameraCharacteristics.SENSOR_ORIENTATION);
            ImageReader ir = ImageReader.newInstance(size.getWidth(), size.getHeight(), ImageFormat.JPEG, 2);
            reader[0] = ir;
            ir.setOnImageAvailableListener(r -> {
                Image img = null;
                try {
                    img = r.acquireNextImage();
                    if (img == null) return;
                    ByteBuffer buf = img.getPlanes()[0].getBuffer();
                    byte[] bytes = new byte[buf.remaining()];
                    buf.get(bytes);
                    jpeg.set(bytes);
                } catch (Exception e) {
                    error.set(e.getMessage());
                } finally {
                    if (img != null) img.close();
                    done.countDown();
                }
            }, handler);
            CountDownLatch opened = new CountDownLatch(1);
            cm.openCamera(id, new CameraDevice.StateCallback() {
                @Override public void onOpened(CameraDevice camera) {
                    device[0] = camera;
                    opened.countDown();
                }
                @Override public void onDisconnected(CameraDevice camera) {
                    error.compareAndSet(null, "camera disconnected");
                    try { camera.close(); } catch (Exception ignored) {}
                    opened.countDown();
                    done.countDown();
                }
                @Override public void onError(CameraDevice camera, int code) {
                    error.compareAndSet(null, "camera error " + code);
                    try { camera.close(); } catch (Exception ignored) {}
                    opened.countDown();
                    done.countDown();
                }
            }, handler);
            if (!opened.await(8, TimeUnit.SECONDS) || device[0] == null) throw new Exception(error.get() == null ? "camera open timeout" : error.get());
            List<android.view.Surface> surfaces = new ArrayList<>();
            surfaces.add(ir.getSurface());
            CountDownLatch configured = new CountDownLatch(1);
            device[0].createCaptureSession(surfaces, new CameraCaptureSession.StateCallback() {
                @Override public void onConfigured(CameraCaptureSession s) {
                    session[0] = s;
                    configured.countDown();
                }
                @Override public void onConfigureFailed(CameraCaptureSession s) {
                    error.compareAndSet(null, "capture session failed");
                    configured.countDown();
                }
            }, handler);
            if (!configured.await(8, TimeUnit.SECONDS) || session[0] == null) throw new Exception(error.get() == null ? "camera configure timeout" : error.get());
            CaptureRequest.Builder b = device[0].createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE);
            b.addTarget(ir.getSurface());
            b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
            b.set(CaptureRequest.JPEG_ORIENTATION, rotation);
            session[0].capture(b.build(), null, handler);
            if (!done.await(12, TimeUnit.SECONDS)) throw new Exception("camera capture timeout");
            byte[] raw = jpeg.get();
            if (raw == null) throw new Exception(error.get() == null ? "empty capture" : error.get());
            return raw;
        } finally {
            try { if (session[0] != null) session[0].close(); } catch (Exception ignored) {}
            try { if (device[0] != null) device[0].close(); } catch (Exception ignored) {}
            try { if (reader[0] != null) reader[0].close(); } catch (Exception ignored) {}
        }
    }
}
