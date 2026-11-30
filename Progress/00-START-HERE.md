# START HERE — VNC Guard (`VNC_For_Android`)

Last updated: **2026-11-30**, session 18 handoff.

> **Status: working end-to-end with a software fake agent and the owner's
> physical phone (vivo V2338A, Android 16).** The APK builds and is signed at
> `Our_version/Apps/vnc_client.apk` (**v1.2.3 / code 27**). The controller
> compiles, serves HTTPS/HTTP/TCP and the unified auto-detect port, and the
> full protocol (handshake, commands, screen acks, file up/download, camera,
> audio, interactive terminal, browser UI, crypto interop) passes
> **84 automated tests** (protocol/UI/start-up plus static Android checks)
> plus the live `Work/test_new_features.py` run against the phone through the
> Funnel.
> **No emulator is available on this host**; the owner tests on the phone.
> Start the controller with `--all` before retesting the phone. Read
> `06-FUTURE-AGENTS.md` before changing code.

---

## 1. What this project is

A from-scratch, lightweight **parental-control / remote-support system for
Android**, inspired by the AirDroid APKs in `Parental_Control/` but implemented
with our own code, our own protocol, and a single-file Python controller.

Two deliverables:

1. **`vnc_client.apk`** — Android agent (package `com.vncguard.agent`,
   label “VNC Guard”, `minSdk 24` / Android 7, `targetSdk 35`, no AndroidX,
   no Gradle, no third-party libraries). Installed on the child/parent device.
   It connects **out** to up to 5 controller servers and offers:
   device info, shell, file upload/download, app install/uninstall, screen
   mirroring, remote touch/key/text input, camera, **camera render**, live and
   recorded **microphone**, **camera + mic MP4 recording**, **file/folder/content
   search**, SMS, contacts,
   call log, notifications, location, clipboard, volume/brightness,
   device-admin actions, password-protected uninstall/permission changes,
   optional hidden icon and stealth notification.
2. **`vnc_controll.py`** — single-file Python 3 controller (stdlib only,
   optional `cryptography` acceleration). It listens for **HTTPS**
   (WebSocket over TLS, primary), **HTTP** (WebSocket), or **raw TCP**, shows a
   terminal UI, and serves a browser UI for screen mirroring and remote control.
   Runs on Linux/Windows/macOS/Android-Terimux/iOS wherever Python 3.8+ exists.

The password is chosen on the device at first run, double-checked, stored as a
PBKDF2 hash, and is required to change permissions, disable protection, or
uninstall.

---

## 2. Current artifacts (verified)

| Artifact | Path | State |
|---|---|---|
| Signed APK | `Our_version/Apps/vnc_client.apk` | **built & signed**, 194,052 bytes |
| APK signature | `Our_version/Apps/vnc_client.apk.idsig` | v2/v3 signature present |
| APK SHA-256 | — | `38aca8d3dde677827b715d5c5ff3edff8eac76044ddd7ed98a3dd38e742b7a39` (v1.3.0, code 31) |
| Signer cert SHA-256 | — | `42594852a4d525dc0d1ceec95a3fbbd69261acbfc84ab5be6619ed0d977ba1a1` (`CN=VNC Guard`) |
| Android source | `Our_version/Source_code/android/` | 48 Java classes + resources + `build.sh` |
| Controller source | `Our_version/Source_code/controller/vnc_controll.py` | 4,914 lines, `py_compile` OK |
| Controller deliverable | `Our_version/vnc_controll.py` | **present**, SHA-256 `d567457ebc6de42916d8185ea3280884dcf340bffb74e25b6e3e2beadb8e1cd3` |
| Release keystore | `Our_version/keystore/vncguard-release.jks` | generated; **replace for Play Store** |
| Test harness | `Work/tests/` | **87 tests**, `python3 run_all.py` |

> Session 20 (v1.3.0) gives the Shell tab a **real PTY**: a bundled
> `libptyexec.so` (forkpty + byte relay) runs `sh -i` on a terminal, so
> scripts that ask questions (numbers, y/n, numbered menus), echo, Tab and
> job control work. **Ctrl+C** interrupts, **Ctrl+Z stop** terminates the
> foreground program, **Ctrl+B background** stops it and resumes it with
> `bg`; Ctrl+D is a real EOF. If the native helper is unavailable the old
> pipe shell is the fallback. Verified with a two-question script and a
> `select` menu on the vivo.
>
> Session 19 (v1.2.6) fixes the five owner bugs: the Shell tab keeps its
> input line on screen and replays a line typed before the session opened;
> camera + mic has an interval box for live and record; **Become owner**
> reports the exact adb command on a non-rooted phone; camera render keeps a
> repeating preview request so AE/AWB never freeze (white/black frames);
> **Find** rings a full-volume alarm-stream siren (ignoring the phone's
> volume, restored afterwards) for any number of seconds, 0 = until
> **Stop sound**; the controls sit in a dedicated row at the **top of the
> Screen tab** (and again on the Device tab). A second Find while ringing
> re-times the siren. Screen,
> render, camera and mic start/stop commands now reach the phone in click
> order.
>
> Session 17 (v1.2.2) turns the Shell tab into a real terminal: a persistent
> `setsid sh -i` session per link, so `cd`, variables, `read` and Ctrl+C work
> like a Linux/macOS terminal. That pipe shell had no PTY (full-screen tty
> programs could not run); session 20 replaces it with a real PTY. Verified
> on the vivo.
>
> Session 16 (v1.2.1) adds camera-render, live/recorded microphone,
> camera+mic combined modes, file/folder/content search, upload-to-current-
> folder and folder download with a save-location prompt. It also fixes an
> encryption-order race in `Link.send()` that caused “encrypted frame out of
> order” drops under load. Verified on the vivo through the Funnel.
>
> Session 15 (v1.1.11) is the release build: `DEFAULT_SERVER` is empty, so a
> fresh install starts with no servers; the real Funnel hostname was removed
> from the whole tree; and `README.md` at the project root documents the app
> and controller for users. Same signer, so it installs over any earlier
> build and keeps the saved servers and password.
>
> Session 14 (v1.1.10-test) fixes keyboard editing and adds folder transfer
> plus a silent screenshot stream. Backspace and Enter now tap the key on the
> on-screen keyboard through the accessibility service (falling back to
> editing the focused field), so they work without root. Folders download as
> a zip built on the phone (`file_zip`) and upload through `webkitdirectory`
> with the relative path preserved. `screenshot` is now a real terminal
> command, and `screenshot-render` takes a silent screenshot every 0.5–300 s
> (owner-chosen) and shows it in the browser like video, with no
> MediaProjection and no “Sharing screen” chip.
>
> Session 13 (v1.1.4-test) removes the consent friction and adds the missing
> input paths: the app auto-accepts the MediaProjection sheet through its own
> accessibility service (on Android 14+ consent is still per session, but no
> tap is needed), a pending `screen_start` starts itself the moment consent
> lands, and `screenshot` now uses the silent accessibility
> `takeScreenshot` API (live frame → root → consent as fallbacks). The screen
> tab also gained explicit **← Left / Right → / ↑ Up / ↓ Down** and
> **↑ Scroll up / ↓ Scroll down** buttons, and typing works anywhere on the
> page without clicking the picture first. The browser header has a **Quit**
> button (with confirmation) that stops only the controller — the phone keeps
> reconnecting every second. The screen stream now survives a link blip for
> 90 s without a new consent dialog, and the mandatory service notice can be
> hidden for good by turning off the “System service” channel (the app keeps
> running as a foreground service; verified on the vivo).
>
> Session 12 (v1.1.1-test) turns the screen tab into a remote phone: click =
> tap, drag = swipe, wheel = scroll, right-click = Back, and the PC keyboard
> types into the focused field. The heartbeat is now 1 s with a 5 s dead-peer
> threshold, so a silent drop is noticed and retried within a few seconds.
>
> Session 11 (v1.0.8-test) makes restarts and reconnects boring: the
> controller keeps only a PBKDF2 verifier, so `--all` no longer asks for the
> password and cannot be mistyped into silence; a pid file lets a new start
> reclaim the ports from a controller left by a closed terminal, and a busy
> port moves to the next free one instead of dropping the listener. The app
> retries every second (30 s only for a wrong password), pings every second and
> gives up on a dead socket after 5 s; a connect timeout is 3 s and the
> endpoint that last worked is kept while its host still answers, so a
> controller restart is picked up in one to two seconds (measured:
> 22:23:29 → 22:23:31).

> Session 10 (v1.0.6-test) was tested over ADB on the vivo phone: the
> link survives idle, sleep and reboot; the guard blocks the Uninstall
> action but no longer blocks the app-info page; the working endpoint is
> remembered per server. Session 9 fixes the live 1-second drops: the app now honours
> the controller's `secure` flag behind a TLS-terminating Funnel, and the
> controller no longer uses Python 3.14's timeout-poisoned buffered reader.
> It also forces uninstall-guard rescans, clicks the dialog's Cancel, alerts
> when the guard service dies, adds a launcher-refresh button, and warns about
> battery exemption for sleep. Session 7 fixes the phone screenshots in
> `images/`: MIUI/ HyperOS uninstall sheet detection + dismiss-then-prompt,
> launcher-cache refresh for the hidden icon, a guided “Hide service
> notification” action, and automatic transport fallback. The controller's
> `--all` now also starts a **unified port 4444** that auto-detects HTTPS,
> HTTP/WebSocket and raw TCP;
> the existing Tailscale Funnel 443 → 4444 path was verified end-to-end
> (`/health` → 200 through a Funnel hostname). That build pre-added the
> `DEFAULT_SERVER` test server; **session 15 removed the seed from the release
> build** — `DEFAULT_SERVER` now defaults to empty, so a fresh install starts
> with no servers and the setup screen asks for one.

---

## 3. Repository map

```
/home/boss/Music/VNC_For_Android/
├── README.md                    user-facing documentation (release)
├── .gitignore                   keeps keys, runtime data and big reference dirs out of git
├── todo.txt                     master requirements (read this)
├── Parental_Control/            reference APKs (READ-ONLY)
├── NEED_help/                   previous Python project (READ-ONLY reference)
├── Progress/                    handoff documentation (this folder)
├── Work/                        SDK, decompiled APKs, tests, build scratch
│   ├── analysis/                apktool output of reference APKs
│   ├── tests/                   fake agent + 84 automated tests (never deliver)
│   └── tools/sdk/               build-tools 35.0.1 + platforms/android-35/android.jar
└── Our_version/                 DELIVERABLES
    ├── Apps/vnc_client.apk      signed release agent (v1.2.3)
    ├── vnc_controll.py          controller deliverable (copy)
    ├── keystore/                release signing material (KEEP PRIVATE)
    └── Source_code/
        ├── android/             manifest, res/, src/, build.sh
        └── controller/          vnc_controll.py (canonical source)
```

`Progress/` files:

| File | Purpose |
|---|---|
| `00-START-HERE.md` | this orientation |
| `01-ANALYSIS.md` | what is inside the reference AirDroid APKs |
| `02-ARCHITECTURE.md` | module map, threading, data flow, design decisions |
| `03-PROTOCOL.md` | exact wire format, auth, crypto, commands, transfers |
| `04-BUILD.md` | build/sign/run/test commands |
| `05-WORKLOG.md` | chronological log of work, errors, decisions |
| `06-FUTURE-AGENTS.md` | **continuation plan, known bugs, P0/P1/P2 tasks** |
| `07-SECURITY-PLAYSTORE.md` | threat model, Play Store policy reality |
| `08-FEATURE-MATRIX.md` | feature → command → Android API/permission/status |
| `instruction.txt` | short pointer file: where to begin |

---

## 4. Hard rules (from `todo.txt`)

- Work only inside `/home/boss/Music/VNC_For_Android`. Never write outside it.
- Never edit `NEED_help/` or `Parental_Control/`; they are read-only references.
- Keep the app small, fast, low-memory, and simple; no unnecessary libraries.
- HTTPS is the primary transport; HTTP and raw TCP must also work.
- Password is required to uninstall, disable, or change permissions/features.
- Android 7 → latest (API 24+); controller must run anywhere with Python only.
- Keep `Progress/` current (at least every ~5 minutes of work).
- Build must be reproducible with `Our_version/Source_code/android/build.sh`.
- Before delivery: recheck all bugs, fix them, and keep both sides fast
  (advanced algorithms/networking, low time complexity).

---

## 5. Quick orientation (10 minutes)

1. Read `01-ANALYSIS.md` — why we reimplemented instead of decompiling
   (reference APKs are DexProtector-protected).
2. Read `02-ARCHITECTURE.md` — how the Android agent and controller fit
   together.
3. Read `03-PROTOCOL.md` — the contract between Java and Python. **Any change
   here must be made on both sides at once.**
4. Read `04-BUILD.md` — exact commands.
5. Read `06-FUTURE-AGENTS.md` §2 (current position) and §4 (remaining P1
   work). **P0 is done — do not redo it.**

---

## 6. Where the next session must begin

Session 2 closed all P0 items; session 3 fixed the transport/transfer/guard
issues found in the static audit; session 4 made rejected HTTPS handshakes
quiet; session 5 addressed the first on-device feedback and added the test
server; session 6 made the agent survive reboot and reconnect persistently;
session 7 fixed the second on-device round (MIUI uninstall sheet, launcher
cache, notification hiding, transport fallback + unified port). Full details
and acceptance criteria are in `06-FUTURE-AGENTS.md`.

**P1 — hardening (remaining)**

1. **Run the app on a real Android 7–15 device/emulator.** This is the single
   biggest gap: screen consent, camera, SMS, install/uninstall, boot start,
   notification listener, accessibility guard and FGS types are only
   statically reviewed.
2. Finish the lifecycle checklist in `06-FUTURE-AGENTS.md` §4 (API 24–35).
3. Add automated coverage for transfer resume and for the HTTP `/upload`
   failure paths (disk full, bad path).
4. Benchmark screen latency and 100 MB transfers; document the pure-Python
   throughput limit.

**Owner will test on a device later (planned)**

The current APK is ready to side-load. When test results arrive, capture:

- device model and Android version:
  `adb shell getprop ro.product.model` and `ro.build.version.release`;
- install result: `adb install -r Our_version/Apps/vnc_client.apk`;
- a log while reproducing each failing step:
  `adb logcat -v time 'VNCGuard/*:V' AndroidRuntime:E '*:S'`;
- the exact step, what was expected, what happened, and whether the controller
  terminal or `/ui` showed an error.

Record the results in `05-WORKLOG.md` (new entry at the top) and add each
failure to the `06-FUTURE-AGENTS.md` §6 table. Do not mark an item fixed
without a retest on the device.

**Device smoke test (10 minutes)**

1. `adb install -r Our_version/Apps/vnc_client.apk`; open “VNC Guard”.
2. Set and confirm a password; the app must not freeze while deriving.
3. Add `https://<controller-host>` with no port (default 8443) and save, or
   keep the pre-added test server. Tap **Test** on the row: it must report
   either the configured endpoint or one of the fallbacks (443/8080/9443).
4. Start `python3 Our_version/vnc_controll.py --all`. The first run needs
   `--password '<same as the phone>'` once; it then saves only the derived
   key in `vnc_controll_data/controller-auth.json`, so later starts need no
   password. `--all` now starts HTTPS 8443, HTTP 8080, TCP 9443 and the
   **unified auto-detect port 4444**. If a port is busy the controller stops
   a stale instance of itself (pid file) or moves to the next free port with
   a WARN. If the phone is not on the tailnet, point a tunnel at 4444 (the
   existing Funnel 443 → 4444 works).
5. Wait for the device in `devices` and at `https://<ip>:8443/`. The server
   row shows the endpoint actually in use, e.g. `[https://host:443]`.
6. Start the screen, accept the consent dialog, confirm frames and taps.
7. Run `info`, `shell echo ok`, upload a file, download it back.
8. Try SMS, contacts, call log, location, camera.
9. Enable the accessibility guard; in Settings > Apps > VNC Guard tap
   Uninstall. The uninstall sheet must close and the password overlay must
   appear. Wrong password must return; correct password opens 2 minutes.
10. Hide the launcher icon. The drawer may keep a cached icon for a second;
    the app nudges the launcher. Reopen with `*#*#8422#*#*`.
11. Tap **Hide service notification**, turn off “System service”, and confirm
    the shade is empty while the service still runs (Settings > Active apps).
12. Reboot the phone and confirm the agent reconnects by itself without
    opening the app (allow ~1 minute after unlock).
13. Swipe the app from Recents; the 15-minute watchdog must revive it (check
    `adb shell dumpsys activity services com.vncguard.agent`).

**Protection limits (tell the owner honestly)**

- A **hard uninstall block** requires device owner
  (`adb shell dpm set-device-owner com.vncguard.agent/.AdminReceiver` on a
  freshly reset device) or root. Without it the accessibility guard only
  deters; safe mode, ADB, or disabling accessibility bypasses it. Session 7
  now covers the MIUI/HyperOS package-installer package and dismisses the
  sheet before prompting; the app shows a red warning when accessibility is
  off, because the guard is a no-op in that state.
- Android 8+ **requires a notification** for a persistent foreground service.
  The app cannot remove it, but **Hide service notification** opens the
  channel settings; turning it off (or denying notifications on Android 13+)
  removes the shade entry while the service keeps running. Android may still
  list the app under Settings > Active apps.
- Disabling the launcher component removes the app icon; session 7 also
  nudges the launcher process and re-applies the state after an update. A
  cached icon can still survive briefly; a reboot always clears it. The
  dialer code `*#*#8422#*#*` always opens the app.
- **Force-stop** (Settings or `adb shell am force-stop`) puts the app in the
  stopped state: Android then blocks boot receivers and alarms until the app
  is opened again. Only device owner/root can override that. Vendor autostart
  lists (Xiaomi/Huawei/Samsung) can also block restarts — allow the app
  there. The battery-optimization row in Setup is what lets the 15-minute
  watchdog start the foreground service on Android 12+.

**P2 — delivery**

5. Play Store policy decision (`07`); the requested feature set is likely not
   publishable as-is.
6. Rebuild with the next `VERSION_CODE` (4 is the current test build) for any
   store upload; back up the keystore.
7. Final bug sweep after device testing.

---

## 7. Useful commands

```bash
# Build + sign + verify the APK
Our_version/Source_code/android/build.sh

# Compile-check the controller
python3 -m py_compile Our_version/Source_code/controller/vnc_controll.py

# Full test suite (74 tests: protocol, unified port, controller start-up,
# static Android checks)
cd Work/tests && python3 run_all.py

# Run the controller on all transports (HTTPS 8443, HTTP 8080, TCP 9443,
# plus the unified auto-detect port 4444). No password after the first run.
python3 Our_version/vnc_controll.py --all

# First run on a fresh data directory (enrols the verifier once)
python3 Our_version/vnc_controll.py --all --password 'test1234'

# Unified port only (one port accepts HTTPS, HTTP/WebSocket and raw TCP)
python3 Our_version/vnc_controll.py --unified --unified-port 4444

# HTTPS only, ephemeral port
python3 Our_version/vnc_controll.py --https --port 0 --password 'test1234'

# Open the browser UI
#   http(s)://<controller-ip>:<port>/
#   HTTPS uses a self-signed cert: the browser warns once — Advanced -> Proceed.
#   A rejected handshake is explained once per IP per minute, not a traceback.

# Phone shows no connection?
#   - the app's server row shows the state, active endpoint and last error;
#     tap Test for a per-endpoint TCP/TLS/WebSocket report
#   - the app tries the configured endpoint, then 443, 8443, 8080 and 9443
#     automatically, so a tunnel on 443 is found without editing the app
#   - Tailscale Funnel 443 -> 127.0.0.1:4444 works with `--all` (unified port)
#   - direct 8443 + self-signed -> tick "Allow self-signed certificate"
#   - tailscale serve -> backend https+insecure://127.0.0.1:8443
#   - the controller logs one WARN per client IP per minute with the cause

# Install on a device/emulator and watch agent logs
adb install -r Our_version/Apps/vnc_client.apk
adb logcat -v time 'VNCGuard/*:V' AndroidRuntime:E '*:S'
```

Toolchain present on this host:

- JDK 25 (`javac --release 8`, `keytool`)
- Python 3.14.8 + `cryptography` 50.0.2 (optional acceleration)
- `Work/tools/sdk/build-tools/35.0.1`, `Work/tools/sdk/platforms/android-35/android.jar`
- `openssl`, `zip`, `apktool` (in `Work/tools/apktool.jar`)

---

## 8. What is deliberately different from the reference apps

- No DexProtector, ads, analytics, Firebase, WebRTC, or vendor SDKs.
- One small universal APK, plain Java, programmatic UI.
- Our own compact protocol: JSON control + binary JPEG/file frames over
  WebSocket/TLS, WebSocket, or raw TCP; HMAC challenge-response auth; AES-GCM
  for non-TLS transports.
- Credit-based screen flow (max 2 frames in flight) so latency stays low.
- Per-command worker threads, so shell/upload/download/commands do not block
  each other.
- Password gate in the app UI plus an accessibility overlay on uninstall /
  force-stop / deactivate screens; optional device-owner mode for OS-level
  uninstall blocking.