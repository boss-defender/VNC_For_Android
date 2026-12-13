package com.vncguard.agent;

import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.os.Build;
import android.util.Size;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

/**
 * Shared camera selection for the one-shot, render and recorder paths.
 *
 * Phones (Xiaomi/HyperOS especially) expose several physical cameras plus
 * one or more <em>logical</em> multi-cameras, and the first id with a
 * matching lens facing is often the logical one. A logical id can reject
 * stream combinations (e.g. JPEG + YUV preview) that a physical sensor
 * accepts, which made the whole feature fail with "session failed" even
 * though the permission was granted. So: rank physical cameras first, and
 * let callers try each candidate (and simpler session shapes) in turn.
 */
public final class Cameras {
    private Cameras() {}

    /** All camera ids with the requested facing, best first. */
    public static List<String> candidates(CameraManager cm, boolean front) throws CameraAccessException {
        final List<String> out = new ArrayList<>();
        if (cm == null) return out;
        final int want = front ? CameraCharacteristics.LENS_FACING_FRONT
                : CameraCharacteristics.LENS_FACING_BACK;
        for (String id : cm.getCameraIdList()) {
            try {
                Integer lens = cm.getCameraCharacteristics(id)
                        .get(CameraCharacteristics.LENS_FACING);
                if (lens != null && lens == want) out.add(id);
            } catch (Exception ignored) {}
        }
        out.sort(new Comparator<String>() {
            @Override public int compare(String a, String b) {
                boolean la = isLogical(cm, a), lb = isLogical(cm, b);
                if (la != lb) return la ? 1 : -1;   // physical first
                return a.compareTo(b);
            }
        });
        return out;
    }

    /** First candidate, or (when nothing matches the facing) the first id. */
    public static String pick(CameraManager cm, boolean front) throws CameraAccessException {
        List<String> c = candidates(cm, front);
        if (!c.isEmpty()) return c.get(0);
        String[] ids = cm.getCameraIdList();
        return ids.length > 0 ? ids[0] : null;
    }

    private static boolean isLogical(CameraManager cm, String id) {
        try {
            if (Build.VERSION.SDK_INT < 28) return false;
            // A logical multi-camera reports the physical sensors it
            // combines; a physical camera reports an empty set.
            java.util.Set<String> physical = cm.getCameraCharacteristics(id).getPhysicalCameraIds();
            return physical != null && !physical.isEmpty();
        } catch (Throwable e) {
            return false;
        }
    }

    /** JPEG size closest to maxWidth on the long edge, capped at 1920. */
    public static Size pickJpeg(Size[] sizes, int maxWidth) {
        if (sizes == null || sizes.length == 0) return null;
        List<Size> list = new ArrayList<>(Arrays.asList(sizes));
        list.sort(Comparator.comparingInt(
                s -> Math.abs(Math.max(s.getWidth(), s.getHeight()) - maxWidth)));
        for (Size s : list) {
            if (Math.max(s.getWidth(), s.getHeight()) <= 1920) return s;
        }
        return list.get(0);
    }

    /** Small YUV size for a metering-only preview stream (~640 on the long edge). */
    public static Size pickPreview(Size[] sizes) {
        if (sizes == null || sizes.length == 0) return new Size(640, 480);
        List<Size> list = new ArrayList<>(Arrays.asList(sizes));
        list.sort(Comparator.comparingInt(
                s -> Math.abs(Math.max(s.getWidth(), s.getHeight()) - 640)));
        return list.get(0);
    }

    /** Recorder size: largest area with width <= maxWidth (smallest fallback). */
    public static Size pickRecorder(Size[] sizes, int maxWidth) {
        if (sizes == null || sizes.length == 0) return null;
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
}
