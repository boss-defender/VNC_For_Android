package com.vncguard.agent;

import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.ImageFormat;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.hardware.display.DisplayManager;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.Size;
import android.view.Display;
import android.view.Surface;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Camera-render: keep one Camera2 session open and capture a JPEG every N
 * seconds (0.1 s .. 24 h), sending it as a normal T_SCREEN frame so the
 * browser shows front/back camera frames like the screenshot render.
 *
 * The camera stays open between frames: reopening it for every shot costs
 * ~0.5-1 s, which would make a 0.5 s interval impossible and drain the
 * battery through repeated HAL starts.
 */
public final class CameraRender {
    private static final int DEFAULT_QUALITY = 60;
    private static final int DEFAULT_MAX_WIDTH = 960;
    /** Close the camera this long after the last link goes away. */
    private static final long IDLE_STOP_MS = 60000;

    private final AgentService service;
    private final Context app;
    private final HandlerThread thread;
    private final Handler handler;
    private final Object lock = new Object();
    private final Map<String, Link> links = new LinkedHashMap<>();
    private final AtomicBoolean capturing = new AtomicBoolean(false);

    private CameraDevice device;
    private CameraCaptureSession session;
    private ImageReader reader;
    private ImageReader previewReader;
    private CaptureRequest.Builder previewRequest;
    private String cameraId;
    private int sensorOrientation;
    private boolean front;
    private int frameW;
    private int frameH;
    private long intervalMs = 1000;
    private int quality = DEFAULT_QUALITY;
    private int maxWidth = DEFAULT_MAX_WIDTH;
    private volatile boolean running;
    private long seq;
    private long nextAt;
    private long captureAt;
    /** True while this class holds the camera foreground-service type. */
    private boolean fgsCameraHeld;
    private final Runnable tick = this::tick;
    private final Runnable idleStop = () -> {
        synchronized (lock) {
            if (links.isEmpty()) stopCameraLocked();
        }
    };

    public CameraRender(AgentService service) {
        this.service = service;
        this.app = service.getApplicationContext();
        this.thread = new HandlerThread("camera-render");
        this.thread.start();
        this.handler = new Handler(thread.getLooper());
    }

    public boolean isRunning() {
        return running;
    }

    // ------------------------------------------------------------------ start
    public JSONObject start(Link link, JSONObject args) {
        JSONObject out = new JSONObject();
        try {
            if (link == null) throw new Exception("no link");
            if (app.checkSelfPermission(android.Manifest.permission.CAMERA)
                    != PackageManager.PERMISSION_GRANTED) {
                throw new Exception("camera permission not granted");
            }
            String want = args.optString("facing", "back");
            boolean wantFront = "front".equalsIgnoreCase(want) || "selfie".equalsIgnoreCase(want);
            long interval = args.optLong("interval_ms", 1000);
            interval = Math.max(100, Math.min(86400000L, interval));
            int q = Math.max(20, Math.min(95, args.optInt("quality", DEFAULT_QUALITY)));
            int mw = Math.max(240, Math.min(1920, args.optInt("max_width", DEFAULT_MAX_WIDTH)));

            synchronized (lock) {
                handler.removeCallbacks(idleStop);
                boolean sameSource = running && device != null && wantFront == front;
                if (!sameSource) {
                    stopCameraLocked();
                    openCameraLocked(wantFront, mw);
                    // Android 11+ requires the camera foreground-service
                    // type for background camera access; without it some
                    // OEMs (HyperOS) deliver black frames or errors even
                    // though the CAMERA permission itself was granted.
                    if (!fgsCameraHeld) {
                        service.addForegroundType(
                                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA);
                        fgsCameraHeld = true;
                    }
                }
                intervalMs = interval;
                quality = q;
                maxWidth = mw;
                links.put(link.id(), link);
                running = true;
                if (sameSource) {
                    out.put("already", true);
                } else {
                    // Give the preview stream a moment to converge AE/AWB;
                    // capturing at once gives one dark or blown-out frame.
                    nextAt = SystemClock.elapsedRealtime() + 600;
                    handler.postDelayed(tick, 600);
                }
                out.put("ok", true);
                out.put("mode", "camera");
                out.put("facing", front ? "front" : "back");
                out.put("interval_ms", intervalMs);
                out.put("quality", quality);
                out.put("max_width", maxWidth);
                out.put("w", frameW);
                out.put("h", frameH);
            }
        } catch (Exception e) {
            synchronized (lock) {
                stopCameraLocked();
            }
            try {
                out.put("ok", false);
                out.put("error", e.getMessage() == null ? "camera render failed" : e.getMessage());
            } catch (Exception ignored) {}
        }
        return out;
    }

    public JSONObject stop(Link link) {
        JSONObject out = new JSONObject();
        try {
            synchronized (lock) {
                if (link != null) links.remove(link.id());
                if (links.isEmpty()) stopCameraLocked();
            }
            out.put("ok", true);
        } catch (Exception ignored) {}
        return out;
    }

    public void stopAll() {
        synchronized (lock) {
            links.clear();
            stopCameraLocked();
        }
    }

    public void linkLost(Link link) {
        if (link == null) return;
        synchronized (lock) {
            links.remove(link.id());
            if (links.isEmpty() && running) {
                handler.removeCallbacks(idleStop);
                handler.postDelayed(idleStop, IDLE_STOP_MS);
            }
        }
    }

    public JSONObject info() {
        JSONObject o = new JSONObject();
        try {
            o.put("on", running);
            o.put("facing", front ? "front" : "back");
            o.put("interval_ms", intervalMs);
            o.put("w", frameW);
            o.put("h", frameH);
            o.put("subscribers", links.size());
        } catch (Exception ignored) {}
        return o;
    }

    // ----------------------------------------------------------------- camera
    private void openCameraLocked(boolean wantFront, int mw) throws Exception {
        CameraManager cm = (CameraManager) app.getSystemService(Context.CAMERA_SERVICE);
        if (cm == null) throw new Exception("camera service unavailable");
        List<String> ids = Cameras.candidates(cm, wantFront);
        if (ids.isEmpty()) {
            String any = Cameras.pick(cm, wantFront);
            if (any != null) ids.add(any);
        }
        if (ids.isEmpty()) throw new Exception("no camera");
        String lastError = null;
        for (String id : ids) {
            // Preview+JPEG keeps 3A converged; JPEG-only is the fallback for
            // HALs that reject that stream combination on this sensor
            // (common on logical multi-cameras). Physical cameras are
            // tried first via Cameras.candidates().
            for (boolean withPreview : new boolean[]{true, false}) {
                try {
                    tryOpenLocked(cm, id, wantFront, mw, withPreview);
                    return;
                } catch (Exception e) {
                    lastError = id + ": " + e.getMessage();
                    Logx.w("Camera", "render open failed " + lastError);
                    closeCameraOnlyLocked();
                }
            }
        }
        throw new Exception(lastError == null ? "no camera" : lastError);
    }

    private void tryOpenLocked(CameraManager cm, String id, boolean wantFront, int mw,
                                boolean withPreview) throws Exception {
        CameraCharacteristics ch = cm.getCameraCharacteristics(id);
        StreamConfigurationMap map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        Size size = Cameras.pickJpeg(map == null ? null : map.getOutputSizes(ImageFormat.JPEG), mw);
        if (size == null) throw new Exception("no JPEG size");
        Integer so = ch.get(CameraCharacteristics.SENSOR_ORIENTATION);
        sensorOrientation = so == null ? 0 : so;
        frameW = size.getWidth();
        frameH = size.getHeight();
        cameraId = id;

        ImageReader ir = ImageReader.newInstance(size.getWidth(), size.getHeight(),
                ImageFormat.JPEG, 2);
        ir.setOnImageAvailableListener(this::onImage, handler);
        reader = ir;

        Size pv = null;
        if (withPreview) {
            // A repeating preview stream is what keeps AE/AWB/AF alive
            // between still captures. Without it the 3A state freezes at
            // the first scene and a jump to bright light gives white
            // frames (dark gives black).
            pv = Cameras.pickPreview(map == null ? null : map.getOutputSizes(ImageFormat.YUV_420_888));
            ImageReader pr = ImageReader.newInstance(pv.getWidth(), pv.getHeight(),
                    ImageFormat.YUV_420_888, 3);
            pr.setOnImageAvailableListener(this::drainPreview, handler);
            previewReader = pr;
        }

        final CountDownLatch opened = new CountDownLatch(1);
        final String[] error = new String[1];
        cm.openCamera(id, new CameraDevice.StateCallback() {
            @Override public void onOpened(CameraDevice camera) {
                device = camera;
                opened.countDown();
            }
            @Override public void onDisconnected(CameraDevice camera) {
                error[0] = "camera disconnected";
                try { camera.close(); } catch (Exception ignored) {}
                opened.countDown();
            }
            @Override public void onError(CameraDevice camera, int code) {
                error[0] = "camera error " + code;
                try { camera.close(); } catch (Exception ignored) {}
                opened.countDown();
            }
        }, handler);
        if (!opened.await(8, TimeUnit.SECONDS) || device == null) {
            throw new Exception(error[0] == null ? "camera open timeout" : error[0]);
        }

        final CountDownLatch configured = new CountDownLatch(1);
        List<Surface> surfaces = new ArrayList<>();
        if (previewReader != null) surfaces.add(previewReader.getSurface());
        surfaces.add(ir.getSurface());
        device.createCaptureSession(surfaces, new CameraCaptureSession.StateCallback() {
            @Override public void onConfigured(CameraCaptureSession s) {
                session = s;
                configured.countDown();
            }
            @Override public void onConfigureFailed(CameraCaptureSession s) {
                error[0] = "camera session failed";
                configured.countDown();
            }
        }, handler);
        if (!configured.await(8, TimeUnit.SECONDS) || session == null) {
            throw new Exception(error[0] == null ? "camera configure timeout" : error[0]);
        }
        front = wantFront;
        if (previewReader != null) startPreviewLocked();
        Logx.d("Camera", "render " + size.getWidth() + "x" + size.getHeight()
                + (pv == null ? "" : " preview " + pv.getWidth() + "x" + pv.getHeight())
                + (front ? " front" : " back") + " id=" + id + " every " + intervalMs + " ms");
    }

    /** Continuous 3A: AE on, AWB auto, AF continuous, drained YUV surface. */
    private void startPreviewLocked() {
        try {
            if (session == null || previewReader == null) return;
            CaptureRequest.Builder b = device.createCaptureRequest(
                    CameraDevice.TEMPLATE_PREVIEW);
            b.addTarget(previewReader.getSurface());
            b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO);
            b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON);
            b.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO);
            b.set(CaptureRequest.CONTROL_AF_MODE,
                    CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
            b.set(CaptureRequest.CONTROL_AE_ANTIBANDING_MODE,
                    CaptureRequest.CONTROL_AE_ANTIBANDING_MODE_AUTO);
            previewRequest = b;
            session.setRepeatingRequest(b.build(), null, handler);
        } catch (Exception e) {
            Logx.w("Camera", "preview: " + e.getMessage());
        }
    }

    /** Preview frames are only there to drive 3A; drop them immediately. */
    private void drainPreview(ImageReader r) {
        try {
            Image img = r.acquireNextImage();
            if (img != null) img.close();
        } catch (Exception ignored) {}
    }

    private void stopCameraLocked() {
        running = false;
        links.clear();
        handler.removeCallbacks(tick);
        handler.removeCallbacks(idleStop);
        try {
            if (session != null) session.close();
        } catch (Exception ignored) {}
        session = null;
        try {
            if (device != null) device.close();
        } catch (Exception ignored) {}
        device = null;
        try {
            if (reader != null) reader.close();
        } catch (Exception ignored) {}
        reader = null;
        try {
            if (previewReader != null) previewReader.close();
        } catch (Exception ignored) {}
        previewReader = null;
        previewRequest = null;
        capturing.set(false);
        if (fgsCameraHeld) {
            fgsCameraHeld = false;
            try {
                service.removeForegroundType(
                        android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA);
            } catch (Exception ignored) {}
        }
    }

    /** Close a half-open camera after a failed open attempt (retry helper). */
    private void closeCameraOnlyLocked() {
        handler.removeCallbacks(tick);
        try { if (session != null) session.close(); } catch (Exception ignored) {}
        session = null;
        try { if (device != null) device.close(); } catch (Exception ignored) {}
        device = null;
        try { if (reader != null) reader.close(); } catch (Exception ignored) {}
        reader = null;
        try { if (previewReader != null) previewReader.close(); } catch (Exception ignored) {}
        previewReader = null;
        previewRequest = null;
        capturing.set(false);
    }

    // ------------------------------------------------------------------ frames
    private void tick() {
        if (!running) return;
        long now = SystemClock.elapsedRealtime();
        if (now < nextAt) {
            handler.postDelayed(tick, Math.max(1, nextAt - now));
            return;
        }
        CameraCaptureSession s = session;
        if (s == null) return;
        if (capturing.getAndSet(true)) {
            // The previous capture is still in flight (slow camera); try
            // again shortly instead of queueing requests without bound.
            if (now - captureAt > Math.max(5000, intervalMs * 2)) capturing.set(false);
            handler.postDelayed(tick, 100);
            return;
        }
        captureAt = now;
        try {
            CaptureRequest.Builder b = device.createCaptureRequest(
                    CameraDevice.TEMPLATE_STILL_CAPTURE);
            b.addTarget(reader.getSurface());
            b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO);
            b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON);
            b.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO);
            b.set(CaptureRequest.CONTROL_AF_MODE,
                    CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
            // The scene may have changed since the last frame: run a fresh AE
            // precapture before the JPEG instead of reusing stale exposure.
            b.set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER,
                    CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_START);
            b.set(CaptureRequest.JPEG_ORIENTATION, jpegRotation());
            s.capture(b.build(), null, handler);
        } catch (Exception e) {
            capturing.set(false);
            Logx.w("Camera", "capture: " + e.getMessage());
        }
        nextAt = now + intervalMs;
        handler.postDelayed(tick, intervalMs);
    }

    private void onImage(ImageReader r) {
        Image img = null;
        try {
            img = r.acquireNextImage();
            if (img == null) return;
            ByteBuffer buf = img.getPlanes()[0].getBuffer();
            byte[] raw = new byte[buf.remaining()];
            buf.get(raw);
            img.close();
            img = null;
            capturing.set(false);
            if (!running) return;
            Bitmap bmp = BitmapFactory.decodeByteArray(raw, 0, raw.length);
            if (bmp == null) return;
            int w = bmp.getWidth();
            int h = bmp.getHeight();
            if (w > maxWidth) {
                double sc = (double) maxWidth / w;
                int tw = Math.max(2, (int) (w * sc));
                int th = Math.max(2, (int) (h * sc));
                Bitmap scaled = Bitmap.createScaledBitmap(bmp, tw, th, true);
                if (scaled != bmp) bmp.recycle();
                bmp = scaled;
                w = tw;
                h = th;
            }
            ByteArrayOutputStream bos = new ByteArrayOutputStream(64 * 1024);
            bmp.compress(Bitmap.CompressFormat.JPEG, quality, bos);
            bmp.recycle();
            bmp = null;
            byte[] jpeg = bos.toByteArray();
            long mySeq;
            synchronized (lock) {
                mySeq = ++seq;
            }
            byte[] payload = new byte[20 + jpeg.length];
            writeInt(payload, 0, (int) mySeq);
            writeInt(payload, 4, w);
            writeInt(payload, 8, h);
            writeLong(payload, 12, System.currentTimeMillis());
            System.arraycopy(jpeg, 0, payload, 20, jpeg.length);
            List<Link> targets;
            synchronized (lock) {
                targets = new ArrayList<>(links.values());
            }
            for (Link l : targets) {
                if (l != null && l.isReady()) l.send(Wire.T_SCREEN, payload, true);
            }
        } catch (Exception e) {
            Logx.w("Camera", "frame: " + e.getMessage());
        } finally {
            if (img != null) {
                try { img.close(); } catch (Exception ignored) {}
            }
            capturing.set(false);
        }
    }

    /** Standard Camera2 JPEG rotation for the current display orientation. */
    private int jpegRotation() {
        int degrees = 0;
        try {
            DisplayManager dm = (DisplayManager) app.getSystemService(Context.DISPLAY_SERVICE);
            Display d = dm == null ? null : dm.getDisplay(Display.DEFAULT_DISPLAY);
            if (d != null) {
                switch (d.getRotation()) {
                    case Surface.ROTATION_90: degrees = 90; break;
                    case Surface.ROTATION_180: degrees = 180; break;
                    case Surface.ROTATION_270: degrees = 270; break;
                    default: degrees = 0; break;
                }
            }
        } catch (Exception ignored) {}
        if (front) return (sensorOrientation + degrees) % 360;
        return (sensorOrientation - degrees + 360) % 360;
    }

    // ------------------------------------------------------------------ pick
    private static String pick(CameraManager cm, boolean wantFront) throws CameraAccessException {
        String fallback = null;
        for (String id : cm.getCameraIdList()) {
            CameraCharacteristics ch = cm.getCameraCharacteristics(id);
            Integer lens = ch.get(CameraCharacteristics.LENS_FACING);
            if (fallback == null) fallback = id;
            int want = wantFront ? CameraCharacteristics.LENS_FACING_FRONT
                    : CameraCharacteristics.LENS_FACING_BACK;
            if (lens != null && lens == want) return id;
        }
        return fallback;
    }

    /** Small YUV size for the 3A preview stream (only metering matters). */
    private static Size pickPreviewSize(Size[] sizes) {
        if (sizes == null || sizes.length == 0) return new Size(640, 480);
        List<Size> list = new ArrayList<>(Arrays.asList(sizes));
        list.sort(Comparator.comparingInt(
                s -> Math.abs(Math.max(s.getWidth(), s.getHeight()) - 640)));
        return list.get(0);
    }

    /** JPEG size closest to maxWidth (never above 1920 on the long edge). */
    private static Size pickSize(Size[] sizes, int maxWidth) {        if (sizes == null || sizes.length == 0) return null;
        List<Size> list = new ArrayList<>(Arrays.asList(sizes));
        list.sort(Comparator.comparingInt(
                s -> Math.abs(Math.max(s.getWidth(), s.getHeight()) - maxWidth)));
        for (Size s : list) {
            if (Math.max(s.getWidth(), s.getHeight()) <= 1920) return s;
        }
        return list.get(0);
    }

    private static void writeInt(byte[] b, int off, int v) {
        b[off] = (byte) (v >>> 24);
        b[off + 1] = (byte) (v >>> 16);
        b[off + 2] = (byte) (v >>> 8);
        b[off + 3] = (byte) v;
    }

    private static void writeLong(byte[] b, int off, long v) {
        for (int i = 0; i < 8; i++) b[off + i] = (byte) (v >>> (56 - 8 * i));
    }
}
