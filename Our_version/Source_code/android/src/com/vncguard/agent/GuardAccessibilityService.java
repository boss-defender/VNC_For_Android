package com.vncguard.agent;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.hardware.HardwareBuffer;
import android.os.Build;
import android.os.Bundle;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Display;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;

/**
 * Remote input plus the password-protected uninstall/permission guard.
 *
 * The guard watches the system Settings/PackageInstaller screens.  If a screen
 * mentions VNC Guard together with Uninstall / Force stop / Deactivate / turn
 * off accessibility, an accessibility overlay asks for the parent password.
 * A correct password opens a 2-minute bypass; otherwise the screen is sent
 * back.  This is the practical non-device-owner protection; device owner mode
 * can additionally block uninstall at the OS level.
 */
public final class GuardAccessibilityService extends AccessibilityService {
    private static volatile GuardAccessibilityService INSTANCE;
    private static final long BYPASS_MS = 2 * 60 * 1000L;

    private WindowManager wm;
    private View overlay;
    private long bypassUntil = 0;
    private long lastPrompt = 0;
    private long lastScan = 0;
    private int wrong = 0;
    private final android.os.Handler handler =
            new android.os.Handler(android.os.Looper.getMainLooper());
    // PBKDF2 must never run on the service's main thread.
    private final java.util.concurrent.ExecutorService cryptoPool =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "guard-pw");
                t.setDaemon(true);
                return t;
            });

    public static GuardAccessibilityService get() { return INSTANCE; }

    /** Live check: the service process is connected, not just enabled in settings. */
    public static boolean isRunning() { return INSTANCE != null; }

    /**
     * Tap a key on the on-screen keyboard by its label ("Delete", "Enter",
     * "删除", "发送", ...).  The IME is a separate accessibility window, so
     * Backspace/Enter work without root or the custom remote IME.
     */
    public boolean tapImeKey(String... labels) {
        try {
            java.util.List<AccessibilityWindowInfo> windows = getWindows();
            if (windows == null) return false;
            for (AccessibilityWindowInfo w : windows) {
                if (w == null || w.getType() != AccessibilityWindowInfo.TYPE_INPUT_METHOD) continue;
                AccessibilityNodeInfo root = w.getRoot();
                if (root == null) continue;
                if (tapKeyNode(root, labels, 0)) return true;
            }
        } catch (Exception e) {
            Logx.w("Accessibility", "ime key: " + e.getMessage());
        }
        return false;
    }

    private boolean tapKeyNode(AccessibilityNodeInfo n, String[] labels, int depth) {
        if (n == null || depth > 25) return false;
        CharSequence t = n.getText();
        CharSequence d = n.getContentDescription();
        String s = ((t == null ? "" : t.toString()) + " "
                + (d == null ? "" : d.toString())).trim().toLowerCase();
        if (!s.isEmpty()) {
            for (String l : labels) {
                boolean cjk = l.codePoints().anyMatch(cp ->
                        Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN);
                // Exact match for Latin labels: a suggestion strip can also
                // contain the word "delete"; only CJK labels use contains().
                if (s.equals(l) || (cjk && s.contains(l))) {
                    AccessibilityNodeInfo click = n;
                    for (int i = 0; i < 3 && click != null && !click.isClickable(); i++) {
                        click = click.getParent();
                    }
                    if (click != null
                            && click.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                        return true;
                    }
                }
            }
        }
        for (int i = 0; i < n.getChildCount(); i++) {
            if (tapKeyNode(n.getChild(i), labels, depth + 1)) return true;
        }
        return false;
    }

    private static final long[] CONSENT_SCAN_MS = {300, 700, 1200, 1800, 2500, 3500, 5000, 7000, 10000, 14000, 19000, 25000};
    private android.os.PowerManager.WakeLock consentWake;
    private long lastConsentWake = 0;
    private long lastConsentClick = 0;

    /**
     * Look for the system "Start recording or casting" dialog a few times
     * after a capture request. Android 14+ asks once per session and offers
     * no persistent grant, so the owner would otherwise have to tap it every
     * time the stream restarts.
     */
    public static void scanForConsent() {
        GuardAccessibilityService s = INSTANCE;
        if (s == null) return;
        for (long delay : CONSENT_SCAN_MS) s.handler.postDelayed(s::tryConsent, delay);
    }

    /** Tap a node's centre with a dispatched gesture (fallback when the
     *  node exposes no clickable ancestor, e.g. HyperOS consent chips). */
    private boolean clickNodeByGesture(AccessibilityNodeInfo n) {
        try {
            android.graphics.Rect r = new android.graphics.Rect();
            n.getBoundsInScreen(r);
            if (r.width() <= 0 || r.height() <= 0) return false;
            android.graphics.Path path = new android.graphics.Path();
            path.moveTo(r.centerX(), r.centerY());
            GestureDescription gd = new GestureDescription.Builder()
                    .addStroke(new GestureDescription.StrokeDescription(path, 0, 80))
                    .build();
            return dispatchGesture(gd, null, null);
        } catch (Exception e) {
            return false;
        }
    }

    private void tryConsent() {
        try {
            if (!ScreenPermission.consentPending()) return;
            wakeScreenForConsent();
            if (acceptScreenConsent()) {
                // OEMs often chain two sheets (privacy switches -> system
                // confirm). Keep looking, but do not clear the flag until
                // the result actually arrives.
                handler.postDelayed(this::tryConsent, 500);
            }
        } catch (Exception e) {
            Logx.w("Accessibility", "consent: " + e.getMessage());
        }
    }

    private boolean acceptScreenConsent() {
        long now = System.currentTimeMillis();
        if (now - lastConsentClick < 600) return false;
        try {
            java.util.List<AccessibilityWindowInfo> windows = getWindows();
            if (windows != null) {
                for (AccessibilityWindowInfo w : windows) {
                    if (w == null) continue;
                    AccessibilityNodeInfo root = w.getRoot();
                    if (root == null) continue;
                    CharSequence owner = root.getPackageName();
                    if (owner != null && getPackageName().contentEquals(owner)) continue;
                    if (!isConsentWindow(root)) continue;
                    // Strong confirm first ("Start now" & friends). The
                    // "Entire screen" tab in the Android 14+ picker must
                    // only be clicked when no confirm button exists yet —
                    // otherwise DFS order clicks the tab forever and the
                    // dialog never confirms (regression seen on HyperOS).
                    if (clickAllow(root, 0, false)) {
                        lastConsentClick = now;
                        Logx.d("Accessibility", "screen consent accepted");
                        return true;
                    }
                    if (clickAllow(root, 0, true)) {
                        lastConsentClick = now;
                        Logx.d("Accessibility", "screen consent: entire-screen tab selected");
                        handler.postDelayed(this::tryConsent, 450);
                        return false;
                    }
                }
            }
            AccessibilityNodeInfo root = getRootInActiveWindow();
            if (root != null && isConsentWindow(root)) {
                if (clickAllow(root, 0, false)) {
                    lastConsentClick = now;
                    Logx.d("Accessibility", "screen consent accepted");
                    return true;
                }
                if (clickAllow(root, 0, true)) {
                    lastConsentClick = now;
                    handler.postDelayed(this::tryConsent, 450);
                    return false;
                }
            }
        } catch (Exception ignored) {}
        return false;
    }

    private void clickConsentNode(AccessibilityNodeInfo n) {
        // Gesture tap at the label centre first: on HyperOS/Android 16
        // SystemUI the consent button ignores accessibility ACTION_CLICK
        // (it reports success but the dialog stays), while a real touch
        // at its centre confirms (verified on-device). Fall back to
        // ACTION_CLICK on the node / a Button-class ancestor, and finally
        // to the outermost clickable ancestor (the vivo "id/yes" shape).
        if (clickNodeByGesture(n)) return;
        try {
            if (n.isClickable() && n.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return;
        } catch (Exception ignored) {}
        AccessibilityNodeInfo cur = n.getParent();
        AccessibilityNodeInfo buttonAncestor = null;
        AccessibilityNodeInfo outerClickable = null;
        for (int i = 0; i < 5 && cur != null; i++) {
            if (cur.isClickable()) {
                outerClickable = cur;
                String cls = cur.getClassName() == null ? "" : cur.getClassName().toString();
                if (cls.contains("Button")) { buttonAncestor = cur; break; }
            }
            cur = cur.getParent();
        }
        try {
            if (buttonAncestor != null && buttonAncestor.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return;
        } catch (Exception ignored) {}
        try {
            if (outerClickable != null) outerClickable.performAction(AccessibilityNodeInfo.ACTION_CLICK);
        } catch (Exception ignored) {}
    }

    private boolean clickAllow(AccessibilityNodeInfo n, int depth, boolean entireOnly) {
        if (n == null || depth > 20) return false;
        CharSequence t = n.getText();
        String s = t == null ? "" : t.toString().trim().toLowerCase();
        boolean allow;
        if (entireOnly) {
            allow = s.equals("entire screen") || s.equals("whole screen")
                    || s.equals("share entire screen") || s.equals("整个屏幕")
                    || s.equals("全部屏幕") || s.equals("共享屏幕");
        } else {
            allow = s.equals("start now") || s.equals("allow") || s.equals("start")
                    || s.equals("share") || s.equals("share screen") || s.equals("share your screen")
                    || s.equals("start sharing")
                    || s.equals("start screen sharing") || s.equals("start recording")
                    || s.equals("立即开始") || s.equals("开始录制") || s.equals("允许")
                    || s.equals("开始") || s.equals("分享") || s.equals("共享") || s.equals("确定") || s.equals("ok")
                    || s.equals("开始共享");
        }
        if (!allow) {
            CharSequence d = n.getContentDescription();
            String ds = d == null ? "" : d.toString().trim().toLowerCase();
            allow = ds.equals("start now") || ds.equals("allow") || ds.equals("share")
                    || ds.equals("立即开始") || ds.equals("开始录制") || ds.equals("允许")
                    || (entireOnly && (ds.equals("entire screen") || ds.equals("whole screen")));
        }
        if (allow) {
            Logx.d("Accessibility", "consent click label=" + s + " entire=" + entireOnly);
            clickConsentNode(n);
            return true;
        }
        // Some OEM dialogs expose the positive button without a label.
        if (!entireOnly) {
            String id = n.getViewIdResourceName();
            if (id != null && id.endsWith("button1")) {
                Logx.d("Accessibility", "consent click button1 id=" + id);
                clickConsentNode(n);
                return true;
            }
        }
        for (int i = 0; i < n.getChildCount(); i++) {
            if (clickAllow(n.getChild(i), depth + 1, entireOnly)) return true;
        }
        return false;
    }

    /**
     * Silent full-resolution screenshot (API 30+). The accessibility
     * service needs android:canTakeScreenshot="true"; no consent dialog is
     * involved. Blocks the calling command thread for at most 5 s.
     */
    public Bitmap takeScreenshotBitmap() {
        if (Build.VERSION.SDK_INT < 30) return null;
        final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        final Bitmap[] out = new Bitmap[1];
        try {
            takeScreenshot(Display.DEFAULT_DISPLAY, getMainExecutor(),
                    new TakeScreenshotCallback() {
                        @Override public void onSuccess(ScreenshotResult result) {
                            HardwareBuffer hb = result.getHardwareBuffer();
                            try {
                                Bitmap bmp = Bitmap.wrapHardwareBuffer(hb, result.getColorSpace());
                                if (bmp != null) out[0] = bmp.copy(Bitmap.Config.ARGB_8888, false);
                            } catch (Exception e) {
                                Logx.w("Accessibility", "screenshot: " + e.getMessage());
                            } finally {
                                try { hb.close(); } catch (Exception ignored) {}
                                latch.countDown();
                            }
                        }
                        @Override public void onFailure(int errorCode) {
                            Logx.w("Accessibility", "screenshot failed: " + errorCode);
                            latch.countDown();
                        }
                    });
            latch.await(5, java.util.concurrent.TimeUnit.SECONDS);
        } catch (Exception e) {
            Logx.w("Accessibility", "takeScreenshot: " + e.getMessage());
        }
        return out[0];
    }

    /** Cheap bounded scan: only windows that talk about recording/casting. */
    /** The consent sheet cannot draw while the display is off; wake it so
     *  the window exists and can be clicked (secure lock screens still
     *  show the sheet over the bouncer, where node clicks work). */
    private void wakeScreenForConsent() {
        try {
            android.os.PowerManager pm = (android.os.PowerManager)
                    getSystemService(Context.POWER_SERVICE);
            if (pm == null || pm.isInteractive()) return;
            long now = System.currentTimeMillis();
            if (now - lastConsentWake < 4000) return;
            lastConsentWake = now;
            if (consentWake == null) {
                consentWake = pm.newWakeLock(android.os.PowerManager.FULL_WAKE_LOCK
                        | android.os.PowerManager.ACQUIRE_CAUSES_WAKEUP
                        | android.os.PowerManager.ON_AFTER_RELEASE, "vncguard:consent");
                consentWake.setReferenceCounted(false);
            }
            consentWake.acquire(20000);
            Logx.d("Accessibility", "woke display for screen consent");
        } catch (Exception e) {
            Logx.w("Accessibility", "consent wake: " + e.getMessage());
        }
    }

    private boolean isConsentWindow(AccessibilityNodeInfo root) {        StringBuilder sb = new StringBuilder(256);
        collectText(root, sb, 0);
        String t = sb.toString().toLowerCase();
        return t.contains("record") || t.contains("cast") || t.contains("screen capture")
                || t.contains("screen sharing") || t.contains("share your screen")
                || t.contains("share screen") || t.contains("entire screen")
                || t.contains("screen recorder") || t.contains("start sharing")
                || t.contains("录制") || t.contains("录屏") || t.contains("投屏") || t.contains("投射")
                || t.contains("屏幕共享") || t.contains("屏幕内容") || t.contains("共享屏幕")
                || t.contains("屏幕录制") || t.contains("开始共享");
    }

    private boolean clickAllow(AccessibilityNodeInfo n, int depth) {
        if (n == null || depth > 20) return false;
        CharSequence t = n.getText();
        String s = t == null ? "" : t.toString().trim().toLowerCase();
        boolean allow = s.equals("start now") || s.equals("allow") || s.equals("start")
                || s.equals("share") || s.equals("start sharing") || s.equals("entire screen")
                || s.equals("whole screen") || s.equals("share entire screen")
                || s.equals("start screen sharing") || s.equals("start recording")
                || s.equals("立即开始") || s.equals("开始录制") || s.equals("允许")
                || s.equals("开始") || s.equals("分享") || s.equals("共享") || s.equals("确定") || s.equals("ok")
                || s.equals("整个屏幕") || s.equals("全部屏幕") || s.equals("共享屏幕") || s.equals("开始共享");
        if (!allow) {
            CharSequence d = n.getContentDescription();
            String ds = d == null ? "" : d.toString().trim().toLowerCase();
            allow = ds.equals("start now") || ds.equals("allow") || ds.equals("share")
                    || ds.equals("立即开始") || ds.equals("开始录制") || ds.equals("允许");
        }
        if (allow) {
            // Some OEM sheets wrap the label in a clickable row that only
            // looks like a button; the real handler is the outer Button.
            // Prefer the outermost clickable ancestor (vivo: id/yes).
            AccessibilityNodeInfo cur = n;
            AccessibilityNodeInfo click = null;
            for (int i = 0; i < 5 && cur != null; i++) {
                if (cur.isClickable()) click = cur;
                cur = cur.getParent();
            }
            if (click != null && click.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true;
            // Label node is not clickable itself (common on HyperOS
            // SystemUI sheets): tap its centre with a real gesture.
            if (clickNodeByGesture(n)) return true;
        }
        // Some OEM dialogs expose the positive button without a label.
        String id = n.getViewIdResourceName();
        if (id != null && id.endsWith("button1") && n.isClickable()
                && n.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true;
        for (int i = 0; i < n.getChildCount(); i++) {
            if (clickAllow(n.getChild(i), depth + 1)) return true;
        }
        return false;
    }

    @Override protected void onServiceConnected() {
        super.onServiceConnected();
        INSTANCE = this;
        wm = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
        Logx.d("Accessibility", "connected");
    }

    @Override public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null) return;
        // Independent of the uninstall guard: accept the screen-capture
        // dialog while a request is pending. Bounded to a few seconds.
        if (ScreenPermission.consentPending()) {
            int et0 = event.getEventType();
            if (et0 == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                    || et0 == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
                tryConsent();
            }
        }
        if (!Config.get(this).guardEnabled()) return;
        if (System.currentTimeMillis() < bypassUntil) return;
        // While the password prompt is visible, ignore everything behind it:
        // the prompt's own text mentions "uninstall", so scanning again would
        // re-trigger the guard and could dismiss the prompt with BACK.
        if (overlay != null) return;
        try {
            String pkg = event.getPackageName() == null ? "" : event.getPackageName().toString();
            if (pkg.equals(getPackageName())) return;
            if (!isGuardPackage(pkg)) return;
            int et = event.getEventType();
            if (et == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
                Logx.d("Guard", "window-state pkg=" + pkg);
            }
            // A tap/long-press on a dangerous action is the earliest signal.
            // Custom OEM buttons (MIUI app-info, launcher menus) often send
            // no click event at all, so the per-window scans below are the
            // main path; this covers AOSP/Google sheets that do.
            if (et == AccessibilityEvent.TYPE_VIEW_CLICKED
                    || et == AccessibilityEvent.TYPE_VIEW_LONG_CLICKED) {
                String clicked = eventText(event).toLowerCase();
                if (isDangerousWord(clicked)
                        && mentionsUs(screenText(true).toLowerCase())) {
                    promptNow("tap");
                }
                return;
            }
            if (et != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                    && et != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
                    && et != AccessibilityEvent.TYPE_WINDOWS_CHANGED) return;
            if (scanWindowsForGuard()) return;
            if (et == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
                // OEM sheets animate in and add their label buttons late.
                scheduleScan(350);
                scheduleScan(1000);
                scheduleScan(2000);
                scheduleScan(3500);
            }
        } catch (Exception e) {
            Logx.w("Accessibility", "event: " + e.getMessage());
        }
    }

    private boolean mentionsUs(String text) {
        return text.contains("vnc guard") || text.contains("com.vncguard.agent");
    }

    private static boolean isDangerousWord(String t) {
        return t.contains("uninstall") || t.contains("卸载") || t.contains("卸載")
                || t.contains("force stop") || t.contains("强行停止") || t.contains("強行停止")
                || t.contains("deactivate") || t.contains("停用");
    }

    /** Legacy phrase list (kept as one signal among several). */
    private static boolean isConfirmDialog(String text) {
        return text.contains("do you want to uninstall")
                || text.contains("uninstall this app")
                || text.contains("uninstall vnc guard")
                || text.contains("确定卸载") || text.contains("要卸载")
                || text.contains("卸载此应用") || text.contains("卸载 vnc guard")
                || text.contains("force stop this app") || text.contains("强行停止此应用")
                || text.contains("deactivate this device admin")
                || text.contains("停用此设备管理");
    }

    /** Text, button labels and view ids of one window (bounded). */
    private static final class WindowText {
        final StringBuilder text = new StringBuilder(1024);
        final java.util.List<String> buttons = new ArrayList<>();
        final java.util.List<String> ids = new ArrayList<>();
    }

    private long lastGuardScan = 0;
    private long lastGuardLogAt = 0;

    /**
     * Scan every guard-package window separately: the dangerous sheet is a
     * specific window (device-admin sheet, installer confirm, launcher
     * confirm), while the plain app-info page — which also mentions
     * "Uninstall" and our name — must stay usable. Per-window text keeps
     * the two apart on every OEM.
     */
    private boolean scanWindowsForGuard() {
        long now = System.currentTimeMillis();
        if (now - lastGuardScan < 400) return false;
        lastGuardScan = now;
        try {
            java.util.List<AccessibilityWindowInfo> windows = getWindows();
            if (windows == null) return false;
            String me = getPackageName();
            WindowText combined = new WindowText();
            java.util.List<String[]> perWindow = new ArrayList<>();   // [owner, text]
            java.util.List<WindowText> perWindowData = new ArrayList<>();
            for (AccessibilityWindowInfo w : windows) {
                if (w == null) continue;
                AccessibilityNodeInfo root = w.getRoot();
                if (root == null) continue;
                CharSequence ownerCs = root.getPackageName();
                String owner = ownerCs == null ? "" : ownerCs.toString();
                if (!owner.isEmpty() && me.equals(owner)) continue;   // our overlay
                if (!owner.isEmpty() && !isGuardPackage(owner)) continue;
                WindowText wt = collectWindow(root);
                String text = wt.text.toString().toLowerCase();
                if (text.isEmpty()) continue;
                combined.text.append(text).append(' ');
                combined.buttons.addAll(wt.buttons);
                combined.ids.addAll(wt.ids);
                perWindow.add(new String[]{owner, text});
                perWindowData.add(wt);
            }
            String all = combined.text.toString();
            if (mentionsUs(all) && now - lastGuardLogAt > 5000) {
                lastGuardLogAt = now;
                String tail = all.length() > 200 ? all.substring(all.length() - 200) : all;
                Logx.d("Guard", "combined len=" + all.length()
                        + " deact=" + all.contains("deactivate")
                        + " uninst=" + all.contains("uninstall")
                        + " buttons=" + combined.buttons + " tail=" + tail);
            }
            // Stage 1 (device-admin sheet) is judged on the combined
            // evidence: on HyperOS the sheet's buttons live in a separate
            // accessibility window from its title/list, so no single
            // window contains both our name and "Deactivate & uninstall".
            // The combination is still specific — app-info has no
            // "deactivate"/"device admin" wording together.
            if (mentionsUs(all) && isAdminSheet(all, combined)) {
                Logx.d("Guard", "admin-sheet (combined)");
                promptNow("admin-sheet");
                return true;
            }
            // Stage 2 (installer/launcher confirm sheets) is judged per
            // window, so the plain app-info page behind the sheet cannot
            // supply the app name while a question-less window supplies
            // the buttons (and vice versa the name may be in the sheet
            // itself, which is the common case).
            for (int i = 0; i < perWindow.size(); i++) {
                String owner = perWindow.get(i)[0];
                String text = perWindow.get(i)[1];
                WindowText wt = perWindowData.get(i);
                String reason = null;
                if (mentionsUs(text)) {
                    if (isUninstallConfirm(text, wt)) reason = "uninstall-confirm";
                    else if (isForceStopConfirm(text, wt)) reason = "force-stop-confirm";
                }
                if (reason == null && mentionsUs(all)) {
                    // Confirm wording in this window, our name in another
                    // (the app-info page behind a nameless confirm sheet).
                    if (isUninstallConfirm(text, wt)) reason = "uninstall-confirm-xw";
                    else if (isForceStopConfirm(text, wt)) reason = "force-stop-confirm-xw";
                }
                if (reason != null) {
                    Logx.d("Guard", reason + " in " + owner);
                    promptNow(reason);
                    return true;
                }
            }
        } catch (Exception e) {
            Logx.w("Guard", "scan: " + e.getMessage());
        }
        return false;
    }

    private WindowText collectWindow(AccessibilityNodeInfo root) {
        WindowText wt = new WindowText();
        collectWindowNode(root, wt, 0);
        return wt;
    }

    private void collectWindowNode(AccessibilityNodeInfo n, WindowText wt, int depth) {
        if (n == null || depth > 20 || wt.text.length() > 8000) return;
        CharSequence t = n.getText();
        CharSequence d = n.getContentDescription();
        String label = (t == null ? "" : t.toString()).trim();
        if (!label.isEmpty()) wt.text.append(label).append(' ');
        if (d != null && d.length() > 0) wt.text.append(d).append(' ');
        String cls = n.getClassName() == null ? "" : n.getClassName().toString();
        if (!label.isEmpty() && (n.isClickable() || cls.contains("Button"))) {
            wt.buttons.add(label.toLowerCase());
        }
        String id = n.getViewIdResourceName();
        if (id != null && !id.isEmpty()) wt.ids.add(id.toLowerCase());
        for (int i = 0; i < n.getChildCount(); i++) {
            collectWindowNode(n.getChild(i), wt, depth + 1);
            if (wt.text.length() > 8000) return;
        }
    }

    private static boolean hasButton(WindowText wt, String... labels) {
        for (String b : wt.buttons) {
            for (String l : labels) {
                if (b.equals(l) || b.contains(l)) return true;
            }
        }
        return false;
    }

    /**
     * The "this app is a device admin" sheet shown instead of the
     * uninstall confirm while admin is active (AOSP DeviceAdminAdd and
     * OEM variants). Catching it here — and cancelling it — is essential:
     * tapping its Deactivate button makes the system force-stop this app
     * (verified on HyperOS: SIGKILL ~35 ms after deactivation), which
     * also removes the accessibility service, so no later sheet could
     * ever be guarded. The activation screen (button "Activate", no
     * "deactivate") deliberately does not match.
     */
    private static boolean isAdminSheet(String text, WindowText wt) {
        boolean adminWord = text.contains("device admin") || text.contains("device administrator")
                || text.contains("设备管理") || text.contains("裝置管理");
        if (!adminWord) return false;
        boolean deactivate = text.contains("deactivate") || text.contains("停用")
                || text.contains("解除");
        boolean uninstall = text.contains("uninstall") || text.contains("卸载")
                || text.contains("卸載");
        boolean adminIds = false;
        for (String id : wt.ids) {
            if (id.endsWith("admin_name") || id.endsWith("admin_warning")
                    || id.endsWith("action_button")) { adminIds = true; break; }
        }
        if (deactivate && (uninstall || adminIds
                || hasButton(wt, "deactivate", "停用", "deactivate & uninstall"))) {
            return true;
        }
        // HyperOS hides the sheet's footer buttons from third-party
        // accessibility services (verified on-device: the tree ends at
        // "disable cameras"; only the shell's uiautomator sees them), so
        // the deactivate wording above never arrives. The active-admin
        // heading in the visible list is the reliable signal instead —
        // and it cannot be the activation screen, whose wording asks to
        // activate ("you are about to activate" / checkbox label).
        boolean activating = text.contains("about to activate") || text.contains("activating")
                || text.contains("activate this device admin")
                || text.contains("即将激活") || text.contains("激活此设备管理员");
        boolean activePhrase = text.contains("admin app is active")
                || text.contains("is active and allows")
                || (text.contains("管理员应用") && text.contains("已激活"));
        return activePhrase && !activating;
    }

    private static boolean isUninstallConfirm(String text, WindowText wt) {
        boolean uninstall = text.contains("uninstall") || text.contains("卸载")
                || text.contains("卸載");
        if (!uninstall) return false;
        if (isConfirmDialog(text)) return true;
        boolean question = text.contains("do you want") || text.contains("are you sure")
                || text.contains("?") || text.contains("确定要") || text.contains("是否")
                || text.contains("will be deleted") || text.contains("将被删除")
                || text.contains("卸载后");
        boolean okButton = hasButton(wt, "ok", "确定", "确认", "卸载", "卸載",
                "uninstall", "删除", "delete", "remove", "yes");
        // A question + a confirm button in the *same* window is a confirm
        // sheet on AOSP, Google, Samsung and HyperOS installers alike;
        // the app-info page has neither the question nor an OK button.
        return question && okButton;
    }

    private static boolean isForceStopConfirm(String text, WindowText wt) {
        boolean force = text.contains("force stop") || text.contains("强行停止")
                || text.contains("強行停止");
        if (!force) return false;
        boolean question = text.contains("?") || text.contains("sure")
                || text.contains("force stop this app") || text.contains("强行停止此应用");
        boolean okButton = hasButton(wt, "ok", "确定", "确认", "yes", "force stop", "强行停止");
        return question && okButton;
    }

    private void promptNow(String reason) {
        long now = System.currentTimeMillis();
        if (now - lastPrompt < 3000) return;
        lastPrompt = now;
        dismissAndPrompt(reason);
    }

    /** Re-read every window shortly after a state change, then prompt once. */
    private void scheduleScan(long delay) {
        handler.postDelayed(() -> {
            try {
                if (overlay != null || System.currentTimeMillis() < bypassUntil) return;
                if (!Config.get(this).guardEnabled()) return;
                scanWindowsForGuard();
            } catch (Exception e) {
                Logx.w("Guard", "scheduled scan: " + e.getMessage());
            }
        }, delay);
    }

    private static boolean isGuardPackage(String pkg) {
        return pkg.equals("android")              // some ROMs draw the sheet here
                || pkg.contains("settings")
                || pkg.contains("installer")        // AOSP, Google, MIUI, ColorOS, Samsung
                || pkg.contains("packageinstaller")
                || pkg.contains("launcher")         // some launchers draw the sheet
                || pkg.contains("home")             // MIUI/HyperOS launcher package
                || pkg.equals("com.miui.securitycenter")
                || pkg.equals("com.android.permissioncontroller")
                || pkg.equals("com.android.packageinstaller");
    }

    /**
     * Dismiss the dangerous system screen before showing the password prompt.
     * This works even when the OEM dialog is a system window above an
     * accessibility overlay; the password prompt then sits on the normal app
     * window and a correct password enables a short retry window.
     */
    private void dismissAndPrompt(final String reason) {
        // Prefer the dialog's own Cancel button: BACK can leave the app-info
        // page (where "Uninstall" is one tap away) or land on the launcher.
        if (!clickCancel()) {
            try { performGlobalAction(GLOBAL_ACTION_BACK); } catch (Exception ignored) {}
        }
        handler.postDelayed(() -> showOverlay(reason), 250);
    }

    /** Click a "Cancel"/"取消" button in any window, if one is present. */
    private boolean clickCancel() {
        try {
            java.util.List<AccessibilityWindowInfo> windows = getWindows();
            if (windows != null) {
                for (AccessibilityWindowInfo w : windows) {
                    if (w == null) continue;
                    AccessibilityNodeInfo root = w.getRoot();
                    if (root == null) continue;
                    CharSequence owner = root.getPackageName();
                    if (owner != null && getPackageName().contentEquals(owner)) continue;
                    if (findCancel(root, 0)) return true;
                }
            }
            AccessibilityNodeInfo root = getRootInActiveWindow();
            return root != null && findCancel(root, 0);
        } catch (Exception ignored) {
            return false;
        }
    }

    private boolean findCancel(AccessibilityNodeInfo n, int depth) {
        if (n == null || depth > 20) return false;
        CharSequence t = n.getText();
        CharSequence d = n.getContentDescription();
        // Cancel by label (EN/CJK) or by the ids OEM/AOSP sheets use
        // (cancel_button on DeviceAdminAdd, button2 in AOSP dialogs).
        String id = n.getViewIdResourceName();
        boolean idCancel = id != null && (id.endsWith("cancel_button")
                || id.endsWith("button2") || id.endsWith("/cancel"));
        if (equalsIgnoreCase(t, "cancel") || equalsIgnoreCase(t, "取消")
                || equalsIgnoreCase(t, "back") || equalsIgnoreCase(t, "返回")
                || equalsIgnoreCase(d, "cancel") || equalsIgnoreCase(d, "取消")
                || idCancel) {
            AccessibilityNodeInfo click = n;
            for (int i = 0; i < 4 && click != null && !click.isClickable(); i++) {
                click = click.getParent();
            }
            if (click != null && click.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true;
            if (clickNodeByGesture(n)) return true;
        }
        for (int i = 0; i < n.getChildCount(); i++) {
            if (findCancel(n.getChild(i), depth + 1)) return true;
        }
        return false;
    }

    private static boolean equalsIgnoreCase(CharSequence s, String v) {
        return s != null && v.equalsIgnoreCase(s.toString().trim());
    }

    private static String eventText(AccessibilityEvent e) {
        StringBuilder sb = new StringBuilder();
        if (e.getText() != null) for (CharSequence s : e.getText()) sb.append(s).append(' ');
        if (e.getContentDescription() != null) sb.append(e.getContentDescription()).append(' ');
        if (e.getClassName() != null) sb.append(e.getClassName());
        return sb.toString();
    }

    /**
     * Text and content descriptions of every interactive window, bounded.
     * OEM uninstall sheets sometimes live in a window that is not the
     * "active" root, so reading only getRootInActiveWindow() can miss the
     * label. Throttled because launcher content-change events are frequent.
     */
    private String screenText(boolean force) {
        long now = System.currentTimeMillis();
        if (!force && now - lastScan < 350) return "";
        lastScan = now;
        StringBuilder sb = new StringBuilder(512);
        try {
            java.util.List<AccessibilityWindowInfo> windows = getWindows();
            if (windows != null) {
                String me = getPackageName();
                for (AccessibilityWindowInfo w : windows) {
                    if (w == null) continue;
                    AccessibilityNodeInfo root = w.getRoot();
                    if (root == null) continue;
                    // Never read our own password overlay: its text contains
                    // "VNC Guard" and "uninstall" and would self-trigger.
                    CharSequence owner = root.getPackageName();
                    if (owner != null && me.contentEquals(owner)) continue;
                    collectText(root, sb, 0);
                    if (sb.length() > 12000) break;
                }
            }
        } catch (Exception ignored) {}
        if (sb.length() == 0) {
            try {
                AccessibilityNodeInfo root = getRootInActiveWindow();
                if (root != null) collectText(root, sb, 0);
            } catch (Exception ignored) {}
        }
        return sb.toString();
    }

    private void collectText(AccessibilityNodeInfo n, StringBuilder sb, int depth) {
        if (n == null || depth > 20 || sb.length() > 12000) return;
        CharSequence t = n.getText();
        if (t != null) sb.append(t).append(' ');
        CharSequence d = n.getContentDescription();
        if (d != null) sb.append(d).append(' ');
        int count = n.getChildCount();
        for (int i = 0; i < count; i++) {
            if (sb.length() > 12000) return;
            collectText(n.getChild(i), sb, depth + 1);
        }
    }

    private void showOverlay(String reason) {
        if (overlay != null) return;
        try {
            LinearLayout root = new LinearLayout(this);
            root.setOrientation(LinearLayout.VERTICAL);
            root.setPadding(dp(20), dp(18), dp(20), dp(16));
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(0xF0182430);
            bg.setCornerRadius(dp(14));
            bg.setStroke(dp(1), 0xFF2AA69A);
            root.setBackground(bg);

            TextView title = new TextView(this);
            title.setText("VNC Guard is protected");
            title.setTextColor(Color.WHITE);
            title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 19);
            title.setGravity(Gravity.CENTER);
            root.addView(title);

            TextView msg = new TextView(this);
            msg.setText("Enter the parent password to uninstall, stop, or change permissions.");
            msg.setTextColor(0xFFCFE8E5);
            msg.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            msg.setGravity(Gravity.CENTER);
            msg.setPadding(0, dp(8), 0, dp(10));
            root.addView(msg);

            EditText pw = new EditText(this);
            pw.setHint("Parent password");
            pw.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
            pw.setSingleLine(true);
            pw.setTextColor(Color.WHITE);
            pw.setHintTextColor(0xFF8AA6A3);
            root.addView(pw);

            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setPadding(0, dp(10), 0, 0);

            Button cancel = new Button(this);
            cancel.setText("Cancel");
            cancel.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
            cancel.setOnClickListener(v -> {
                removeOverlay();
                performGlobalAction(GLOBAL_ACTION_BACK);
            });
            row.addView(cancel);

            Button unlock = new Button(this);
            unlock.setText("Unlock");
            unlock.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
            unlock.setOnClickListener(v -> {
                final String s = pw.getText().toString();
                unlock.setEnabled(false);
                unlock.setText("Checking…");
                cryptoPool.execute(() -> {
                    final boolean ok = Config.get(this).checkPassword(s);
                    new android.os.Handler(getMainLooper()).post(() -> {
                        if (overlay == null) return;
                        unlock.setEnabled(true);
                        unlock.setText("Unlock");
                        if (ok) {
                            bypassUntil = System.currentTimeMillis() + BYPASS_MS;
                            wrong = 0;
                            removeOverlay();
                            Toast.makeText(this, "Unlocked for 2 minutes", Toast.LENGTH_SHORT).show();
                        } else {
                            wrong++;
                            pw.setText("");
                            Toast.makeText(this, "Wrong password", Toast.LENGTH_SHORT).show();
                            if (wrong >= 3) {
                                removeOverlay();
                                performGlobalAction(GLOBAL_ACTION_BACK);
                            }
                        }
                    });
                });
            });
            row.addView(unlock);
            root.addView(row);

            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    Build.VERSION.SDK_INT >= 22 ? WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
                            : WindowManager.LayoutParams.TYPE_SYSTEM_ALERT,
                    // No FLAG_NOT_TOUCH_MODAL: the window must be modal so a
                    // tap on "Uninstall" behind the overlay cannot get through.
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                            | WindowManager.LayoutParams.FLAG_SECURE,
                    android.graphics.PixelFormat.TRANSLUCENT);
            lp.gravity = Gravity.CENTER;
            lp.x = 0;
            lp.y = 0;
            lp.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE;
            wm.addView(root, lp);
            overlay = root;
            pw.requestFocus();
            Logx.d("Guard", "overlay shown (" + reason + ")");
        } catch (Exception e) {
            Logx.w("Accessibility", "overlay: " + e.getMessage());
        }
    }

    private void removeOverlay() {
        if (overlay == null) return;
        try { wm.removeView(overlay); } catch (Exception ignored) {}
        overlay = null;
        Logx.d("Guard", "overlay removed");
    }

    private int dp(int v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics());
    }

    @Override public void onInterrupt() {}

    @Override public void onDestroy() {
        removeOverlay();
        cryptoPool.shutdownNow();
        if (INSTANCE == this) INSTANCE = null;
        super.onDestroy();
        Logx.d("Accessibility", "destroyed");
    }

    // ------------------------------------------------------------ remote input
    public boolean dispatch(GestureDescription gd) {
        try {
            return dispatchGesture(gd, null, null);
        } catch (Exception e) {
            return false;
        }
    }

    public boolean global(int action) {
        try {
            return performGlobalAction(action);
        } catch (Exception e) {
            return false;
        }
    }

    public AccessibilityNodeInfo focused() {
        try {
            AccessibilityNodeInfo root = getRootInActiveWindow();
            if (root == null) return null;
            AccessibilityNodeInfo n = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
            return n != null ? n : root;
        } catch (Exception e) {
            return null;
        }
    }

    public boolean setText(String text) {
        try {
            AccessibilityNodeInfo n = focused();
            if (n == null) return false;
            Bundle args = new Bundle();
            args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text);
            boolean ok = n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args);
            if (!ok) {
                n.performAction(AccessibilityNodeInfo.ACTION_FOCUS);
                ok = n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args);
            }
            return ok;
        } catch (Exception e) {
            return false;
        }
    }

    public boolean paste() {
        try {
            AccessibilityNodeInfo n = focused();
            return n != null && n.performAction(AccessibilityNodeInfo.ACTION_PASTE);
        } catch (Exception e) {
            return false;
        }
    }
}
