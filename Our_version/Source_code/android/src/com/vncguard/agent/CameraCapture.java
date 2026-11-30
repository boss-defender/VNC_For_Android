package com.vncguard.agent;

import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.ImageFormat;
import android.graphics.Matrix;
import android.hardware.camera2.CameraAccessException;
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
import java.util.Arrays;
import java.util.Comparator;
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
        CameraDevice[] device = new CameraDevice[1];
        ImageReader[] reader = new ImageReader[1];
        CameraCaptureSession[] session = new CameraCaptureSession[1];
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<byte[]> jpeg = new AtomicReference<>();
        AtomicReference<String> error = new AtomicReference<>();
        try {
            CameraManager cm = (CameraManager) c.getSystemService(Context.CAMERA_SERVICE);
            String id = pick(cm, facing);
            if (id == null) throw new Exception("no camera");
            CameraCharacteristics ch = cm.getCameraCharacteristics(id);
            StreamConfigurationMap map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            Size size = pickSize(map == null ? null : map.getOutputSizes(ImageFormat.JPEG));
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
        } catch (Exception e) {
            try { out.put("ok", false); out.put("error", e.getMessage() == null ? "camera failed" : e.getMessage()); } catch (Exception ignored) {}
        } finally {
            try { if (session[0] != null) session[0].close(); } catch (Exception ignored) {}
            try { if (device[0] != null) device[0].close(); } catch (Exception ignored) {}
            try { if (reader[0] != null) reader[0].close(); } catch (Exception ignored) {}
            thread.quitSafely();
        }
        return out;
    }

    private static String pick(CameraManager cm, String facing) throws CameraAccessException {
        boolean front = "front".equalsIgnoreCase(facing) || "selfie".equalsIgnoreCase(facing);
        String fallback = null;
        for (String id : cm.getCameraIdList()) {
            CameraCharacteristics ch = cm.getCameraCharacteristics(id);
            Integer lens = ch.get(CameraCharacteristics.LENS_FACING);
            if (fallback == null) fallback = id;
            if (lens != null && lens == (front ? CameraCharacteristics.LENS_FACING_FRONT : CameraCharacteristics.LENS_FACING_BACK)) {
                return id;
            }
        }
        return fallback;
    }

    private static Size pickSize(Size[] sizes) {
        if (sizes == null || sizes.length == 0) return null;
        List<Size> list = new ArrayList<>(Arrays.asList(sizes));
        list.sort(Comparator.comparingInt(s -> Math.abs(Math.max(s.getWidth(), s.getHeight()) - 1280)));
        for (Size s : list) {
            long px = (long) s.getWidth() * s.getHeight();
            if (px <= 1920L * 1080L) return s;
        }
        return list.get(0);
    }
}
