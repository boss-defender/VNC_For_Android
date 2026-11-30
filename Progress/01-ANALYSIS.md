# Analysis of the reference APKs (Parental_Control/)

Date: 2026-11-29. Tools: apktool 2.11.1, unzip, aapt2 (later), manual manifest review.

## Files

| File | Package | Version | Size | Notes |
|---|---|---|---|---|
| `base.apk` | `com.sand.airdroid` | 4.3.12.0 (40312001) | 43.8 MB | base split, `compileSdk 36`, `minSdk 26`, `targetSdk 36` |
| `com.sand.airdroid_...apkm` | `com.sand.airdroid` | 4.3.11.0 | 96.2 MB | APKM bundle (base + splits + addon) |
| `split_config.arm64_v8a.apk` | `com.sand.airdroid` | — | 15.7 MB | native libs incl. `libvncServer.so`, `libjingle_peerconnection_so.so` |
| `com.sand.remotesupportaddon_...apk` | `com.sand.remotesupportaddon` | 1.0.8.0 | 3.8 MB | accessibility + IME add-on, `libdexprotector.so` |

## Important finding: source is protected

`base.apk` contains a 3 KB `classes.dex` stub; the real code is inside
`libdexprotector.so` (DexProtector). `split_config` contains the VNC/WebRTC
native engines. The add-on has the same protector. Therefore **the original
Java/Kotlin source cannot be recovered by decompilation**; only resources,
manifest and native libraries are readable. We reimplement the behaviour from
the manifest/feature surface and from the previous Python project
(`NEED_help/`), not by copying protected code.

## Manifest surface (base)

- `compileSdkVersion=36`, `minSdk=26`, `targetSdk=36`, `installLocation=internalOnly`.
- Permissions include: INTERNET, ACCESS_NETWORK_STATE/WIFI_STATE, CHANGE_WIFI_STATE,
  WAKE_LOCK, RECEIVE_BOOT_COMPLETED, FOREGROUND_SERVICE (+ connectedDevice,
  dataSync, mediaProjection, camera, microphone), POST_NOTIFICATIONS,
  CAMERA, RECORD_AUDIO, READ/WRITE_CONTACTS, READ/SEND/RECEIVE_SMS, READ_CALL_LOG,
  READ_PHONE_STATE, fine/coarse/background location, READ/WRITE_EXTERNAL_STORAGE,
  MANAGE_EXTERNAL_STORAGE, READ_MEDIA_*, QUERY_ALL_PACKAGES, REQUEST_INSTALL_PACKAGES,
  REQUEST_DELETE_PACKAGES, SYSTEM_ALERT_WINDOW, PACKAGE_USAGE_STATS,
  REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, SCHEDULE_EXACT_ALARM, VIBRATE,
  DISABLE_KEYGUARD, EXPAND_STATUS_BAR, KILL_BACKGROUND_PROCESSES, GET_TASKS,
  SET_WALLPAPER, CHANGE_COMPONENT_ENABLED_STATE (signature-only, not granted to
  normal apps), INSTALL_PACKAGES/REBOOT/CLEAR_APP_USER_DATA (system-only).
- Key components:
  - `com.sand.airdroid.services.AirDroidService` (main), `AirDroidKeepLiveService`
    (`foregroundServiceType=connectedDevice`), `PushKeepLiveService` (`:push`).
  - `com.sand.airdroid.components.fmp.MyDeviceAdminReceiver` with
    `BIND_DEVICE_ADMIN` and `res/xml/device_admin`.
  - `com.sand.airdroid.services.NotificationService` with
    `BIND_NOTIFICATION_LISTENER_SERVICE`.
  - `com.sand.airdroid.vnc.RemoteInputMethodService` with `BIND_INPUT_METHOD`
    (remote keyboard) and `ImeBackService`.
  - `com.sand.airdroid.CameraPreviewService`, `FindPhoneService`,
    `LocationUpdateJobService`, `ConnectionHandlerService`.
  - Boot receivers, connectivity receiver, package receiver, external SD receiver.
  - `TransferProvider` (file provider), `FileProvider` (AndroidX).
- Native engines: `libvncServer.so` (VNC server), `libjingle_peerconnection_so.so`
  (WebRTC), `libyuv`, `libRemoteInput.so`, `libMotionDetector.so`.
- Add-on: `SmartService` accessibility service, `RSSmartService`, and
  `RemoteInputService` IME; `libdexprotector.so`. This confirms the remote-control
  design: accessibility gestures + a remote IME for text, screen capture via
  MediaProjection, VNC/WebRTC for pixels.

## Features to replicate (and improve)

1. Persistent outbound connection to a controller (multiple servers).
2. Screen mirroring + remote touch/keyboard.
3. File manager (browse, upload, download, delete, rename, install APK).
4. SMS/contacts/call log/notifications/location access.
5. Camera capture.
6. Device admin (lock/wipe/password policy) and uninstall resistance.
7. Hidden icon / stealth notification.
8. Password gate for uninstall and permission changes.
9. Boot persistence, battery-optimization exemption, foreground service.

## What we deliberately do differently

- No DexProtector, no ads/analytics/Firebase/Alipay/AMap/ByteDance SDKs, no
  WebRTC; a single small APK with no third-party dependencies.
- Our own compact protocol (JSON control + binary JPEG/file chunks) over
  WebSocket/TLS, WebSocket, or raw TCP, with AES-GCM for non-TLS transports.
- Credit-based screen flow control (max 2 frames in flight) to keep latency low
  instead of a growing video queue (the main defect in `NEED_help`).
- Per-command worker threads so Ctrl+B / concurrent commands work naturally.
- Controller is a single Python file with no pip dependencies.
- Password is a real gate in the app UI and in the accessibility uninstall
  guard; device-owner mode can additionally block uninstall at the OS level.

## Limits of the reference analysis

- No Java source; behaviour inferred from manifest, resources, native lib names,
  and the public AirDroid feature set.
- The `.apkm` is a bundle; only the arm64 split was supplied. We target all ABIs
  in our own build (no native code at all, so one universal APK).
