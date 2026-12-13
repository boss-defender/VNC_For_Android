# Build, Sign, Run, Test — VNC Guard

Last updated: 2026-11-29 (session 7).

Everything here runs **inside** `/home/boss/Music/VNC_For_Android`.

---

## 1. Dependencies on this machine

| Tool | Used for | Current location / version |
|---|---|---|
| JDK 17+ | `javac`, `keytool`, `java` | JDK 25 (works with `--release 8`) |
| Android build-tools | `aapt2`, `d8`, `zipalign`, `apksigner` | `Work/tools/sdk/build-tools/35.0.1` |
| Android platform | `android.jar` | `Work/tools/sdk/platforms/android-35/android.jar` |
| `zip` | add `classes.dex` to the APK | system |
| `openssl` | generate keystore password + controller TLS cert | system |
| Python 3.8+ | controller | 3.14.8 here |
| `cryptography` (optional) | fast AES-GCM | 50.0.2 here |

The build script expects `Work/tools/sdk`; override with `ANDROID_SDK=/path`.

If the SDK is missing, the download scripts/logs are in `Work/tools/`
(`fetch_sdk.sh`, `cmdline-tools`, `build-tools`, `platforms`). Google’s CDN was
unreachable from this host; the Tencent mirror was used. Do not re-download
unless necessary.

---

## 2. Build and sign the APK

```bash
cd /home/boss/Music/VNC_For_Android
Our_version/Source_code/android/build.sh

# Release build (also the default now):
VERSION_NAME=1.3.0 VERSION_CODE=31 DEFAULT_SERVER= \
  Our_version/Source_code/android/build.sh
```

`DEFAULT_SERVER` is a **testing convenience only**: the value is compiled into
`DefaultServer.URL` and, on first app run, added once as “Test server” with
`allow self-signed` enabled. **The default is now empty**, so release builds
start with no server configured; set it only for a local test build, e.g.
`DEFAULT_SERVER=https://192.168.1.10:8443 ./build.sh`. The user can edit or
remove a seeded server like any other; the seed flag prevents it from coming
back.

What it does:

1. Generates `Our_version/keystore/vncguard-release.jks` + `keystore.properties`
   on first run (or reads the existing ones).
2. `aapt2 compile` resources → `build/res.zip`.
3. `aapt2 link` with:
   - manifest: `Our_version/Source_code/android/AndroidManifest.xml`
   - `--min-sdk-version 24`
   - `--target-sdk-version 35`
   - `--version-code "$VERSION_CODE" --version-name "$VERSION_NAME"`
     (defaults 1 / 1.0.0; override with env vars for store uploads)
4. Generates `DefaultServer.java` (from `$DEFAULT_SERVER`) in the gen dir, then
   `javac --release 8` all `src/**/*.java` + generated `R.java`.
5. `d8 --min-api 24` → `classes.dex`.
6. Adds `classes.dex` to the linked APK with `zip`.
7. `zipalign -f 4`.
8. `apksigner sign` with the release keystore.
9. `apksigner verify --print-certs`.

Output:

```
Our_version/Apps/vnc_client.apk
Our_version/Apps/vnc_client.apk.idsig
```

Scratch files: `Our_version/Source_code/android/build/`.

### 2.1 Verify the current APK

```bash
Work/tools/sdk/build-tools/35.0.1/apksigner verify --print-certs \
  Our_version/Apps/vnc_client.apk

sha256sum Our_version/Apps/vnc_client.apk
```

Expected signer (current generated key):

```
Signer #1 certificate DN: CN=VNC Guard, OU=Remote Support, O=VNC Guard, ...
Signer #1 certificate SHA-256 digest:
  42594852a4d525dc0d1ceec95a3fbbd69261acbfc84ab5be6619ed0d977ba1a1
```

Current APK SHA-256 (session 20 build, version 1.3.0 / code 31):

```
38aca8d3dde677827b715d5c5ff3edff8eac76044ddd7ed98a3dd38e742b7a39
```

Size 194,052 bytes. The signer certificate is unchanged. This is the **release
build with no preconfigured server**. Session 20 adds the **real PTY shell**:
a static aarch64 helper (`native/ptyexec.c` → `prebuilt/arm64-v8a/
libptyexec.so`, 42,592 bytes) allocates the terminal with `forkpty()` and
relays bytes, so interactive prompts, echo and job control work. `build.sh`
adds it to the APK under `lib/arm64-v8a/`; the manifest sets
`extractNativeLibs="true"`. Rebuild it with
`native/build_native.sh` (needs Zig; the project keeps one in
`Work/tools/zig`). If the file is absent the APK still builds and the agent
falls back to the old pipe shell. Session 19 fixes the Shell tab layout
and input replay, adds the camera-render interval box, `device_owner_set` /
`device_owner_clear`, the repeating preview request that keeps camera-render
exposure alive, and `FindDevice` (full-volume alarm siren, seconds or until
`find_stop`), and runs screen/render/camera/mic start-stop commands in click
order. Session 18 adds real MP4 recording and view-only modes. Session 16 adds camera-render,
microphone streaming/recording, file search, folder-download destinations,
the `Link.send()` nonce-order fix and the mid-frame timeout fixes. Session 15
added `README.md` and
sanitises the tree. Session 14 adds
IME-key tapping for Backspace/Enter, `file_zip` (folder download as one
stream), nested folder upload, the `screenshot` terminal command and the
silent `render_start`/`render_stop` screenshot stream. Session 13 adds
automatic consent for screen capture (accessibility auto-click of the OEM
sheet; the pending stream starts by itself) and silent screenshots through
`AccessibilityService.takeScreenshot`. Session 12 pings
every second and declares a silent peer dead after 5 s, so a dropped path is
back in ~6 s instead of ~15. Session 11 makes reconnects fast and continuous:
a flat 1 s retry (30 s only for a bad password), a 3 s connect timeout, and
stickiness to the last working endpoint (so a restarted controller is found in
1–2 s instead of ~20 s). Session 9 fixed the
1-second live drops: the app honours `hello_ack.secure` behind a
TLS-terminating Funnel, and the controller's WebSocket reader no longer uses
Python 3.14's timeout-poisoned buffered `rfile`. It also forces guard rescans,
clicks the uninstall dialog's Cancel, adds a guard-health alert, a launcher
refresh button, a low-latency Wi-Fi lock, and a battery-exemption warning.

### 2.2 Play Store signing

The generated keystore is **only for local testing**. For Play:

1. Create/obtain your upload key.
2. Replace `Our_version/keystore/vncguard-release.jks` and
   `keystore.properties`, **or** set `KS_PASS`, `KEY_PASS`, `KEY_ALIAS`.
3. Keep the keystore backed up and out of the delivered zip.
4. Use Play App Signing; the upload key is not the final app-signing key.
5. `versionCode` must increase for every upload — 4 is the current test build;
   set `VERSION_CODE=5` (and `VERSION_NAME=1.0.4`) for the next upload.

---

## 3. Install the APK

```bash
adb install -r Our_version/Apps/vnc_client.apk
```

First run:

1. Set the parent password (min 4 chars) and repeat it.
2. Add one or more controller servers (max 5):
   - HTTPS/HTTP: host (and optional port)
   - TCP: host + port (default 9443)
   - HTTPS self-signed: paste the controller’s printed SHA-256 pin, or tick
     “allow self-signed certificate”.
3. Grant permissions from the Setup screen (camera, SMS, contacts, location,
   notifications, all-files, accessibility, notification access, device admin,
   battery optimization exemption, install unknown apps).
4. Start the agent (or let auto-start do it).
5. Screen mirroring needs the MediaProjection consent dialog; Android 14+
   asks again for each capture session.

Hidden icon: enable “Hide launcher icon”; reopen with `*#*#8422#*#*` or the
ongoing notification. The accessibility guard covers uninstall/force-stop/
deactivate screens.

### 3.1 Reboot / persistence test

```bash
# The service and its links after a reboot (no app UI needed)
adb shell dumpsys activity services com.vncguard.agent | head -40

# The one-shot 15-minute watchdog must be scheduled
adb shell dumpsys alarm | grep -A3 com.vncguard.agent

# Simulate the boot broadcast (userdebug/emulator; it is protected)
adb shell am broadcast -a android.intent.action.BOOT_COMPLETED -p com.vncguard.agent

# Reproduce the Android 15 "no dataSync/camera/mediaProjection from boot" rule
adb shell am compat enable FGS_BOOT_COMPLETED_RESTRICTIONS com.vncguard.agent

adb logcat -v time 'VNCGuard/*:V' AndroidRuntime:E '*:S'
```

Expected after unlock: `AgentService` is a foreground service, the links show
`connected` in the app/controller, and `dumpsys alarm` lists the agent with a
~15-minute wakeup. A **force-stop** (`adb shell am force-stop`) is the one
thing that disables all of this until the app is opened again.

> **No device/emulator is available on this host.** All on-device paths are
> currently untested. See `06-FUTURE-AGENTS.md` for the audit checklist.

---

## 4. Run the controller

From the repo root:

```bash
# All listeners (HTTPS 8443, HTTP 8080, TCP 9443, unified auto-detect 4444)
python3 Our_version/Source_code/controller/vnc_controll.py \
  --all --password 'test1234'

# Unified port only: one port accepts HTTPS, HTTP/WebSocket and raw TCP
python3 Our_version/Source_code/controller/vnc_controll.py \
  --unified --unified-port 4444 --password 'test1234'

# HTTPS only, ephemeral port (useful for tests)
python3 Our_version/Source_code/controller/vnc_controll.py \
  --https --port 0 --password 'test1234'

# HTTP only
python3 Our_version/Source_code/controller/vnc_controll.py \
  --http --http-port 8080 --password 'test1234'

# Raw TCP only
python3 Our_version/Source_code/controller/vnc_controll.py \
  --tcp --tcp-port 9443 --password 'test1234'
```

Password can also come from `VNCGUARD_PASSWORD`; if omitted and stdin is a TTY,
the controller prompts. The controller and the device **must use the same
password**.

Useful flags:

| Flag | Meaning |
|---|---|
| `--host 0.0.0.0` | bind address (default) |
| `--port N` | HTTPS port, or HTTP port if only `--http` |
| `--https-port N` | default 8443 |
| `--http-port N` | default 8080 |
| `--tcp-port N` | default 9443 |
| `--unified` | one port that detects HTTPS, HTTP/WebSocket and raw TCP |
| `--unified-port N` | default 4444; `--all` starts it too |
| `--cert/--key` | use your own TLS cert; otherwise auto self-signed |
| `--data-dir DIR` | downloads/uploads/default cert location |
| `--no-terminal` | headless (browser only) |
| `--open-browser` | open the UI in the default browser |
| `--verbose` | debug logging |

Default data directory: `vnc_controll_data/` **next to the script**
(`Our_version/Source_code/controller/vnc_controll_data/`). It contains:

```
controller-cert.pem      self-signed cert (auto-generated)
controller-key.pem       private key (chmod 600)
openssl.cnf              SAN config
downloads/<device>/...   files downloaded from devices
uploads/...              temporary uploads
```

The controller prints:

```
TLS certificate: .../controller-cert.pem
TLS SHA-256 pin: sha256:<hex>
HTTPS agent + browser UI on 0.0.0.0:8443 (path /agent, /ui)
...
Open the browser UI at:
  https://<ip>:8443/
```

Open that URL in any modern browser. Accept the self-signed certificate once.

### 4.1 Terminal commands

`help` in the terminal lists everything. Common ones:

```
devices
use 1
info
screen 5 60
stopscreen
tap 0.5 0.5
swipe 0.2 0.8 0.8 0.2
key home
text hello
shell --root id
ls /sdcard/Download
get /sdcard/Download/file.jpg
put ./local.apk /sdcard/Download/local.apk
shot
camera front
loc
notif
sms
contacts
calls
apps
install ./app.apk
uninstall com.example.app
open com.example.app
servers
addserver https 192.168.1.10
password old new
hide on
stealth on
guard on
restart
stopagent
raw info {}
quit
```

The terminal and browser can be used at the same time.

### 4.2 Headless smoke test

```bash
python3 Our_version/Source_code/controller/vnc_controll.py \
  --http --port 0 --password test --no-terminal &
# read the printed port, then:
curl -s http://127.0.0.1:<port>/health
curl -s http://127.0.0.1:<port>/status
curl -s http://127.0.0.1:<port>/ | head
```

This path was tested once and worked. The full protocol is now covered by the
automated suite in §5.

### 4.3 Tailscale / remote access

The phone always dials out, so Tailscale works without port forwarding. Three
setups, pick one:

1. **Direct (simplest).** Controller listens on `0.0.0.0:8443`; in the app add
   `https://<machine>.<tailnet>.ts.net:8443` and tick **“Allow self-signed
   certificate”** (or paste the pin from the controller banner). The
   controller’s certificate is self-signed and its SAN list does not include
   the `ts.net` name, so hostname verification must be off — the checkbox/pin
   does that.
2. **Tailscale Serve (trusted cert, port 443).**
   ```bash
   tailscale serve --bg https+insecure://127.0.0.1:8443
   tailscale serve status
   ```
   In the app add `https://<machine>.<tailnet>.ts.net` (port 443, no
   self-signed checkbox). `https+insecure` is required because the Serve
   backend is the controller’s self-signed HTTPS listener; without it Serve
   speaks plain HTTP to 8443 and the controller logs
   “client sent plain HTTP to the HTTPS port”.
3. **Tailscale certificate on the controller (trusted cert, port 8443).**
   ```bash
   tailscale cert <machine>.<tailnet>.ts.net
   python3 vnc_controll.py --https --https-port 8443 \
     --cert <machine>.<tailnet>.ts.net.crt \
     --key  <machine>.<tailnet>.ts.net.key
   ```
   The app uses `https://<machine>.<tailnet>.ts.net:8443` with normal
   verification (no checkbox). Renew the cert before it expires (90 days).
4. **Tailscale Funnel to the unified port (phone NOT on the tailnet).**
   ```bash
   # Controller: --all starts the unified auto-detect port 4444
   python3 Our_version/vnc_controll.py --all --password '...'
   # Funnel: public 443 -> plain HTTP on 4444 (the existing mapping)
   sudo tailscale funnel --bg 4444
   sudo tailscale funnel status
   ```
   The server added as `https://<machine>.<tailnet>.ts.net` is tried on 8443
   first (fails without Tailscale), then **443** (the Funnel edge), which
   reaches the unified listener. This was verified end-to-end on 2026-11-29:
   `curl https://<funnel-host>/health` → `ok`. Funnel is public;
   use a strong password and `sudo tailscale funnel off` when finished.

Checks: `ss -ltnp | grep -E '8443|4444'`, `tailscale status`, and from another
tailnet machine `curl -k https://<machine>.<tailnet>.ts.net:8443/health`
(direct) or `curl https://<machine>.<tailnet>.ts.net/health` (Serve/Funnel).
The controller logs one actionable WARN per client IP per minute when a TLS
handshake is rejected, naming the cause.

---

## 5. Automated tests (session 7)

The harness lives in `Work/tests/` and is **not shipped**. It starts the real
controller as a subprocess, connects a fake Android agent over HTTPS, HTTP and
raw TCP (separate ports and the unified port), and drives the browser `/ui`
WebSocket.

```bash
cd /home/boss/Music/VNC_For_Android/Work/tests
python3 run_all.py            # 84 tests, ~8 s
```

| File | What it covers |
|---|---|
| `fake_agent.py` | independent fake device: WS/TCP framing, HMAC handshake, HKDF, AES-GCM, commands, screen credits, file up/download |
| `harness.py` | starts/stops `vnc_controll.py`, parses ephemeral ports, HTTP + `/ui` helpers |
| `test_crypto.py` | PBKDF2 vector, HKDF RFC 5869, AES-GCM NIST, pure-Python vs `cryptography`, SecureChannel order/replay |
| `test_java_vectors.py` | compiles the real `Crypto.java`/`SecureChannel.java`/`Wire.java` with a Base64 stub and compares bytes (skipped without a JDK) |
| `test_transports.py` | `/health`, `/status`, info/shell/unknown command, wrong password, ping/pong, screen acks, plaintext rejection, reconnect replace |
| `test_pure_python.py` | starts the controller with `-S` (no `cryptography`) and transfers multi-chunk files |
| `test_files.py` | 2 MB + empty + unicode-name upload, 2 MB + empty download via `/ui` and `/downloads/`, missing file error |
| `test_ui.py` | device list, select, info, shell streaming, binary JPEG frame, screen_state, camera+mic options, view-only replay after reload |
| `test_unified.py` | one port serves HTTPS, HTTP/WebSocket and raw TCP; `/health`, `/`, `/status`, all three agent transports |
| `test_persistence.py` | static guards: boot receiver, sticky service, watchdog, keepalive, FGS type, transport fallback, MIUI guard, icon/notification hiding, forward version |

Manual 10 MB check (session 2): upload 230 MB/s, download 18 MB/s over
loopback HTTP, hashes match. Pure-Python AES-GCM: ~800 KB/s each way (256 KB
test), which is why `cryptography` is recommended for large HTTP/TCP transfers.

Quick manual checks to keep in the loop:

```bash
# Controller compiles
python3 -m py_compile Our_version/Source_code/controller/vnc_controll.py

# No accidental syntax errors in Java (full build is the real check)
Our_version/Source_code/android/build.sh

# Protocol constants are in sync
grep -n 'T_JSON\|T_SCREEN\|T_FILE_UP\|MAX_FRAME\|WS_URI\|SESSION_INFO' \
  Our_version/Source_code/android/src/com/vncguard/agent/Wire.java
grep -n 'T_JSON\|T_SCREEN\|T_FILE_UP\|MAX_FRAME\|WS_URI\|SESSION_INFO' \
  Our_version/Source_code/controller/vnc_controll.py
```

Browser-level checks (need a real controller; the local one needs no phone):

```bash
python3 Work/ui_viewonly_local.py   # fake agent: view-only gating, reload replay (18)
python3 Work/ui_av_check.py         # real phone: options, MP4, view-only (21)
python3 Work/ui_browser_check.py    # real phone: screen + terminal tabs
python3 Work/av_probe.py            # real phone: 3 s back/front MP4 + early stop
python3 Work/av_live_probe.py       # real phone: live camera + mic frames
python3 Work/folder_probe.py /sdcard/Movies/VNCGuard  # real phone: zip + unzip a folder
python3 Work/term_probe.py          # real phone: interactive terminal
```

---

## 6. Build troubleshooting

| Symptom | Cause / fix |
|---|---|
| `missing build dependency` | SDK path wrong; set `ANDROID_SDK` or restore `Work/tools/sdk`. |
| `javac: invalid target release: 8` | very new JDK; `--release 8` should still work on JDK 17+. |
| `d8` out of memory | build script uses `-Xmx1g`; lower if the host is small, or close other JVMs. |
| `apksigner` “Failed to load signer” | wrong password in `keystore.properties`; regenerate or set `KS_PASS`. |
| `INSTALL_FAILED_UPDATE_INCOMPATIBLE` | uninstall the old test build first (different signing key). |
| Controller `openssl was not found` | install `openssl` or pass `--cert/--key`; HTTPS falls back to disabled but HTTP/TCP still work. |
| HTTPS browser warning | expected for the auto self-signed cert; pin it in the app or use your own cert. |
| `Address already in use` | another controller/agent test is running; use `--port 0` or another port. |

---

## 7. Delivery checklist

- [x] `Our_version/Apps/vnc_client.apk` rebuilt from the final sources.
- [x] `apksigner verify` passes; signer documented.
- [x] `Our_version/vnc_controll.py` exists (copy of the canonical controller).
- [x] Controller `py_compile` passes; all three transports start.
- [x] Fake-agent end-to-end tests pass (HTTP, HTTPS, TCP, auth failure,
      command, screen ack, upload, download, UI, pure-Python crypto).
- [x] `Progress/` updated with the final state and known limitations.
- [ ] **On-device install and smoke test** (no device/emulator on this host).
- [ ] Keystore backed up separately; not shipped in a public archive.
- [ ] `07-SECURITY-PLAYSTORE.md` reviewed before any store submission.