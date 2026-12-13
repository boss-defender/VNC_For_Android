package com.vncguard.agent;

import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.view.Display;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * MediaProjection -> ImageReader -> scaled JPEG -> T_SCREEN frames.
 *
 * Credit flow control: each subscriber has at most 2 frames in flight.  When
 * the controller acks a frame the credit is returned.  If no credit is
 * available the frame is dropped, so the stream always shows "now" instead of
 * a growing queue (the 5-10 s lag defect in the old project).
 */
public final class ScreenStreamer {
    /** Frames in flight per subscriber. 4 (was 2) pipelines better over
     *  high-RTT links (Funnel/VPN ~400 ms) at the same latency: the
     *  controller acks every frame it accepts, so the window only bounds
     *  how far ahead the phone may run, never the displayed age. */
    public static final int WINDOW = 4;
    private static final int DEFAULT_FPS = 10;
    private static final int DEFAULT_QUALITY = 55;
    private static final int DEFAULT_MAX_WIDTH = 960;
    /** Keep the projection alive this long after the last link drops, so a
     *  quick reconnect resumes the stream without a new consent dialog. */
    private static final long IDLE_STOP_MS = 90000;

    private final AgentService service;
    private final Context app;
    private final MediaProjectionManager mpm;
    private final HandlerThread thread;
    private final Handler handler;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final Map<String, Integer> credits = new LinkedHashMap<>();
    private final Map<String, Link> links = new LinkedHashMap<>();

    private MediaProjection projection;
    private VirtualDisplay display;
    private ImageReader reader;
    private int fps = DEFAULT_FPS;
    private int quality = DEFAULT_QUALITY;
    private int maxWidth = DEFAULT_MAX_WIDTH;
    private int width;
    private int height;
    private int density;
    private int lastRotation = -1;
    private long seq = 0;
    private long lastFrameAt = 0;
    private byte[] lastJpeg;
    private int lastJpegW;
    private int lastJpegH;
    private long lastJpegAt;
    private Link pendingLink;
    private JSONObject pendingArgs;
    // Silent accessibility screenshot loop ("screenshot-render"). It does
    // not use MediaProjection, so no consent dialog is involved.
    private final AtomicBoolean rendering = new AtomicBoolean(false);
    private final Map<String, Link> renderLinks = new LinkedHashMap<>();
    private long renderIntervalMs = 1000;
    private int renderQuality = DEFAULT_QUALITY;
    private int renderMaxWidth = DEFAULT_MAX_WIDTH;
    private final Runnable renderTick = this::renderFrame;
    private final Runnable renderIdleStop = () -> {
        synchronized (ScreenStreamer.this) {
            if (renderLinks.isEmpty()) stopRenderAll();
        }
    };
    private final Runnable idleStop = new Runnable() {
        @Override public void run() {
            synchronized (ScreenStreamer.this) {
                if (links.isEmpty()) stopAll();
            }
        }
    };

    public ScreenStreamer(AgentService service) {
        this.service = service;
        this.app = service.getApplicationContext();
        this.mpm = (MediaProjectionManager) app.getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        this.thread = new HandlerThread("screen");
        this.thread.start();
        this.handler = new Handler(thread.getLooper());
    }

    public boolean isStreaming() { return running.get(); }

    public synchronized JSONObject start(Link link, JSONObject args) {
        JSONObject out = new JSONObject();
        try {
            if (link == null) throw new Exception("no link");
            fps = Math.max(1, Math.min(30, args.optInt("fps", DEFAULT_FPS)));
            quality = Math.max(20, Math.min(95, args.optInt("quality", DEFAULT_QUALITY)));
            maxWidth = Math.max(240, Math.min(1920, args.optInt("max_width", DEFAULT_MAX_WIDTH)));
            links.put(link.id(), link);
            credits.put(link.id(), WINDOW);
            handler.removeCallbacks(idleStop);
            if (running.get()) {
                out.put("ok", true);
                out.put("w", width);
                out.put("h", height);
                out.put("fps", fps);
                out.put("quality", quality);
                out.put("already", true);
                return out;
            }
            Object[] token = ScreenPermission.take();
            if (token == null) {
                // Remember the request: when the consent arrives (the
                // accessibility service clicks the dialog) the stream starts
                // without the controller having to ask again.
                pendingLink = link;
                pendingArgs = args;
                service.askForScreenConsent();
                throw new Exception("needs_consent: granting screen capture on the device");
            }
            if (mpm == null) throw new Exception("MediaProjection unavailable");
            // Claim the mediaProjection FGS type BEFORE creating the
            // projection: on Android 14+/HyperOS getMediaProjection()
            // throws when the running foreground service does not already
            // carry the type (verified on-device; the reverse order
            // silently produced no stream).
            service.addForegroundType(android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
            projection = mpm.getMediaProjection((Integer) token[0], (Intent) token[1]);
            if (projection == null) throw new Exception("screen capture was not granted");
            projection.registerCallback(new MediaProjection.Callback() {
                @Override public void onStop() {
                    Logx.w("Screen", "MediaProjection stopped by the system");
                    stopAll();
                }
            }, handler);
            if (!createDisplay()) throw new Exception("cannot create virtual display");
            stopRenderAll();                    // one source at a time
            running.set(true);
            lastFrameAt = 0;
            out.put("ok", true);
            out.put("w", width);
            out.put("h", height);
            out.put("fps", fps);
            out.put("quality", quality);
            out.put("window", WINDOW);
        } catch (Exception e) {
            Logx.w("Screen", "start failed: " + e.getMessage());
            // A half-started projection must not keep the mediaProjection
            // FGS type (reference-counted in the service) or leak.
            if (projection != null) {
                try { projection.stop(); } catch (Exception ignored) {}
                projection = null;
            }
            service.removeForegroundType(
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
            try {
                out.put("ok", false);
                out.put("error", e.getMessage() == null ? "screen start failed" : e.getMessage());
                out.put("needs_consent", !ScreenPermission.available());
            } catch (Exception ignored) {}
        }
        return out;
    }

    /**
     * The consent result arrived. If a screen_start was waiting for it,
     * start streaming now instead of making the controller ask again.
     */
    public synchronized void onConsentReady() {
        Stealth.cancelAlert(app);
        Link l = pendingLink;
        JSONObject a = pendingArgs;
        pendingLink = null;
        pendingArgs = null;
        if (l != null && ScreenPermission.available()) {
            start(l, a == null ? new JSONObject() : a);
        }
    }

    /**
     * Screenshot-render: silently capture through the accessibility service
     * every interval_ms (500 ms .. 300 s) and send the JPEG as a normal
     * T_SCREEN frame.  No MediaProjection, so no consent dialog and no
     * foreground-service type change.
     */
    public synchronized JSONObject startRender(Link link, JSONObject args) {
        JSONObject out = new JSONObject();
        try {
            if (link == null) throw new Exception("no link");
            if (GuardAccessibilityService.get() == null) {
                throw new Exception("accessibility service not enabled");
            }
            // With the display off, takeScreenshot yields identical black
            // frames and the render looks dead; wake the display first so
            // the parent at least sees the lock screen / last content.
            service.wakeScreen(30000);
            if (running.get()) stopAll();       // one source at a time
            renderIntervalMs = Math.max(500, Math.min(300000,
                    args.optLong("interval_ms", 1000)));
            renderQuality = Math.max(20, Math.min(95,
                    args.optInt("quality", DEFAULT_QUALITY)));
            renderMaxWidth = Math.max(240, Math.min(1920,
                    args.optInt("max_width", DEFAULT_MAX_WIDTH)));
            handler.removeCallbacks(renderIdleStop);
            renderLinks.put(link.id(), link);
            boolean was = rendering.getAndSet(true);
            if (!was) handler.post(renderTick);
            out.put("ok", true);
            out.put("mode", "screenshot");
            out.put("interval_ms", renderIntervalMs);
            out.put("quality", renderQuality);
            out.put("max_width", renderMaxWidth);
            out.put("already", was);
        } catch (Exception e) {
            try {
                out.put("ok", false);
                out.put("error", e.getMessage() == null ? "render start failed" : e.getMessage());
            } catch (Exception ignored) {}
        }
        return out;
    }

    public synchronized JSONObject stopRender(Link link) {
        JSONObject out = new JSONObject();
        try {
            if (link != null) renderLinks.remove(link.id());
            if (renderLinks.isEmpty()) stopRenderAll();
            out.put("ok", true);
        } catch (Exception ignored) {}
        return out;
    }

    public synchronized void stopRenderAll() {
        rendering.set(false);
        renderLinks.clear();
        handler.removeCallbacks(renderTick);
        handler.removeCallbacks(renderIdleStop);
    }

    public synchronized boolean isRendering() { return rendering.get(); }

    private void renderFrame() {
        if (!rendering.get()) return;
        long started = SystemClock.elapsedRealtime();
        Bitmap bmp = null;
        try {
            GuardAccessibilityService svc = GuardAccessibilityService.get();
            if (svc != null) bmp = svc.takeScreenshotBitmap();
            if (bmp != null) {
                int tw = bmp.getWidth();
                int th = bmp.getHeight();
                if (tw > renderMaxWidth) {
                    double sc = (double) renderMaxWidth / tw;
                    tw = Math.max(2, (int) (bmp.getWidth() * sc));
                    th = Math.max(2, (int) (bmp.getHeight() * sc));
                    Bitmap scaled = Bitmap.createScaledBitmap(bmp, tw, th, true);
                    if (scaled != bmp) bmp.recycle();
                    bmp = scaled;
                }
                ByteArrayOutputStream bos = new ByteArrayOutputStream(64 * 1024);
                bmp.compress(Bitmap.CompressFormat.JPEG, renderQuality, bos);
                byte[] jpeg = bos.toByteArray();
                bmp.recycle();
                bmp = null;
                lastJpeg = jpeg;
                lastJpegW = tw;
                lastJpegH = th;
                lastJpegAt = SystemClock.elapsedRealtime();
                long mySeq;
                synchronized (this) { mySeq = ++seq; }
                byte[] payload = new byte[20 + jpeg.length];
                writeInt(payload, 0, (int) mySeq);
                writeInt(payload, 4, tw);
                writeInt(payload, 8, th);
                writeLong(payload, 12, System.currentTimeMillis());
                System.arraycopy(jpeg, 0, payload, 20, jpeg.length);
                List<Link> targets;
                synchronized (this) {
                    targets = new ArrayList<>(renderLinks.values());
                }
                for (Link l : targets) {
                    if (l != null && l.isReady()) l.send(Wire.T_SCREEN, payload, true);
                }
            }
        } catch (Exception e) {
            Logx.w("Screen", "render frame: " + e.getMessage());
        } finally {
            if (bmp != null) {
                try { bmp.recycle(); } catch (Exception ignored) {}
            }
        }
        if (rendering.get()) {
            long elapsed = SystemClock.elapsedRealtime() - started;
            handler.postDelayed(renderTick, Math.max(0, renderIntervalMs - elapsed));
        }
    }

    private boolean createDisplay() {
        try {
            int[] s = DeviceInfo.screenSize(app);
            int sw = s[0], sh = s[1];
            density = s[2];
            double scale = Math.min(1.0, (double) maxWidth / Math.max(1, sw));
            width = Math.max(2, (int) (sw * scale));
            height = Math.max(2, (int) (sh * scale));
            if ((width & 1) != 0) width--;
            if ((height & 1) != 0) height--;
            reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3);
            reader.setOnImageAvailableListener(this::onImage, handler);
            display = projection.createVirtualDisplay("vncguard", width, height, density,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    reader.getSurface(), null, handler);
            lastRotation = DeviceInfo.rotation(app);
            Logx.d("Screen", "display " + width + "x" + height + " @" + fps + "fps q" + quality);
            return display != null;
        } catch (Exception e) {
            Logx.e("Screen", "createDisplay", e);
            return false;
        }
    }

    private void onImage(ImageReader r) {
        Image img = null;
        try {
            img = r.acquireLatestImage();
            if (img == null) return;
            if (!running.get()) return;
            long now = SystemClock.elapsedRealtime();
            if (now - lastFrameAt < 1000L / Math.max(1, fps)) return;
            boolean anyCredit = false;
            synchronized (this) {
                for (Integer c : credits.values()) if (c != null && c > 0) { anyCredit = true; break; }
            }
            if (!anyCredit) return;
            Bitmap bmp = imageToBitmap(img);
            if (bmp == null) return;
            int tw = bmp.getWidth();
            int th = bmp.getHeight();
            if (bmp.getWidth() > maxWidth) {
                double sc = (double) maxWidth / bmp.getWidth();
                tw = Math.max(2, (int) (bmp.getWidth() * sc));
                th = Math.max(2, (int) (bmp.getHeight() * sc));
                Bitmap scaled = Bitmap.createScaledBitmap(bmp, tw, th, true);
                if (scaled != bmp) bmp.recycle();
                bmp = scaled;
            }
            ByteArrayOutputStream bos = new ByteArrayOutputStream(64 * 1024);
            bmp.compress(Bitmap.CompressFormat.JPEG, quality, bos);
            byte[] jpeg = bos.toByteArray();
            bmp.recycle();
            lastJpeg = jpeg;
            lastJpegW = tw;
            lastJpegH = th;
            lastJpegAt = SystemClock.elapsedRealtime();
            long mySeq = ++seq;
            byte[] payload = new byte[4 + 4 + 4 + 8 + jpeg.length];
            writeInt(payload, 0, (int) mySeq);
            writeInt(payload, 4, tw);
            writeInt(payload, 8, th);
            writeLong(payload, 12, System.currentTimeMillis());
            System.arraycopy(jpeg, 0, payload, 20, jpeg.length);
            List<Link> targets = new ArrayList<>();
            List<String> targetIds = new ArrayList<>();
            synchronized (this) {
                for (Map.Entry<String, Link> e : links.entrySet()) {
                    Integer c = credits.get(e.getKey());
                    if (c != null && c > 0 && e.getValue() != null && e.getValue().isReady()) {
                        targets.add(e.getValue());
                        targetIds.add(e.getKey());
                        credits.put(e.getKey(), c - 1);
                    }
                }
            }
            for (int i = 0; i < targets.size(); i++) {
                if (!targets.get(i).send(Wire.T_SCREEN, payload, true)) {
                    // The frame was dropped, so return the credit we reserved.
                    synchronized (this) {
                        Integer c = credits.get(targetIds.get(i));
                        if (c != null) credits.put(targetIds.get(i), Math.min(WINDOW, c + 1));
                    }
                }
            }
            lastFrameAt = now;
            if (lastRotation != DeviceInfo.rotation(app)) {
                lastRotation = DeviceInfo.rotation(app);
                handler.postDelayed(this::restartDisplay, 300);
            }
        } catch (Exception e) {
            Logx.w("Screen", "frame: " + e.getMessage());
        } finally {
            if (img != null) {
                try { img.close(); } catch (Exception ignored) {}
            }
        }
    }

    private Bitmap imageToBitmap(Image img) {
        try {
            Image.Plane plane = img.getPlanes()[0];
            ByteBuffer buf = plane.getBuffer();
            int pixelStride = plane.getPixelStride();
            int rowStride = plane.getRowStride();
            int w = img.getWidth();
            int h = img.getHeight();
            if (pixelStride == 4 && rowStride == w * 4) {
                Bitmap b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                b.copyPixelsFromBuffer(buf);
                return b;
            }
            int paddedW = rowStride / 4;
            Bitmap padded = Bitmap.createBitmap(paddedW, h, Bitmap.Config.ARGB_8888);
            padded.copyPixelsFromBuffer(buf);
            Bitmap out = Bitmap.createBitmap(padded, 0, 0, w, h);
            padded.recycle();
            return out;
        } catch (Exception e) {
            Logx.w("Screen", "decode: " + e.getMessage());
            return null;
        }
    }

    private void restartDisplay() {
        if (!running.get()) return;
        try {
            if (display != null) display.release();
            if (reader != null) reader.close();
            display = null;
            reader = null;
            if (createDisplay()) Logx.d("Screen", "display recreated after rotation");
        } catch (Exception e) {
            Logx.w("Screen", "restartDisplay: " + e.getMessage());
        }
    }

    public synchronized void ack(Link link, long ackSeq) {
        if (link == null) return;
        Integer c = credits.get(link.id());
        if (c == null) return;
        credits.put(link.id(), Math.min(WINDOW, c + 1));
    }

    /** Explicit screen_stop from the controller: release everything now. */
    public synchronized void stop(Link link) {
        handler.removeCallbacks(idleStop);
        stopAll();
    }

    /** The transport dropped: keep the projection briefly so a fast
     *  reconnect resumes the stream without asking for consent again. */
    public synchronized void linkLost(Link link) {
        if (link != null) {
            links.remove(link.id());
            credits.remove(link.id());
            renderLinks.remove(link.id());
        }
        if (renderLinks.isEmpty() && rendering.get()) {
            handler.removeCallbacks(renderIdleStop);
            handler.postDelayed(renderIdleStop, IDLE_STOP_MS);
        }
        if (links.isEmpty() && running.get()) {
            handler.removeCallbacks(idleStop);
            handler.postDelayed(idleStop, IDLE_STOP_MS);
        }
    }

    /** A fresh link after a reconnect: resume sending if still running. */
    public synchronized void resumeFor(Link link) {
        if (link == null) return;
        if (rendering.get()) {
            handler.removeCallbacks(renderIdleStop);
            renderLinks.put(link.id(), link);
        }
        if (!running.get()) return;
        handler.removeCallbacks(idleStop);
        links.put(link.id(), link);
        credits.put(link.id(), WINDOW);
    }

    public synchronized void stopAll() {
        handler.removeCallbacks(idleStop);
        stopRenderAll();
        if (!running.get() && projection == null && display == null && reader == null) return;
        running.set(false);
        links.clear();
        credits.clear();
        try { if (display != null) display.release(); } catch (Exception ignored) {}
        display = null;
        try { if (reader != null) reader.close(); } catch (Exception ignored) {}
        reader = null;
        try { if (projection != null) projection.stop(); } catch (Exception ignored) {}
        projection = null;
        service.removeForegroundType(android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        Logx.d("Screen", "stopped");
    }

    public synchronized JSONObject screenshot(int quality) {
        JSONObject o = new JSONObject();
        try {
            // 1. Accessibility screenshot: silent, full resolution, no
            //    consent dialog. Available from Android 11 (API 30) and
            //    requires canTakeScreenshot in the service config.
            // Display off gives a pure-black frame; wake briefly first.
            if (!service.displayAwake()) {
                service.wakeScreen(15000);
                try { Thread.sleep(400); } catch (InterruptedException ignored) {}
            }
            GuardAccessibilityService svc = GuardAccessibilityService.get();
            if (svc != null && Build.VERSION.SDK_INT >= 30) {
                Bitmap bmp = svc.takeScreenshotBitmap();
                if (bmp != null) {
                    try {
                        ByteArrayOutputStream bos = new ByteArrayOutputStream(128 * 1024);
                        bmp.compress(Bitmap.CompressFormat.JPEG,
                                Math.max(40, Math.min(95, quality)), bos);
                        o.put("ok", true);
                        o.put("w", bmp.getWidth());
                        o.put("h", bmp.getHeight());
                        o.put("via", "accessibility");
                        o.put("jpeg_b64", Crypto.b64(bos.toByteArray()));
                    } finally {
                        bmp.recycle();
                    }
                    return o;
                }
            }
            // 2. A frame from the live stream is already a screenshot.
            if (lastJpeg != null && SystemClock.elapsedRealtime() - lastJpegAt < 4000) {
                o.put("ok", true);
                o.put("w", lastJpegW);
                o.put("h", lastJpegH);
                o.put("via", "stream");
                o.put("jpeg_b64", Crypto.b64(lastJpeg));
                return o;
            }
            // 3. Rooted devices can use screencap without any consent.
            if (Root.hasRoot()) {
                java.io.File f = new java.io.File(app.getCacheDir(), "shot.png");
                ShellRunner.simple("screencap -p " + f.getAbsolutePath(), true, 20);
                if (f.isFile() && f.length() > 0) {
                    byte[] png = FileManager.read(app, f.getAbsolutePath(), 0, (int) f.length());
                    o.put("ok", true);
                    o.put("png_b64", Crypto.b64(png));
                    o.put("via", "root");
                    return o;
                }
            }
            // 4. Last resort: a MediaProjection grant, which needs the
            //    system dialog once.
            service.askForScreenConsent();
            o.put("ok", false);
            o.put("needs_consent", true);
            o.put("error", "enable the accessibility service for silent screenshots");
        } catch (Exception e) {
            try { o.put("ok", false); o.put("error", e.getMessage()); } catch (Exception ignored) {}
        }
        return o;
    }

    public synchronized JSONObject info() {
        JSONObject o = new JSONObject();
        try {
            o.put("streaming", running.get());
            o.put("w", width);
            o.put("h", height);
            o.put("fps", fps);
            o.put("quality", quality);
            o.put("subscribers", links.size());
        } catch (Exception ignored) {}
        return o;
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
