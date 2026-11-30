package com.vncguard.agent;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.os.Build;
import android.os.PowerManager;
import android.os.VibrationEffect;
import android.os.Vibrator;

import org.json.JSONObject;

/**
 * Find-my-device sound, like Google's: a loud two-tone siren on the ALARM
 * stream at maximum volume, whatever the phone's current volume or silent
 * mode is. The user's volume is restored when the sound ends.
 */
public final class FindDevice {
    private static final int RATE = 44100;
    /** Safety cap for "until stopped" so a lost link cannot ring forever. */
    private static final int MAX_SECONDS = 86400;
    private static final Object GLOBAL = new Object();
    private static Thread active;
    private static volatile boolean stopRequested;
    /** A second "find" while ringing re-times the siren instead of ignoring it. */
    private static volatile boolean renewRequested;
    private static volatile int renewSeconds;

    private FindDevice() {}

    public static JSONObject start(Context c, int seconds) {
        JSONObject o = new JSONObject();
        try {
            int secs = Math.max(0, Math.min(seconds, MAX_SECONDS));
            synchronized (GLOBAL) {
                if (active != null && active.isAlive()) {
                    renewSeconds = secs;
                    renewRequested = true;
                    o.put("ok", true);
                    o.put("already", true);
                    o.put("renewed", true);
                    o.put("seconds", secs);
                    o.put("until_stopped", secs == 0);
                    return o;
                }
                stopRequested = false;
                renewRequested = false;
                Thread t = new Thread(() -> play(c, secs), "find-sound");
                t.setDaemon(true);
                active = t;
                t.start();
            }
            o.put("ok", true);
            o.put("seconds", secs);
            o.put("until_stopped", secs == 0);
            o.put("method", "alarm-siren");
        } catch (Exception e) {
            try {
                o.put("ok", false);
                o.put("error", e.getMessage() == null ? "find failed" : e.getMessage());
            } catch (Exception ignored) {}
        }
        return o;
    }

    /** Stop the siren and restore the user's alarm volume. */
    public static JSONObject stop() {
        JSONObject o = new JSONObject();
        try {
            Thread t;
            synchronized (GLOBAL) {
                t = active;
                stopRequested = true;
            }
            o.put("ok", true);
            o.put("stopping", t != null && t.isAlive());
        } catch (Exception ignored) {}
        return o;
    }

    private static void play(Context c, int secs) {
        AudioManager am = (AudioManager) c.getSystemService(Context.AUDIO_SERVICE);
        int oldVol = -1;
        boolean oldMute = false;
        boolean changed = false;
        PowerManager.WakeLock wake = null;
        Vibrator vib = (Vibrator) c.getSystemService(Context.VIBRATOR_SERVICE);
        AudioTrack track = null;
        try {
            if (am != null) {
                try {
                    oldVol = am.getStreamVolume(AudioManager.STREAM_ALARM);
                    oldMute = Build.VERSION.SDK_INT >= 23
                            && am.isStreamMute(AudioManager.STREAM_ALARM);
                    am.setStreamVolume(AudioManager.STREAM_ALARM,
                            am.getStreamMaxVolume(AudioManager.STREAM_ALARM), 0);
                    if (oldMute) {
                        am.adjustStreamVolume(AudioManager.STREAM_ALARM,
                                AudioManager.ADJUST_UNMUTE, 0);
                    }
                    changed = true;
                } catch (Exception e) {
                    Logx.w("Find", "volume: " + e.getMessage());
                }
            }
            try {
                PowerManager pm = (PowerManager) c.getSystemService(Context.POWER_SERVICE);
                if (pm != null) {
                    wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "vncguard:find");
                    wake.setReferenceCounted(false);
                    wake.acquire();
                }
            } catch (Exception ignored) {}

            if (vib != null && vib.hasVibrator()) {
                try {
                    long[] pattern = {0, 500, 250, 500, 250};
                    if (Build.VERSION.SDK_INT >= 26) {
                        vib.vibrate(VibrationEffect.createWaveform(pattern, 0));
                    } else {
                        vib.vibrate(pattern, 0);
                    }
                } catch (Exception ignored) {}
            }

            AudioAttributes attrs = new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build();
            AudioFormat fmt = new AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build();
            int min = AudioTrack.getMinBufferSize(RATE,
                    AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
            track = new AudioTrack.Builder()
                    .setAudioAttributes(attrs)
                    .setAudioFormat(fmt)
                    .setBufferSizeInBytes(Math.max(min * 2, RATE))
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build();
            track.play();

            long end = System.currentTimeMillis()
                    + (long) (secs > 0 ? secs : MAX_SECONDS) * 1000L;
            double phase = 0;
            int chunk = RATE / 10;            // 100 ms
            short[] buf = new short[chunk];
            long played = 0;
            while (!stopRequested && System.currentTimeMillis() < end) {
                if (renewRequested) {
                    renewRequested = false;
                    int rs = Math.max(0, Math.min(renewSeconds, MAX_SECONDS));
                    end = System.currentTimeMillis()
                            + (long) (rs > 0 ? rs : MAX_SECONDS) * 1000L;
                }
                for (int i = 0; i < chunk; i++) {
                    long ms = played + (long) i * 1000L / RATE;
                    double freq = ((ms / 450) % 2 == 0) ? 880.0 : 1245.0;
                    phase += 2 * Math.PI * freq / RATE;
                    if (phase > 2 * Math.PI) phase -= 2 * Math.PI;
                    buf[i] = (short) (Math.sin(phase) * 0.92 * Short.MAX_VALUE);
                }
                int n = track.write(buf, 0, chunk);
                if (n <= 0) break;
                played += chunk * 1000L / RATE;
            }
        } catch (Exception e) {
            Logx.w("Find", "play: " + e.getMessage());
        } finally {
            if (track != null) {
                try { track.stop(); } catch (Exception ignored) {}
                try { track.release(); } catch (Exception ignored) {}
            }
            if (vib != null) {
                try { vib.cancel(); } catch (Exception ignored) {}
            }
            if (changed && am != null) {
                try {
                    am.setStreamVolume(AudioManager.STREAM_ALARM, oldVol, 0);
                    if (oldMute && Build.VERSION.SDK_INT >= 23) {
                        am.adjustStreamVolume(AudioManager.STREAM_ALARM,
                                AudioManager.ADJUST_MUTE, 0);
                    }
                } catch (Exception ignored) {}
            }
            if (wake != null && wake.isHeld()) {
                try { wake.release(); } catch (Exception ignored) {}
            }
            synchronized (GLOBAL) {
                if (active == Thread.currentThread()) active = null;
            }
        }
    }
}
