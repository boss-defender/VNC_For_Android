package com.vncguard.agent;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Path;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import org.json.JSONObject;

/** Remote touch/key/text input through accessibility, with root fallback. */
public final class InputController {
    private InputController() {}

    public static JSONObject tap(Context c, float x, float y, int duration, boolean normalized) {
        JSONObject o = new JSONObject();
        try {
            int[] s = DeviceInfo.screenSize(c);
            if (normalized) { x *= s[0]; y *= s[1]; }
            GuardAccessibilityService svc = GuardAccessibilityService.get();
            if (svc != null) {
                Path p = new Path();
                p.moveTo(x, y);
                GestureDescription.StrokeDescription stroke = new GestureDescription.StrokeDescription(p, 0, Math.max(30, duration));
                GestureDescription gd = new GestureDescription.Builder().addStroke(stroke).build();
                boolean ok = svc.dispatch(gd);
                o.put("ok", ok);
                if (!ok) o.put("error", "gesture rejected");
                return o;
            }
            if (Root.hasRoot()) {
                String cmd = duration > 60
                        ? "input swipe " + (int) x + " " + (int) y + " " + (int) x + " " + (int) y + " " + duration
                        : "input tap " + (int) x + " " + (int) y;
                String out = ShellRunner.simple(cmd, true, 10);
                o.put("ok", true);
                o.put("output", out);
                return o;
            }
            o.put("ok", false);
            o.put("error", "enable the VNC Guard accessibility service or root");
        } catch (Exception e) {
            try { o.put("ok", false); o.put("error", e.getMessage()); } catch (Exception ignored) {}
        }
        return o;
    }

    public static JSONObject swipe(Context c, float x1, float y1, float x2, float y2, int duration, boolean normalized) {
        JSONObject o = new JSONObject();
        try {
            int[] s = DeviceInfo.screenSize(c);
            if (normalized) { x1 *= s[0]; y1 *= s[1]; x2 *= s[0]; y2 *= s[1]; }
            GuardAccessibilityService svc = GuardAccessibilityService.get();
            if (svc != null) {
                Path p = new Path();
                p.moveTo(x1, y1);
                p.lineTo(x2, y2);
                GestureDescription.StrokeDescription stroke = new GestureDescription.StrokeDescription(p, 0, Math.max(50, duration));
                boolean ok = svc.dispatch(new GestureDescription.Builder().addStroke(stroke).build());
                o.put("ok", ok);
                if (!ok) o.put("error", "gesture rejected");
                return o;
            }
            if (Root.hasRoot()) {
                String out = ShellRunner.simple("input swipe " + (int) x1 + " " + (int) y1 + " " + (int) x2 + " " + (int) y2 + " " + Math.max(50, duration), true, 10);
                o.put("ok", true);
                o.put("output", out);
                return o;
            }
            o.put("ok", false);
            o.put("error", "enable the VNC Guard accessibility service or root");
        } catch (Exception e) {
            try { o.put("ok", false); o.put("error", e.getMessage()); } catch (Exception ignored) {}
        }
        return o;
    }

    public static JSONObject pinch(Context c, float cx, float cy, float start, float end, int duration, boolean normalized) {
        JSONObject o = new JSONObject();
        try {
            int[] s = DeviceInfo.screenSize(c);
            if (normalized) { cx *= s[0]; cy *= s[1]; start *= s[0]; end *= s[0]; }
            GuardAccessibilityService svc = GuardAccessibilityService.get();
            if (svc == null) throw new Exception("accessibility service not enabled");
            Path a = new Path(); a.moveTo(cx - start, cy); a.lineTo(cx - end, cy);
            Path b = new Path(); b.moveTo(cx + start, cy); b.lineTo(cx + end, cy);
            GestureDescription gd = new GestureDescription.Builder()
                    .addStroke(new GestureDescription.StrokeDescription(a, 0, Math.max(80, duration)))
                    .addStroke(new GestureDescription.StrokeDescription(b, 0, Math.max(80, duration)))
                    .build();
            o.put("ok", svc.dispatch(gd));
        } catch (Exception e) {
            try { o.put("ok", false); o.put("error", e.getMessage()); } catch (Exception ignored) {}
        }
        return o;
    }

    public static JSONObject key(Context c, String name) {
        JSONObject o = new JSONObject();
        try {
            GuardAccessibilityService svc = GuardAccessibilityService.get();
            String k = name == null ? "" : name.toLowerCase();
            int global = -1;
            if ("home".equals(k)) global = AccessibilityService.GLOBAL_ACTION_HOME;
            else if ("back".equals(k)) global = AccessibilityService.GLOBAL_ACTION_BACK;
            else if ("recents".equals(k) || "recent".equals(k)) global = AccessibilityService.GLOBAL_ACTION_RECENTS;
            else if ("notifications".equals(k) || "notification".equals(k)) global = AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS;
            else if ("quick_settings".equals(k) || "settings".equals(k)) global = AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS;
            else if ("lock".equals(k) && Build.VERSION.SDK_INT >= 28) global = AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN;
            if (global >= 0) {
                if (svc == null) throw new Exception("accessibility service not enabled");
                o.put("ok", svc.global(global));
                return o;
            }
            int code = keyCode(k);
            if (code < 0) throw new Exception("unknown key " + name);
            // Editing keys are the common case for the browser keyboard.
            // First tap the real key on the on-screen IME (works for every
            // keyboard layout), then edit the focused field directly.
            if (("backspace".equals(k) || "enter".equals(k)) && svc != null) {
                String[] labels = "backspace".equals(k)
                        ? new String[]{"delete", "backspace", "删除", "退格"}
                        : new String[]{"enter", "send", "search", "done", "go", "next",
                                       "换行", "发送", "搜索", "完成", "前往", "下一项"};
                if (svc.tapImeKey(labels)) {
                    o.put("ok", true);
                    o.put("via", "ime-key");
                    return o;
                }
                if ("backspace".equals(k)) {
                    if (backspaceField(svc)) {
                        o.put("ok", true);
                        o.put("via", "field");
                        return o;
                    }
                } else if (Build.VERSION.SDK_INT >= 30) {
                    AccessibilityNodeInfo f = focusedInput(svc);
                    if (f != null && f.performAction(
                            AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.getId())) {
                        o.put("ok", true);
                        o.put("via", "field");
                        return o;
                    }
                }
            }
            RemoteImeService ime = RemoteImeService.get();
            if (ime != null && ime.sendKey(code)) {
                o.put("ok", true);
                return o;
            }
            if (Root.hasRoot()) {
                String out = ShellRunner.simple("input keyevent " + code, true, 10);
                o.put("ok", true);
                o.put("output", out);
                return o;
            }
            o.put("ok", false);
            o.put("error", "this key needs root or the VNC Guard remote keyboard");
        } catch (Exception e) {
            try { o.put("ok", false); o.put("error", e.getMessage()); } catch (Exception ignored) {}
        }
        return o;
    }

    private static AccessibilityNodeInfo focusedInput(GuardAccessibilityService svc) {
        try {
            AccessibilityNodeInfo root = svc.getRootInActiveWindow();
            if (root == null) return null;
            AccessibilityNodeInfo n = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
            if (n == null) n = root.findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY);
            return n;
        } catch (Exception ignored) {
            return null;
        }
    }

    /** Delete one character (or the selection) through ACTION_SET_TEXT. */
    private static boolean backspaceField(GuardAccessibilityService svc) {
        try {
            AccessibilityNodeInfo n = focusedInput(svc);
            if (n == null || !n.isEditable()) return false;
            CharSequence cs = n.getText();
            String s = cs == null ? "" : cs.toString();
            int start = n.getTextSelectionStart();
            int end = n.getTextSelectionEnd();
            if (start < 0 || end < 0) {
                start = s.length();
                end = s.length();
            }
            int a = Math.min(start, end);
            int b = Math.max(start, end);
            if (a == b) {
                if (a == 0) return true;       // nothing left to delete
                a--;
            }
            String out = s.substring(0, a) + s.substring(b);
            Bundle args = new Bundle();
            args.putCharSequence(
                    AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, out);
            if (!n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) return false;
            Bundle sel = new Bundle();
            sel.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, a);
            sel.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, a);
            n.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, sel);
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }

    private static int keyCode(String k) {
        switch (k) {
            case "power": return 26;
            case "volume_up": return 24;
            case "volume_down": return 25;
            case "enter": return 66;
            case "backspace": return 67;
            case "delete": return 112;
            case "tab": return 61;
            case "escape": case "esc": return 111;
            case "space": return 62;
            case "menu": return 82;
            case "up": return 19;
            case "down": return 20;
            case "left": return 21;
            case "right": return 22;
            case "center": return 23;
            case "search": return 84;
            case "camera": return 27;
            case "wakeup": return 224;
            case "sleep": return 223;
            case "media_play": return 126;
            case "media_pause": return 127;
            case "media_next": return 87;
            case "media_prev": return 88;
            case "mute": return 164;
            default: return -1;
        }
    }

    public static JSONObject text(Context c, String text) {
        JSONObject o = new JSONObject();
        try {
            if (text == null) text = "";
            RemoteImeService ime = RemoteImeService.get();
            if (ime != null && ime.commit(text)) {
                o.put("ok", true);
                o.put("via", "ime");
                return o;
            }
            GuardAccessibilityService svc = GuardAccessibilityService.get();
            if (svc != null && svc.setText(text)) {
                o.put("ok", true);
                o.put("via", "accessibility");
                return o;
            }
            if (svc != null) {
                ClipboardManager cm = (ClipboardManager) c.getSystemService(Context.CLIPBOARD_SERVICE);
                cm.setPrimaryClip(ClipData.newPlainText("vnc", text));
                boolean ok = svc.paste();
                o.put("ok", ok);
                o.put("via", "clipboard");
                return o;
            }
            o.put("ok", false);
            o.put("error", "enable accessibility or the VNC Guard remote keyboard");
        } catch (Exception e) {
            try { o.put("ok", false); o.put("error", e.getMessage()); } catch (Exception ignored) {}
        }
        return o;
    }

    /**
     * Insert text at the cursor instead of replacing the field.
     *
     * ACTION_SET_TEXT (used by {@link #text}) replaces the whole content, so
     * per-keystroke typing from the browser would leave only the last
     * character. The IME path already inserts; the accessibility fallback
     * uses the clipboard and ACTION_PASTE, which respects the cursor.
     */
    public static JSONObject insert(Context c, String text) {
        JSONObject o = new JSONObject();
        try {
            if (text == null) text = "";
            RemoteImeService ime = RemoteImeService.get();
            if (ime != null && ime.commit(text)) {
                o.put("ok", true);
                o.put("via", "ime");
                return o;
            }
            GuardAccessibilityService svc = GuardAccessibilityService.get();
            if (svc != null) {
                ClipboardManager cm = (ClipboardManager) c.getSystemService(Context.CLIPBOARD_SERVICE);
                cm.setPrimaryClip(ClipData.newPlainText("vnc", text));
                boolean ok = svc.paste();
                if (ok) {
                    o.put("ok", true);
                    o.put("via", "clipboard");
                    return o;
                }
                ok = svc.setText(text);
                o.put("ok", ok);
                o.put("via", "setText");
                return o;
            }
            o.put("ok", false);
            o.put("error", "enable accessibility or the VNC Guard remote keyboard");
        } catch (Exception e) {
            try { o.put("ok", false); o.put("error", e.getMessage()); } catch (Exception ignored) {}
        }
        return o;
    }

    public static JSONObject clipboardGet(Context c) {
        JSONObject o = new JSONObject();
        try {
            ClipboardManager cm = (ClipboardManager) c.getSystemService(Context.CLIPBOARD_SERVICE);
            if (!cm.hasPrimaryClip() || cm.getPrimaryClip() == null) {
                o.put("ok", true);
                o.put("text", "");
                return o;
            }
            ClipData.Item item = cm.getPrimaryClip().getItemAt(0);
            o.put("ok", true);
            o.put("text", item.coerceToText(c).toString());
        } catch (Exception e) {
            try { o.put("ok", false); o.put("error", e.getMessage()); } catch (Exception ignored) {}
        }
        return o;
    }

    public static JSONObject clipboardSet(Context c, String text) {
        JSONObject o = new JSONObject();
        try {
            ClipboardManager cm = (ClipboardManager) c.getSystemService(Context.CLIPBOARD_SERVICE);
            cm.setPrimaryClip(ClipData.newPlainText("vnc", text == null ? "" : text));
            o.put("ok", true);
        } catch (Exception e) {
            try { o.put("ok", false); o.put("error", e.getMessage()); } catch (Exception ignored) {}
        }
        return o;
    }

    public static JSONObject wake(Context c) {
        JSONObject o = new JSONObject();
        try {
            PowerManager pm = (PowerManager) c.getSystemService(Context.POWER_SERVICE);
            PowerManager.WakeLock wl = pm.newWakeLock(PowerManager.FULL_WAKE_LOCK
                    | PowerManager.ACQUIRE_CAUSES_WAKEUP | PowerManager.ON_AFTER_RELEASE, "vncguard:wake");
            wl.acquire(5000);
            wl.release();
            o.put("ok", true);
        } catch (Exception e) {
            try { o.put("ok", false); o.put("error", e.getMessage()); } catch (Exception ignored) {}
        }
        return o;
    }

    public static void toast(Context c, String text) {
        new Handler(Looper.getMainLooper()).post(() -> {
            try { android.widget.Toast.makeText(c, text == null ? "" : text, android.widget.Toast.LENGTH_SHORT).show(); }
            catch (Exception ignored) {}
        });
    }

    public static JSONObject scroll(Context c, float dx, float dy, int duration, boolean normalized) {
        try {
            int[] s = DeviceInfo.screenSize(c);
            float cx = s[0] / 2f, cy = s[1] / 2f;
            if (normalized) { dx *= s[0]; dy *= s[1]; }
            return swipe(c, cx, cy, cx + dx, cy + dy, duration, false);
        } catch (Exception e) {
            JSONObject o = new JSONObject();
            try { o.put("ok", false); o.put("error", e.getMessage()); } catch (Exception ignored) {}
            return o;
        }
    }

    public static String focusedText() {
        GuardAccessibilityService svc = GuardAccessibilityService.get();
        if (svc == null) return "";
        try {
            AccessibilityNodeInfo n = svc.focused();
            return n == null ? "" : String.valueOf(n.getText());
        } catch (Exception e) {
            return "";
        }
    }
}
