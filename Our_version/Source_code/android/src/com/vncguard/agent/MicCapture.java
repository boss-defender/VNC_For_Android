package com.vncguard.agent;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;

import org.json.JSONObject;

import java.io.File;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Microphone capture, two modes that share one AudioRecord:
 *
 *  - live   : 40 ms PCM chunks streamed to every subscribed link as T_AUDIO
 *             frames (the controller plays them through Web Audio).
 *  - record : N seconds written to a WAV file in the app cache; the command
 *             returns the path and the controller downloads it.
 *
 * Only one mode runs at a time (the microphone is a single resource).
 */
public final class MicCapture {
    public static final int RATE = 16000;
    public static final int CHANNELS = 1;
    public static final int BITS = 16;
    /** 40 ms of 16 kHz mono 16-bit PCM. */
    private static final int CHUNK_BYTES = 1280;

    private final AgentService service;
    private final Context app;
    private final Object lock = new Object();
    private final Map<String, Link> links = new ConcurrentHashMap<>();

    private volatile boolean running;
    private volatile AudioRecord record;
    private volatile Thread thread;
    private volatile RecordJob job;

    public MicCapture(AgentService service) {
        this.service = service;
        this.app = service.getApplicationContext();
    }

    public boolean isLive() {
        return running && job == null;
    }

    public boolean isRecording() {
        return job != null;
    }

    private boolean hasPermission() {
        return app.checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED;
    }

    // ------------------------------------------------------------------ live
    public JSONObject startLive(Link link, JSONObject args) {
        JSONObject out = new JSONObject();
        try {
            if (link == null) throw new Exception("no link");
            if (!hasPermission()) throw new Exception("microphone permission not granted");
            boolean already;
            synchronized (lock) {
                if (job != null) throw new Exception("a recording is running; stop it first");
                already = running;
                links.put(link.id(), link);
                if (!running) startLoop(0, null);
            }
            out.put("ok", true);
            out.put("mode", "live");
            out.put("rate", RATE);
            out.put("channels", CHANNELS);
            out.put("bits", BITS);
            out.put("already", already);
        } catch (Exception e) {
            try {
                out.put("ok", false);
                out.put("error", e.getMessage() == null ? "mic start failed" : e.getMessage());
            } catch (Exception ignored) {}
        }
        return out;
    }

    public JSONObject stop(Link link) {
        JSONObject out = new JSONObject();
        try {
            synchronized (lock) {
                if (link != null) links.remove(link.id());
                // A recording is not tied to a link: let it finish and keep
                // its WAV even if the requesting tab went away.
                if (links.isEmpty() && job == null) stopLocked();
            }
            out.put("ok", true);
        } catch (Exception ignored) {}
        return out;
    }

    public void stopAll() {
        synchronized (lock) {
            links.clear();
            stopLocked();
        }
    }

    public void linkLost(Link link) {
        if (link == null) return;
        synchronized (lock) {
            links.remove(link.id());
            if (links.isEmpty() && job == null) stopLocked();
        }
    }

    // ---------------------------------------------------------------- record
    /**
     * Start recording {@code seconds} of audio to a WAV file. The caller
     * waits on the returned job; live listeners are stopped first.
     */
    public RecordJob beginRecord(double seconds) throws Exception {
        if (!hasPermission()) throw new Exception("microphone permission not granted");
        double s = Math.max(0.5, Math.min(600.0, seconds));
        RecordJob j = new RecordJob(s);
        Thread old;
        synchronized (lock) {
            if (job != null) throw new Exception("a recording is already running");
            links.clear();
            old = thread;
            stopLocked();
        }
        // Let the previous loop release the microphone before opening it
        // again; stop() unblocks its read(), so this is quick.
        if (old != null && old.isAlive()) {
            try {
                old.join(3000);
            } catch (InterruptedException ignored) {}
        }
        synchronized (lock) {
            job = j;
            startLoop(s, j);
        }
        return j;
    }

    public JSONObject stopRecording() {
        JSONObject out = new JSONObject();
        synchronized (lock) {
            stopLocked();
        }
        try {
            out.put("ok", true);
        } catch (Exception ignored) {}
        return out;
    }

    // ------------------------------------------------------------------ loop
    private void startLoop(double seconds, RecordJob j) {
        running = true;
        Thread t = new Thread(() -> runLoop(seconds, j), "mic");
        t.setDaemon(true);
        thread = t;
        t.start();
    }

    private void stopLocked() {
        running = false;
        AudioRecord r = record;
        if (r != null) {
            try {
                r.stop();
            } catch (Exception ignored) {}
        }
    }

    private void runLoop(double seconds, RecordJob j) {
        AudioRecord r = null;
        RandomAccessFile raf = null;
        File wav = null;
        long written = 0;
        String error = null;
        try {
            int min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT);
            int bufSize = Math.max(min * 2, 8192);
            r = new AudioRecord(MediaRecorder.AudioSource.MIC, RATE,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufSize);
            if (r.getState() != AudioRecord.STATE_INITIALIZED) {
                throw new Exception("cannot open the microphone");
            }
            record = r;
            if (j != null) {
                wav = new File(app.getCacheDir(), "mic-" + System.currentTimeMillis() + ".wav");
                raf = new RandomAccessFile(wav, "rw");
                raf.write(wavHeader(0));
            }
            service.addForegroundType(ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
            r.startRecording();
            try {
                AgentService.broadcastEvent("audio_state",
                        new JSONObject().put("on", true)
                                .put("mode", j == null ? "live" : "record")
                                .put("rate", RATE).put("channels", CHANNELS).put("bits", BITS));
            } catch (Exception ignored) {}

            byte[] buf = new byte[CHUNK_BYTES];
            long targetBytes = j == null ? Long.MAX_VALUE
                    : (long) (j.seconds * RATE) * (BITS / 8) * CHANNELS;
            while (running) {
                int n = r.read(buf, 0, buf.length);
                if (n < 0) {
                    // ERROR_INVALID_OPERATION (stopped), ERROR_DEAD_OBJECT, ...
                    if (j == null) error = "microphone read failed (" + n + ")";
                    break;
                }
                if (n == 0) continue;
                if (j != null) {
                    raf.write(buf, 0, n);
                    written += n;
                    if (written >= targetBytes) break;
                } else {
                    byte[] payload = new byte[4 + n];
                    payload[0] = (byte) (RATE >> 8);
                    payload[1] = (byte) RATE;
                    payload[2] = (byte) CHANNELS;
                    payload[3] = (byte) BITS;
                    System.arraycopy(buf, 0, payload, 4, n);
                    for (Link l : new ArrayList<>(links.values())) {
                        if (l != null && l.isReady()) l.send(Wire.T_AUDIO, payload, true);
                    }
                }
            }
            // A stop request (mic_stop / mic_video_stop) ends the recording
            // early on purpose: keep what was captured instead of deleting it.
        } catch (Exception e) {
            error = e.getMessage() == null ? "microphone failed" : e.getMessage();
            Logx.w("Mic", "capture: " + error);
        } finally {
            running = false;
            record = null;
            try {
                if (r != null) {
                    try {
                        r.stop();
                    } catch (Exception ignored) {}
                    r.release();
                }
            } catch (Exception ignored) {}
            if (raf != null) {
                try {
                    raf.seek(0);
                    raf.write(wavHeader(written));
                    raf.setLength(44 + written);
                } catch (Exception ignored) {}
                try {
                    raf.close();
                } catch (Exception ignored) {}
            }
            try {
                service.removeForegroundType(ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
            } catch (Exception ignored) {}
            try {
                AgentService.broadcastEvent("audio_state",
                        new JSONObject().put("on", false)
                                .put("mode", j == null ? "live" : "record"));
            } catch (Exception ignored) {}
            if (j != null) {
                if (error != null && wav != null) {
                    try {
                        wav.delete();
                    } catch (Exception ignored) {}
                    wav = null;
                }
                j.finish(error, wav, written, RATE, CHANNELS, BITS);
                if (job == j) job = null;
            }
        }
    }

    /** 44-byte little-endian PCM WAV header for the given data length. */
    private static byte[] wavHeader(long dataLen) {
        int byteRate = RATE * CHANNELS * (BITS / 8);
        int blockAlign = CHANNELS * (BITS / 8);
        byte[] h = new byte[44];
        putAscii(h, 0, "RIFF");
        putInt(h, 4, (int) (36 + dataLen));
        putAscii(h, 8, "WAVE");
        putAscii(h, 12, "fmt ");
        putInt(h, 16, 16);
        putShort(h, 20, 1);
        putShort(h, 22, CHANNELS);
        putInt(h, 24, RATE);
        putInt(h, 28, byteRate);
        putShort(h, 32, blockAlign);
        putShort(h, 34, BITS);
        putAscii(h, 36, "data");
        putInt(h, 40, (int) dataLen);
        return h;
    }

    private static void putAscii(byte[] b, int off, String s) {
        for (int i = 0; i < s.length(); i++) b[off + i] = (byte) s.charAt(i);
    }

    private static void putShort(byte[] b, int off, int v) {
        b[off] = (byte) v;
        b[off + 1] = (byte) (v >> 8);
    }

    private static void putInt(byte[] b, int off, int v) {
        b[off] = (byte) v;
        b[off + 1] = (byte) (v >> 8);
        b[off + 2] = (byte) (v >> 16);
        b[off + 3] = (byte) (v >> 24);
    }

    // ------------------------------------------------------------------ job
    public static final class RecordJob {
        public final double seconds;
        private final CountDownLatch done = new CountDownLatch(1);
        private volatile JSONObject result;

        RecordJob(double seconds) {
            this.seconds = seconds;
        }

        void finish(String error, File wav, long size, int rate, int channels, int bits) {
            JSONObject o = new JSONObject();
            try {
                if (error != null || wav == null) {
                    o.put("ok", false);
                    o.put("error", error == null ? "recording failed" : error);
                } else {
                    o.put("ok", true);
                    o.put("path", wav.getAbsolutePath());
                    o.put("name", wav.getName());
                    o.put("size", size);
                    o.put("seconds", seconds);
                    o.put("recorded", (double) size / (RATE * CHANNELS * (BITS / 8)));
                    o.put("rate", rate);
                    o.put("channels", channels);
                    o.put("bits", bits);
                }
            } catch (Exception ignored) {}
            result = o;
            done.countDown();
        }

        public JSONObject await(long timeoutMs) {
            try {
                done.await(Math.max(1000, timeoutMs), TimeUnit.MILLISECONDS);
            } catch (InterruptedException ignored) {}
            JSONObject o = result;
            if (o == null) {
                o = new JSONObject();
                try {
                    o.put("ok", false);
                    o.put("error", "recording timed out");
                } catch (Exception ignored) {}
            }
            return o;
        }
    }
}
