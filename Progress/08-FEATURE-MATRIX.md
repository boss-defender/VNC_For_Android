# Feature matrix — VNC Guard

Last updated: 2026-11-30 (release 1.2.3).

Status legend:

- **Impl** — implemented; the core paths were exercised on the vivo V2338A
  (Android 16) during sessions 10–15. Rows not touched since then may still
  need a fresh regression check.
- **Root/Admin** — an extra privilege is needed for full functionality.
- **Gap** — missing or partial.

---

## 1. Connectivity / server model

| Feature | Controller side | Android implementation | Needs | Status |
|---|---|---|---|---|
| HTTPS (WebSocket/TLS) primary | `--https`, default 8443 | `Tls.connectTls` + `WsTransport` on `/agent` | CAMERA/etc. not needed; INTERNET | Impl |
| HTTP (WebSocket) | `--http`, default 8080 | `Tls.connectRaw` + `WsTransport` | INTERNET | Impl |
| Raw TCP | `--tcp`, default 9443 | `Tls.connectRaw` + `TcpTransport` | INTERNET | Impl |
| Unified port (auto TLS/HTTP/TCP) | `--unified`, default 4444 | first-byte peek in `_handle_unified_conn` | INTERNET | Impl; verified through Tailscale Funnel |
| Automatic transport fallback | per-server candidates | `Link.endpointsFor` (configured, 443, 8443, 8080, 9443) | INTERNET | Impl |
| AES-256-GCM on HTTP/TCP | `SecureChannel` | `SecureChannel` | — | Impl |
| Password auth (HMAC challenge) | `AgentConn._handshake` | `Link.handshake` + `Crypto` | — | Impl |
| TLS pinning | prints pin | `Tls` pin check | — | Impl |
| Self-signed TLS | auto cert via `openssl` | `insecure=true` option | — | Impl |
| Up to 5 servers | device list | `Config` + `LinkManager` | — | Impl |
| Add server with `+` | UI Settings tab / `server_add` | `SetupActivity.serverDialog` | — | Impl |
| Knock all servers | `devices` shows each link | one `Link` per enabled server | — | Impl |
| Enable/disable server | `server_toggle` | `Config.updateServer` | — | Impl |
| Remove server (controller) | `server_remove` | `Config.removeServer` | — | Impl |
| Remove/stop server (password) | `password` / `server_*` | password-gated Setup UI | password | Impl |
| Auto reconnect | `AgentConn` | `Link.runLoop` — flat 1 s retry, no backoff | — | Impl |
| Heartbeat/RTT | ping/pong | `Link` heartbeat | — | Impl |
| Boot persistence | — | `BootReceiver`, `App`, 15-min watchdog alarm | RECEIVE_BOOT_COMPLETED | Impl (force-stop still blocks; vendor autostart lists may too) |
| Network reconnection | — | `Link` 1 s ping/5 s timeout + 1 s retry; `NetworkCallback`; candidate fallback; endpoint memory | ACCESS_NETWORK_STATE | Impl |
| Sleep / Doze | — | partial wake lock + Wi-Fi `LOW_LATENCY` + battery-exemption card | battery exemption for network | Impl (Doze blocks non-exempt apps) |
| Default ports | 8443/8080/9443 | `Config.defaultPort` matches | — | Fixed |

---

## 2. Screen and remote control

| Feature | Command | Android implementation | Needs | Status |
|---|---|---|---|---|
| Screen mirroring | `screen_start` / `screen_stop` | `ScreenStreamer` (MediaProjection + ImageReader + JPEG); projection kept 90 s across link loss, resumed by `resumeFor` | consent, auto-accepted by the accessibility service (still per session on 14+) | Impl |
| Credit flow (2 frames max) | `screen_ack` | `ScreenStreamer` credits | — | Impl |
| Tap / swipe / pinch / scroll | `input` | `InputController` accessibility gestures | accessibility | Impl |
| Mouse control in the browser | `input` (pointer/wheel) | screen tab: click=tap, drag=swipe, wheel=scroll, right-click=Back; buttons for swipe left/right/up/down and scroll up/down | accessibility | Impl |
| Keyboard control in the browser | `input action=insert/key` | page-wide keydown (skips form fields); printable text batched into `insert` | accessibility (or IME) | Impl |
| Keys (home/back/recents/power/volume/lock) | `input action=key` | `InputController.key` | accessibility | Impl |
| Type text | `input action=text` | `InputController.text`; `ime_text` for IME | accessibility (or IME) | Impl |
| Optional remote keyboard | `ime_text` / `ime_key` | `RemoteImeService` | user selects the IME | Impl |
| Screenshot | `screenshot` | `ScreenStreamer.screenshot`: AccessibilityService `takeScreenshot` (silent), then live frame, then root, then consent | none (accessibility) / consent fallback | Impl |
| Silent screenshot stream | `render_start` / `render_stop` | `ScreenStreamer.startRender`: timer 0.5–300 s, `takeScreenshotBitmap` → JPEG → `T_SCREEN`; no MediaProjection, no consent, no status-bar chip | accessibility (API 30+) | Impl |
| Camera render (front/back) | `camera_render_start` / `camera_render_stop` | `CameraRender`: persistent Camera2 session, JPEG every 0.1 s–24 h (default 1 s) as `T_SCREEN`; rotation-aware; a drained `TEMPLATE_PREVIEW` repeating request keeps AE/AWB/AF converged (no white/black frames after a lighting change) and each still fires AE precapture | CAMERA | Impl; verified on vivo (back + front, changing frames) |
| Live microphone | `mic_live_start` / `mic_stop` | `MicCapture`: AudioRecord 16 kHz mono 16-bit, 40 ms chunks as `T_AUDIO`; browser plays via Web Audio | RECORD_AUDIO + `microphone` FGS type | Impl; verified on vivo |
| Record microphone | `mic_record` | `MicCapture.beginRecord`: 0.5–600 s (default 5), WAV in app cache; controller downloads it and deletes the phone copy | RECORD_AUDIO | Impl; verified 3.00 s WAV |
| Camera + mic live | `mic_video_start` (`seconds:0`) | camera render frames + live audio in one command; **view only** in the browser | CAMERA + RECORD_AUDIO + FGS types | Impl; verified on vivo |
| Camera + mic record (MP4) | `mic_video_record` / `mic_video_stop` | `AvRecorder`: Camera2 + `MediaRecorder` → **H.264 + AAC MP4**, 1–600 s, back/front, ≤1280 px, saved to `Movies/VNCGuard/`; controller copies it to `downloads/`; early stop finalises the file | CAMERA + RECORD_AUDIO + `MANAGE_EXTERNAL_STORAGE` + FGS types | Impl; verified on vivo (3 s back/front, 20 s) |
| Screen render, view only | `render_start` with `view_only:true` (`screen-render-no-click`) | same silent screenshot stream, but the page never sends `input`; hint says view only; controller replays it after a reload | accessibility (API 30+) | Impl; verified in headless Chrome |
| Normalized touch from browser | UI sends normalized coords | `InputController` scales | — | Impl |
| Low-latency video codec | — | JPEG only | — | **Gap** (JPEG, 5–15 fps) |

---

## 3. Files and transfers

| Feature | Command | Android implementation | Needs | Status |
|---|---|---|---|---|
| List directory | `file_list` | `FileManager.list` | all-files on 30+ | Impl |
| Stat | `file_stat` | `FileManager.stat` | — | Impl |
| Read chunk (base64) | `file_read` | `FileManager.read` | — | Impl |
| Write chunk (base64) | `file_write` | `FileManager.writeChunk` | — | Impl |
| Delete (recursive/confirm) | `file_delete` | `FileManager.delete` | — | Impl |
| Create folder | `file_mkdir` | `FileManager.mkdirs` | — | Impl |
| Rename/move | `file_rename` | `FileManager.rename` | — | Impl |
| Upload from controller | `file_put` + `T_FILE_UP` + `file_end` | `TransferManager.beginUpload` | — | Impl |
| Download to controller | `file_get` + `T_FILE_DOWN` + acks | `TransferManager.beginDownload` | — | Impl |
| Resume transfers | offset/hash | `TransferManager` | — | Impl |
| Cancel transfer | `file_cancel` | `TransferManager.cancel` | — | Impl |
| Browser upload (`/upload`) | HTTP → `file_put` | `Handler._read_body_to_file` | — | Impl |
| Folder download (zip on device) | `file_zip` + `file_get` | `FileManager.zip`: sorted tree, empty dirs kept, symlink guard; controller downloads one stream and deletes the temp zip | — | Impl |
| Folder download destination | `file_zip` + `file_get` | browser prompts for a save path; controller extracts the zip there (absolute/`..` entries rejected) or keeps the zip if cancelled | — | Impl; verified 199 files |
| Upload destination | `file_put` | browser shows the current folder; uploads go there via `joinPath` | — | Impl |
| Search files/folders/content | `file_search` | `FileSearch`: iterative BFS, canonical-path dedup, no dir symlinks, 25 s deadline, 2000 hits; name contains or BMH content search with line + snippet | all-files on 30+ | Impl; 50 hits in 3.4 s |
| Folder upload (nested) | `file_put` per file | browser `webkitdirectory` → `webkitRelativePath`, 3 workers; `FileManager.resolve(forWrite)` makes parents | — | Impl |
| Browser download (`/downloads/`) | streamed | `Handler._serve_download` | — | Impl |
| Scoped-storage-only devices | — | `requestLegacyExternalStorage` / MANAGE | all-files | Impl (policy risk) |

---

## 4. Apps

| Feature | Command | Android implementation | Needs | Status |
|---|---|---|---|---|
| List installed apps | `apps` | `AppManager.list` | `QUERY_ALL_PACKAGES` on 30+ | Impl |
| App details | `app_details` | `AppManager.details` | package visibility | Impl |
| Open app | `app_open` | `AppManager.open` | — | Impl |
| Force stop | `app_force_stop` | `AppManager.forceStop` | root/admin for other apps | Impl |
| Enable/disable | `app_enable` / `app_disable` | `AppManager.setEnabled` | root/admin | Impl |
| Install APK | `app_install` | `AppManager.install` | REQUEST_INSTALL_PACKAGES; root/owner for silent | Impl — the non-root “prompt” path may be blocked by background-activity limits on Android 10+; root or device-owner session is reliable |
| Upload + install from browser | `/upload` + `app_install` | `SetupActivity`/`AppManager` | unknown sources | Impl |
| Uninstall | `app_uninstall` | `AppManager.uninstall` | REQUEST_DELETE_PACKAGES | Impl |
| Restrict an app | — | `app_disable` / force stop | root/admin | Partial |

---

## 5. Personal data

| Feature | Command | Android implementation | Needs | Status |
|---|---|---|---|---|
| Read SMS | `sms` | `SmsStore.list` | READ_SMS | Impl |
| Send SMS | `sms_send` | `SmsStore.send` | SEND_SMS | Impl |
| Unread count | `sms_unread` | `SmsStore.unread` | READ_SMS | Impl |
| New-SMS events | `event: sms` | `SmsStore` observer | READ_SMS | Impl |
| Contacts | `contacts` | `ContactsStore.list` | READ_CONTACTS | Impl |
| Call log | `calls` | `CallLogStore.list` | READ_CALL_LOG | Impl |
| Notifications list | `notifications` | `NotificationWatcher.snapshot` | notification access | Impl |
| Dismiss notification | `notification_dismiss` | `NotificationWatcher.dismiss` | notification access | Impl |
| Send notification/alert | `notification_send` | `Stealth.alert` | POST_NOTIFICATIONS on 33+ | Impl |
| Notification events | `event: notification` | `NotificationWatcher` | notification access | Impl |
| Location (one-shot) | `location` | `LocationService.get` | fine/coarse (+background) | Impl |
| Location status | `location_status` | `LocationService.status` | — | Impl |
| Find device (ring/vibrate + location) | `find {seconds}` / `find_stop` | `FindDevice`: 880/1245 Hz two-tone siren on `USAGE_ALARM` at max alarm volume (unmutes if muted), wakelock + repeating vibration, user volume restored in `finally`; `seconds` 0–86400, 0 = until `find_stop`; a second `find` re-times the running siren | VIBRATE, MODIFY_AUDIO_SETTINGS | Impl; verified on vivo (10 s exact, silent mode, stop) |
| Clipboard get/set | `clipboard_get` / `clipboard_set` | `InputController` | accessibility; background limits on 10+ | Impl |
| Battery / network info | `battery`, `wifi`, `mobile_data` | `DeviceInfo`, `CommandDispatcher` | root for toggles | Impl |
| Logcat | `logcat` | `ShellRunner` | root for full logs | Impl |

---

## 6. Device admin / protection

| Feature | Command | Android implementation | Needs | Status |
|---|---|---|---|---|
| Device admin status/request | `admin_status` / `add_admin` | `DeviceAdminController` | user confirms | Impl |
| Lock device | `lock` | `DeviceAdminController.lock` | device admin | Impl |
| Wipe device | `wipe` (confirm `WIPE`) | `DeviceAdminController.wipe` | device admin | Impl |
| Reboot | `reboot` | `DeviceAdminController.reboot` | device owner/root | Impl |
| Disable camera | `camera_disabled` | `DeviceAdminController` | device owner | Impl |
| Block uninstall | `uninstall_blocked` | `DeviceAdminController` | device owner | Impl |
| Device-owner instructions | `device_owner` | `DeviceAdminController.status` adds `can_set_owner` and the exact `owner_command` | ADB provisioning | Impl |
| Become / drop device owner | `device_owner_set` / `device_owner_clear` | `DeviceAdminController`: `dpm set-device-owner` when root is available, otherwise `ok:false, needs_root:true` + the adb command; `clearDeviceOwner` for the reverse | ADB (`dpm`) on a phone with **no accounts**, or root | Impl; vivo has 13 accounts, so adb is the only path |
| Password gate (UI) | `password` | `SetupActivity` + `Config` | password | Impl |
| Uninstall/force-stop guard | — | `GuardAccessibilityService` overlay; MIUI/HyperOS installer + launcher packages; Cancel-click then BACK; forced rescans; Chinese labels | accessibility on + service connected | Impl (bypassable; live health alert when the service dies) |
| Hidden launcher icon | `icon {hidden}` | `Stealth.setIconHidden` + `nudgeLauncher` (HOME + `com.miui.home`) + `applyIconState` + UI refresh button | — | Impl (policy risk; launcher cache may lag until restart/reboot) |
| Stealth notification | `stealth {enabled}` | `Stealth` (MIN channel, transparent status icon) | — | Impl (policy risk) |
| Hide service notification | — | `Stealth.serviceNotificationHidden` + channel settings (vivo path: VNC Guard → Category → System service) | user turns the channel off | Impl; verified: shade empty, `isForeground=true`, stream still works |
| Guard toggle | `guard {enabled}` | `Config.setGuardEnabled` | — | Impl |
| Secret dialer code | `*#*#8422#*#*` | `DialerReceiver` | — | Impl |
| Change password (controller) | `password {old,new}` | `Config.changePassword` + link reload | old password | Impl |
| Restart/stop agent | `restart` / `stop` | `AgentService` | — | Impl |

---

## 7. Device info / permissions

| Feature | Command | Implementation | Status |
|---|---|---|---|
| Device inventory | `info` | `DeviceInfo.json` | Impl |
| Permission status | `permissions` | `Perms.json` | Impl |
| Open Android settings screen | `open_settings {what}` | `CommandDispatcher.openSettings` | Impl |
| Open URL | `open_url` | `Intent.ACTION_VIEW` | Impl |
| Toast | `toast` | `InputController.toast` | Impl |
| Settings get | `settings_get` | `Settings.System/Secure/Global` | Impl (root for some) |
| Log dump | `log` | `Logx.dump` | Impl |
| Shell / exec (one-shot) | `shell`, `exec` | `ShellRunner` | Impl |
| Interactive terminal | `shell_open/input/signal/close/status` | `ShellSession` on a **real PTY** (`libptyexec.so` → `forkpty` + relay); interactive prompts, echo, Tab and job control; pipe fallback | Impl; verified with a two-question script, `read`, `cat`, Ctrl+C, Ctrl+Z stop and Ctrl+B background |
| Shell stop / background | `shell_signal` `TERM` / `BG` | foreground pgrp from `/proc/<pid>/stat` field 8; `BG` = SIGTSTP + `bg`; TERM escalates to KILL | Impl; verified on the vivo (5/5 fast stops, 3/3 backgrounds) |
| upex (run uploaded script) | `upex` | `CommandDispatcher.upex` | Impl |
| Volume / brightness | `volume`, `brightness` | `CommandDispatcher` | WRITE_SETTINGS for brightness | Impl |
| Wake screen | `wake` | `InputController.wake` | Impl |
| Camera photo | `camera {facing}` | `CameraCapture` | CAMERA | Impl |
| Cancel command | `cancel` | `CommandDispatcher` | Impl |
| Ping | `ping2` | `CommandDispatcher` | Impl |

---

## 8. Controller-only features

| Feature | Status |
|---|---|
| Terminal UI (devices/use/info/screen/tap/swipe/key/text/shell/term/ls/get/put/shot/camera/loc/notif/sms/contacts/calls/apps/install/uninstall/open/servers/addserver/password/hide/stealth/guard/restart/stopagent/raw) | Impl |
| Browser UI (Screen/Files/Apps/Messages/Device/Shell/Settings/Raw) | Impl |
| Binary screen frames to browser | Impl |
| Multiple browser clients | Impl |
| Mode commands run in click order | Impl — one worker per browser client serialises screen/render/camera/mic start-stop, so a slow Stop cannot land after the next Start |
| Find controls on the Screen tab | Impl — top row: seconds box, **Ring**, **Stop sound** (Device tab has the same pair as `#findsecs2`) |
| Device registry + events broadcast | Impl |
| File downloads to `vnc_controll_data/downloads/<device>/` | Impl |
| HTTP `/upload`, `/downloads/`, `/command`, `/status`, `/health` | Impl |
| Auto self-signed TLS + printed SHA-256 pin | Impl |
| Data-dir override | Impl |
| Headless mode (`--no-terminal`) | Impl |
| Python-only (stdlib) | Impl (optional `cryptography` acceleration) |

---

## 9. Gaps and honest limitations

1. **Regression coverage varies.** Sessions 10–16 verified connect, screen,
   input (including IME Backspace/Enter), screenshots, render, camera render,
   microphone, search, file/folder transfer and stealth on the vivo. Older
   rows (SMS, calls, admin, camera) have not been re-run since they were
   written.
2. **No speaker/call audio.** Microphone live streaming and WAV recording
   work; Android does not allow normal apps to capture the call/speaker mix.
3. **JPEG screen only**; no H.264/WebRTC low-latency path.
4. **`upex` parallel semantics** are not the full `NEED_help/upex` feature; it
   runs one uploaded script, not a parallel fan-out with rules 1–4. Review
   `NEED_help/upex-feature/` if that behaviour is required.
5. **App restrictions** are limited to disable/force-stop; no per-app policy
   engine.
6. **Play Store policy**: hidden icon, stealth notification, accessibility-based
   uninstall blocking, SMS/Call Log, `MANAGE_EXTERNAL_STORAGE`,
   `QUERY_ALL_PACKAGES` are policy conflicts. See `07`.
7. **iOS controller** is only “whatever Python environment is available”; not
   verified.
8. **Android 17 / API 36** is not installed; only API 35 is.
9. **No localization** beyond English strings.
10. **No automatic tests** yet (P0-4 in `06`).