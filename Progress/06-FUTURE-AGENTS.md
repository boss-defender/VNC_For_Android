# Future agents — continuation plan

Last updated: 2026-11-30 (session 16, release 1.2.1).

Read `00-START-HERE.md` first, then the newest entry in `05-WORKLOG.md`.
This file is the handoff: where the project stands, what must not break, and
what to build next.

---

## 1. Mission and definition of done

A lightweight, fast, reliable parental-control / remote-support system:

- **Android agent** `vnc_client.apk` (`com.vncguard.agent`), Android 7
  (API 24) → 16, signed, no third-party libraries, outbound-only.
- **Python controller** `vnc_controll.py`, stdlib-only, terminal + browser UI,
  HTTPS/HTTP/TCP/unified.
- Screen mirroring and remote mouse/keyboard, files and folders, apps, SMS,
  contacts, call log, notifications, location, camera, shell, device admin,
  hidden icon, stealth notification, password-gated uninstall.
- Reconnects every second, forever; quitting the controller never stops the
  phone.
- `Progress/` always current.

**Done for a release:** fresh install → set password → add server → connect →
screen/input/files/shell work on a real device → tests green → APK signed and
hashed → Progress updated.

---

## 2. Current position (start here)

### Release state

| Item | Value |
|---|---|
| Version | **1.3.0**, versionCode **31** |
| APK | `Our_version/Apps/vnc_client.apk`, 194,052 bytes |
| APK SHA-256 | `38aca8d3dde677827b715d5c5ff3edff8eac76044ddd7ed98a3dd38e742b7a39` |
| Signer | `CN=VNC Guard`, cert SHA-256 `42594852…77ba1a1` |
| Controller | `Our_version/vnc_controll.py`, 4,914 lines |
| Controller SHA-256 | `d567457ebc6de42916d8185ea3280884dcf340bffb74e25b6e3e2beadb8e1cd3` |
| Tests | `Work/tests/run_all.py` → **87/87 OK** |
| Default server | **none** (`DEFAULT_SERVER` defaults to empty) |
| README | `README.md` at the project root |

### Verified on the real device (vivo V2338A, Android 16 / SDK 36)

- Password setup, server add, HTTPS/HTTP/TCP/unified connect, 1 s reconnect.
- Screen stream (MediaProjection, auto-accepted consent), 90 s projection
  survival across controller restarts.
- Mouse click/drag/wheel, six swipe/scroll buttons, typing, IME Backspace and
  Enter (Notes app: two lines, character deletion).
- Silent screenshot (`screenshot`, no dialog, no chip).
- `screenshot-render` at 0.5 s: 13 frames in ~6 s, no "Sharing screen" chip.
- File upload/download, folder upload (nested paths, SHA-256 match), folder
  download as zip (empty dirs preserved) and **folder download to a chosen
  controller folder** (unzipped there, 199 files / 87 MB in ~150 s).
- **Camera render** front/back every N seconds as `T_SCREEN` frames
  (persistent Camera2 session, rotation-correct JPEG).
- **Microphone**: live 16 kHz mono stream in the browser, recorded WAV
  (`mic-record 3` → 3.00 s), and camera+mic combined modes.
- **Camera + mic MP4** (`mic_video_record`): back and front 3 s files are
  `h264 1280x960` video with an `aac` track, saved in `Movies/VNCGuard/`;
  the controller copies them to `downloads/` and the browser plays them.
  A 20 s request produced a 20 s file; `mic_video_stop` finalises early.
- **View-only modes**: camera render, live camera+mic and
  `screen-render-no-click` send no `input` on wheel/click; normal screen and
  normal render still control the phone. A reloaded page restores the mode.
- **File search**: 50 content hits over `/sdcard` in 3.4–7.9 s with line
  numbers and snippets.
- Stealth: hidden notification channel leaves the shade empty while
  `isForeground=true`; the stream still works.
- Controller restart takeover (pid file), port fallback, clean `quit`/Ctrl+C.

### What is not done / not re-tested

- Play Store policy review and declarations (`07`); the current feature set
  likely needs a "visible mode" variant for Play.
- Speaker/phone-call audio capture — Android blocks it for normal apps.
  Microphone (live + WAV recording) is implemented and verified.
- H.264/WebRTC screen path — JPEG only.
- Live preview while recording an MP4 — deliberately dropped (a preview
  surface starved the encoder on the vivo). The UI shows recording state and
  the saved file instead.
- Continuous location/geofencing — one-shot fixes only.
- Localisation — English strings only.
- Windows/macOS controller paths — work in principle, lightly tested.
- Android 7–13 runtime testing — only Android 16 hardware is available.

### Environment facts

- Work in `/home/boss/Music/VNC_For_Android`; no git repo yet (the owner plans
  to publish it on GitHub — keep secrets and hostnames out of the tree).
- Device: vivo V2338A over wireless ADB, when paired:
  `adb -s 'adb-10CE9N1J64003DQ-ByVyyK._adb-tls-connect._tcp' …`.
  Use `install -r --no-incremental` (the incremental path stalls for minutes).
  ADB may be off; the app's own network link is independent of ADB.
- SDK: `Work/tools/sdk/build-tools/35.0.1`,
  `Work/tools/sdk/platforms/android-35/android.jar`.
- Python 3.14.8; `cryptography` 50.0.2 optional; JDK 25 (`javac --release 8`).
- `openssl`, `zip`, `apktool`, `node` available.
- Shell is **fish**; use `bash -c '…'` for POSIX loops/heredocs.

---

## 3. Build, test, release

### Build

```bash
cd /home/boss/Music/VNC_For_Android
VERSION_NAME=1.1.12 VERSION_CODE=23 \
  Our_version/Source_code/android/build.sh
```

`DEFAULT_SERVER` is empty by default. For a local test build only:
`DEFAULT_SERVER=https://192.168.1.20:8443 ./build.sh`.

The script cleans `build/`, regenerates `DefaultServer.java`, compiles,
dexes, aligns, signs and prints the certificate. Output overwrites
`Our_version/Apps/vnc_client.apk` (and `.idsig`).

### Test

```bash
cd Work/tests && python3 run_all.py     # must stay 84/84
python3 -m py_compile ../Our_version/vnc_controll.py
```

### Release checklist

1. Bump `VERSION_NAME` / `VERSION_CODE`.
2. Build with no `DEFAULT_SERVER`; confirm
   `unzip -p Apps/vnc_client.apk classes.dex | strings | grep -i taile` is empty.
3. `apksigner verify --print-certs` shows the same `CN=VNC Guard` cert.
4. Record size + SHA-256 in `00-START-HERE.md`, `04-BUILD.md`, and a new
   `05-WORKLOG.md` entry.
5. Install on the vivo and repeat the smoke test (connect, screen, keyboard,
   one file each way, one folder each way, screenshot, render).
6. Keep `README.md` in sync with user-visible changes.

---

## 4. Do-not-break invariants

1. **`Wire.java` and the Python constants must match.** Types, `MAX_FRAME`,
   WS URI/protocol, HKDF info.
2. **Password/auth semantics:** PBKDF2 salt `vncguard-auth-v1`, 120,000
   iterations, 32 bytes; HMAC proof; never send the password; controller
   stores only the verifier.
3. **Secure-channel nonce layout:** direction 1 = device→controller,
   2 = controller→device; 12-byte nonce; AAD `vncguard-frame-v1`; plaintext
   starts with the original type byte.
4. **Frame layouts:** screen header 20 bytes; file chunk header
   `[tidLen:1][tid][offset:8]`; WS binary prefix 1 byte; TCP length 4 bytes.
5. **Credit flow:** max 2 unacked screen frames; ack every accepted frame.
6. **Transfer fast-path:** `file_put`/`file_get`/`file_end` outer `ok:true` may
   wrap `data.ok:false`; always inspect `data`.
7. **App is outbound-only.** Never add an inbound listener on the phone.
8. **No third-party libraries** in the APK; the build stays
   aapt2 + javac + d8 + zipalign + apksigner.
9. **`NEED_help/` and `Parental_Control/` are read-only reference.**
10. **1 s retry, 1 s ping, 5 s dead-peer** — do not reintroduce backoff.
    “Dead” means no complete frame *and* no raw socket bytes: the agent's
    heartbeat uses `Transport.lastActivity()` so a slow upload frame does not
    trip it. On the controller, the WebSocket read timeout only covers the
    first byte of a frame; mid-frame reads get 30 s per read and a 120 s
    whole-frame deadline (a 1 s mid-frame timeout killed healthy downloads).
11. **Quit = controller only.** The app must keep retrying.
12. **Project hygiene:** no real hostnames, tokens or keystore passwords in
    docs; `Progress/` updated every session.

---

## 5. Roadmap — what to build next

Ordered by value to the owner. Each item names the files to start with.

### P1 — next release

1. **Screen speed / quality**
   - `ScreenStreamer.java`: adaptive JPEG quality and max width based on
     measured ack RTT; consider `Bitmap.CompressFormat.WEBP_LOSSY` (API 30+)
     or a hardware H.264 encoder behind the same `T_SCREEN` contract.
   - Controller: measure and display fps/latency in the Screen tab.
2. **In-app self-update without ADB**
   - Controller: **Update app** button → upload `Apps/vnc_client.apk` →
     `app_install` with a PackageInstaller session.
   - Agent: device-owner silent path; non-root path shows the system prompt.
   - Keep the signing key stable so updates install over the old version.
3. **Transfer resume across controller restarts**
   - Persist `DownloadState`/`UploadState` (tid, path, offset, sha) in
     `vnc_controll_data/transfers.json`; resume on reconnect.
4. **Visible-mode flavor for Play**
   - Build flag `VISIBLE_MODE=1`: normal notification, launcher icon,
     no accessibility uninstall guard, no SMS/Call Log permissions.
   - Add the accessibility-service declaration and `MANAGE_EXTERNAL_STORAGE`
     justification; see `07-SECURITY-PLAYSTORE.md`.
5. **Target API 36** before the 2026 Play deadline; extract the platform zip,
   bump `--target-sdk-version`, re-test FGS and MediaProjection behaviour.

### P2 — parental-control features

6. **App usage / screen time** (`PACKAGE_USAGE_STATS`): daily per-app usage,
   limits, and a simple report in the browser.
7. **Location history + geofence**: periodic fixes with a foreground service,
   store a rolling trace, alert on enter/leave.
8. **Notification mirroring**: stream notification titles to the controller
   live (the listener already emits events).
9. **Two-way message/chat** between parent and child inside the app.
10. **Camera stream** (not just a photo): reuse the screen frame contract with
    a camera source.
11. **Audio**: microphone streaming via `AudioRecord`, and speaker playback on
    the phone (needs `RECORD_AUDIO` and a new frame type).

### P3 — polish

12. **Localisation**: move hardcoded English in `SetupActivity`/`Stealth` to
    `res/values/strings.xml` + `values-zh`, `values-hi`, `values-es`.
13. **Controller packaging**: systemd unit, Dockerfile, a Windows `.exe`
    wrapper, and `--service` install/uninstall.
14. **Tests**: transfer-resume, disk-full, 100 MB transfer, folder-zip
    round-trip, render timing; keep `run_all.py` the single gate.
15. **Version automation**: derive `versionCode` from date/CI, keep the
    changelog in `05-WORKLOG.md`.

---

## 6. Known risks / open questions

| Risk | Notes / mitigation |
|---|---|
| Play policy rejection | Accessibility automation, hidden icon, SMS/Call Log, all-files. Ship a visible-mode flavor or distribute via MDM. |
| OEM background kills | vivo/Xiaomi/Huawei autostart + battery exemption; the watchdog is best-effort. |
| Force-stop | Nothing survives it without device-owner/root; document it. |
| Self-signed cert | Browser/app warnings; pin or use a real cert behind a tunnel. |
| Browser UI has no login | Bind to localhost behind a tunnel or firewall the ports. |
| MediaProjection consent | Per session on 14+; auto-click covers common OEM sheets only. |
| Screen content | DRM/secure windows are black by design. |
| Key loss | Back up `Our_version/keystore/`; without it you cannot update installed apps. |
| Repo hygiene | No real hostnames/tokens in the tree; the owner publishes to GitHub. |

---

## 7. First 30 minutes of the next session

```bash
cd /home/boss/Music/VNC_For_Android

# 1. Current artifacts and state
ls -l Our_version/Apps/vnc_client.apk Our_version/vnc_controll.py
sha256sum Our_version/Apps/vnc_client.apk Our_version/vnc_controll.py

# 2. Regression gate — must be 84/84
cd Work/tests && python3 run_all.py; cd ../..

# 3. Read the newest worklog entry and this file
sed -n '1,120p' Progress/05-WORKLOG.md

# 4. Device (if ADB is paired)
adb devices
adb -s '<id>' shell dumpsys package com.vncguard.agent | grep version
```

If ADB is unavailable, the controller link still works; use the browser UI
and `/status` to confirm the phone is connected.

**Do not** change `Wire.java` and `vnc_controll.py` independently. **Do not**
reintroduce a default server into release builds.
