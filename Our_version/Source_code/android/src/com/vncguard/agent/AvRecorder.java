package com.vncguard.agent;

import android.content.Context;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.MediaRecorder;
import android.os.Environment;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.Size;
import android.view.Surface;

import org.json.JSONObject;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Camera + microphone video recording: a real MP4 (H.264 video, AAC audio)
 * written to Movies/VNCGuard. MediaRecorder owns the camera surface and the
 * microphone for the duration, so CameraRender and MicCapture are stopped
 * first; the browser shows the last preview frame and a recording state.
 *
 * Only one recording can exist at a time. stop() asks the recording thread to
 * finish early; the file is always finalised and returned by record().
 */
public final class AvRecorder {
    private static final int MAX_WIDTH = 1280;
    private static final long MAX_SECONDS = 600;

    private static final Object GLOBAL = new Object();
    private static AvRecorder active;

    private final AgentService service;
    private final Context app;
    private final HandlerThread thread;
    private final Handler handler;

    private volatile boolean stopRequested;
    private volatile boolean recording;

    private MediaRecorder recorder;
    private CameraDevice device;
    private CameraCaptureSession session;
    private int videoW, videoH;
    private String path;
    private long startedAt;

    public AvRecorder(AgentService service) {
        this.service = service;
        this.app = service.getApplicationContext();
        this.thread = new HandlerThread("av-recorder");
        this.thread.start();
        this.handler = new Handler(thread.getLooper());
    }

    // ----------------------------------------------------------------- record
    public JSONObject record(Link link, JSONObject args) {
        JSONObject out = new JSONObject();
        synchronized (GLOBAL) {
            if (active != null) {
                try {
                    out.put("ok", false);
                    out.put("error", "a recording is already running");
                } catch (Exception ignored) {}
                return out;
            }
            active = this;
        }
        stopRequested = false;
        try {
            if (app.checkSelfPermission(android.Manifest.permission.CAMERA)
                    != PackageManager.PERMISSION_GRANTED) {
                throw new Exception("camera permission not granted");
            }
            if (app.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                    != PackageManager.PERMISSION_GRANTED) {
                throw new Exception("microphone permission not granted");
            }
            String want = args.optString("facing", "back");
            boolean front = "front".equalsIgnoreCase(want) || "selfie".equalsIgnoreCase(want);
            double seconds = args.optDouble("seconds", 5);
            if (seconds <= 0) seconds = 5;
            seconds = Math.min(seconds, MAX_SECONDS);
            int maxWidth = Math.max(320, Math.min(1920, args.optInt("max_width", MAX_WIDTH)));

            service.addForegroundType(ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
                    | ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
            try {
                File file = openOutput();
                openCamera(front, maxWidth, file);
                recording = true;
                startedAt = SystemClock.elapsedRealtime();
                emitState(link, true, front, seconds);

                long endAt = startedAt + (long) (seconds * 1000);
                while (!stopRequested && SystemClock.elapsedRealtime() < endAt) {
                    try { Thread.sleep(100); } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
                long recordedMs = SystemClock.elapsedRealtime() - startedAt;
                stopInternal();
                recording = false;

                long size = file.length();
                if (size <= 0) throw new Exception("the encoder wrote no data");
                out.put("ok", true);
                out.put("path", file.getAbsolutePath());
                out.put("name", file.getName());
                out.put("size", size);
                out.put("seconds", Math.round(recordedMs / 100.0) / 10.0);
                out.put("facing", front ? "front" : "back");
                out.put("w", videoW);
                out.put("h", videoH);
                out.put("mime", "video/mp4");
            } finally {
                service.removeForegroundType(ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
                        | ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
                emitState(link, false, false, 0);
            }
        } catch (Exception e) {
            stopInternal();
            recording = false;
            try {
                out.put("ok", false);
                out.put("error", e.getMessage() == null ? "recording failed" : e.getMessage());
            } catch (Exception ignored) {}
        } finally {
            synchronized (GLOBAL) {
                if (active == this) active = null;
            }
        }
        return out;
    }

    /** Ask the active recording to stop early; the recording thread finalises. */
    public JSONObject stop() {
        JSONObject out = new JSONObject();
        AvRecorder r;
        synchronized (GLOBAL) {
            r = active;
        }
        try {
            if (r != null) r.stopRequested = true;
            out.put("ok", true);
            out.put("stopping", r != null);
        } catch (Exception ignored) {}
        return out;
    }

    public boolean isRecording() {
        return recording;
    }

    public void shutdown() {
        stop();
        try { thread.quitSafely(); } catch (Exception ignored) {}
    }

    // ------------------------------------------------------------------ setup
    private File openOutput() throws Exception {
        String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date());
        String name = "video-" + stamp + ".mp4";
        List<File> dirs = new ArrayList<>();
        dirs.add(new File(Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_MOVIES), "VNCGuard"));
        File ext = app.getExternalFilesDir(Environment.DIRECTORY_MOVIES);
        if (ext != null) dirs.add(ext);
        dirs.add(new File(app.getCacheDir(), "video"));
        for (File dir : dirs) {
            try {
                if (!dir.isDirectory() && !dir.mkdirs()) continue;
                File f = new File(dir, name);
                if (f.createNewFile() && f.canWrite()) return f;
            } catch (Exception ignored) {}
        }
        throw new Exception("no writable folder for the video");
    }

    private void openCamera(boolean front, int maxWidth, File file) throws Exception {
        CameraManager cm = (CameraManager) app.getSystemService(Context.CAMERA_SERVICE);
        if (cm == null) throw new Exception("camera service unavailable");
        java.util.List<String> ids = Cameras.candidates(cm, front);
        if (ids.isEmpty()) {
            String any = Cameras.pick(cm, front);
            if (any != null) ids.add(any);
        }
        if (ids.isEmpty()) throw new Exception("no camera");
        String lastError = null;
        for (String id : ids) {
            try {
                tryOpen(cm, id, front, maxWidth, file);
                return;
            } catch (Exception e) {
                lastError = id + ": " + e.getMessage();
                Logx.w("AV", "record open failed " + lastError);
                stopInternal();
                // stopInternal() asks the recording loop to stop; a retry
                // must clear that, and the next recorder needs a clean file.
                stopRequested = false;
                try { if (path != null) new File(path).delete(); } catch (Exception ignored) {}
            }
        }
        throw new Exception(lastError == null ? "no camera" : lastError);
    }

    private void tryOpen(CameraManager cm, String id, boolean front, int maxWidth, File file) throws Exception {
        CameraCharacteristics ch = cm.getCameraCharacteristics(id);
        StreamConfigurationMap map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        Size size = Cameras.pickRecorder(map == null ? null : map.getOutputSizes(MediaRecorder.class), maxWidth);
        if (size == null) throw new Exception("no video size");
        Integer so = ch.get(CameraCharacteristics.SENSOR_ORIENTATION);
        int sensor = so == null ? 0 : so;

        videoW = size.getWidth();
        videoH = size.getHeight();
        path = file.getAbsolutePath();

        MediaRecorder r = new MediaRecorder();
        recorder = r;
        r.setVideoSource(MediaRecorder.VideoSource.SURFACE);
        r.setAudioSource(MediaRecorder.AudioSource.MIC);
        r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
        r.setOutputFile(path);
        r.setVideoSize(size.getWidth(), size.getHeight());
        r.setVideoFrameRate(30);
        r.setVideoEncodingBitRate(videoBitrate(size));
        r.setVideoEncoder(MediaRecorder.VideoEncoder.H264);
        r.setAudioChannels(1);
        r.setAudioSamplingRate(16000);
        r.setAudioEncodingBitRate(64000);
        r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
        r.setOrientationHint(front ? (sensor + displayDegrees()) % 360
                : (sensor - displayDegrees() + 360) % 360);
        r.prepare();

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

        Surface videoSurface = r.getSurface();
        final CountDownLatch configured = new CountDownLatch(1);
        final boolean[] ok = new boolean[1];
        List<Surface> surfaces = new ArrayList<>();
        surfaces.add(videoSurface);
        device.createCaptureSession(surfaces, new CameraCaptureSession.StateCallback() {
            @Override public void onConfigured(CameraCaptureSession s) {
                session = s;
                ok[0] = true;
                configured.countDown();
            }
            @Override public void onConfigureFailed(CameraCaptureSession s) {
                configured.countDown();
            }
        }, handler);
        if (!configured.await(8, TimeUnit.SECONDS) || !ok[0]) {
            throw new Exception("camera session failed");
        }
        CaptureRequest.Builder b = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD);
        b.addTarget(videoSurface);
        b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO);
        b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON);
        session.setRepeatingRequest(b.build(), null, handler);
        r.start();
    }

    private void stopInternal() {
        stopRequested = true;
        recording = false;
        try { if (session != null) session.stopRepeating(); } catch (Exception ignored) {}
        try { if (session != null) session.close(); } catch (Exception ignored) {}
        session = null;
        try { if (device != null) device.close(); } catch (Exception ignored) {}
        device = null;
        MediaRecorder r = recorder;
        recorder = null;
        if (r != null) {
            try { r.stop(); } catch (Exception ignored) {}
            try { r.reset(); } catch (Exception ignored) {}
            try { r.release(); } catch (Exception ignored) {}
        }
    }

    // ------------------------------------------------------------------ utils
    private void emitState(Link link, boolean on, boolean front, double seconds) {
        try {
            JSONObject d = new JSONObject();
            d.put("on", on);
            d.put("mode", "video");
            if (on) {
                d.put("facing", front ? "front" : "back");
                d.put("seconds", seconds);
                d.put("w", videoW);
                d.put("h", videoH);
            }
            JSONObject o = new JSONObject();
            o.put("t", "event");
            o.put("event", "av_state");
            o.put("data", d);
            if (link != null) link.sendJson(o);
        } catch (Exception ignored) {}
    }

    private int displayDegrees() {
        try {
            android.hardware.display.DisplayManager dm =
                    (android.hardware.display.DisplayManager)
                            app.getSystemService(Context.DISPLAY_SERVICE);
            android.view.Display d = dm == null ? null
                    : dm.getDisplay(android.view.Display.DEFAULT_DISPLAY);
            if (d != null) {
                switch (d.getRotation()) {
                    case Surface.ROTATION_90: return 90;
                    case Surface.ROTATION_180: return 180;
                    case Surface.ROTATION_270: return 270;
                    default: return 0;
                }
            }
        } catch (Exception ignored) {}
        return 0;
    }

    private static int videoBitrate(Size s) {
        long pixels = (long) s.getWidth() * s.getHeight();
        long bps = pixels * 30L / 8L;
        return (int) Math.max(2_000_000L, Math.min(12_000_000L, bps));
    }

    private static Size pickSize(Size[] sizes, int maxWidth) {
        if (sizes == null) return null;
        Size best = null;
        for (Size s : sizes) {
            if (s.getWidth() > maxWidth) continue;
            if (best == null || s.getWidth() * s.getHeight() > best.getWidth() * best.getHeight()) {
                best = s;
            }
        }
        if (best == null) {
            for (Size s : sizes) {
                if (best == null || s.getWidth() < best.getWidth()) best = s;
            }
        }
        return best;
    }

    private static String pick(CameraManager cm, boolean front) throws Exception {
        String fallback = null;
        for (String id : cm.getCameraIdList()) {
            CameraCharacteristics ch = cm.getCameraCharacteristics(id);
            Integer facing = ch.get(CameraCharacteristics.LENS_FACING);
            if (facing == null) continue;
            boolean f = facing == CameraCharacteristics.LENS_FACING_FRONT;
            if (f == front) return id;
            if (fallback == null) fallback = id;
        }
        return fallback;
    }
}
