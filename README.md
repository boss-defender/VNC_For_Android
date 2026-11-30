# VNC Guard

**A self-hosted remote-support and parental-control system for Android.**

VNC Guard is two small pieces that talk to each other over your own network or
your own tunnel — no cloud account, no third-party relay, no subscription:

| Piece | File | What it is |
|---|---|---|
| **Phone app** | `Our_version/Apps/vnc_client.apk` | A signed Android agent (`com.vncguard.agent`, Android 7+) that connects **out** to your controller and stays connected. |
| **Controller** | `Our_version/vnc_controll.py` | A single-file Python 3 program (standard library only) that listens for the phone and serves a browser UI. |

Because the phone dials out, it works behind CGNAT, mobile data, and home
routers without port-forwarding. The controller can be a laptop, a Raspberry
Pi, a VPS, or a phone running Termux.

> **Consent and legality.** VNC Guard gives full remote control of a device.
> Install it only on devices you own or are explicitly authorised to manage
> (for example a child's phone, or a company device with written consent).
> Recording people, reading their messages, or tracking their location without
> permission is illegal in most countries. You are responsible for how you use
> it.

---

## At a glance

| | |
|---|---|
| **Phone support** | Android 7.0 (API 24) and newer; tested on Android 16 (vivo VxxA) |
| **Controller** | Python 3.8+ on Linux, Windows, macOS, Termux; no pip packages required |
| **Transports** | HTTPS + WebSocket (default 8443), HTTP + WebSocket (8080), raw TCP (9443), one unified auto-detect port (4444) |
| **Encryption** | TLS on HTTPS; AES-256-GCM on plain HTTP/TCP after the password handshake |
| **Authentication** | Password chosen on the phone; HMAC challenge-response; the controller stores only a PBKDF2 verifier |
| **Reconnect** | Flat 1-second retry, forever — closing the controller never stops the phone |
| **Servers per phone** | Up to 5 controllers at once |
| **Release build** | `v1.3.0` (versionCode 31), **no preconfigured server** |

**This build** (verified on the owner's vivo V2338A, Android 16):

```
Our_version/Apps/vnc_client.apk   194,052 bytes
  38aca8d3dde677827b715d5c5ff3edff8eac76044ddd7ed98a3dd38e742b7a39
Our_version/vnc_controll.py
  d567457ebc6de42916d8185ea3280884dcf340bffb74e25b6e3e2beadb8e1cd3
Work/tests/run_all.py → 87/87 OK
```

**New in 1.3.0 — a real PTY shell.** The Shell tab now runs `sh -i` on a
pseudo-terminal (bundled `libptyexec.so`), so scripts that ask for numbers,
y/n prompts and numbered menus work. **Ctrl+C** interrupts, **Ctrl+Z stop**
terminates the foreground program, **Ctrl+B background** resumes it with
`bg`, and Ctrl+D is a real EOF. The old pipe shell remains as a fallback on
ABIs without the helper.

---

## Quick start

### 1. Start the controller

```bash
cd Our_version
python3 vnc_controll.py --all
```

The first run asks for the password **you will set on the phone** and stores
only a derived verifier (`vnc_controll_data/controller-auth.json`). Later runs
need no password at all.

The banner prints the addresses to use, for example:

```
HTTPS  host = 192.168.1.20   port = 8443
HTTP   host = 192.168.1.20   port = 8080
TCP    host = 192.168.1.20   port = 9443
UNIFIED host = 192.168.1.20  port = 4444
```

### 2. Install the app

Copy `Our_version/Apps/vnc_client.apk` to the phone and open it. Allow
"install unknown apps" when Android asks. The app is signed; the signing
certificate is stable across releases, so updates install over the old version.

### 3. Set the password and add the server

On first launch the app asks you to choose a password (at least 4 characters,
twice). Then, on the setup screen:

1. Tap **+ Add server**.
2. Choose `https` (recommended), enter the controller's IP/host and port
   `8443`.
3. If the controller uses its auto-generated certificate, tick
   **allow self-signed** (or paste the SHA-256 pin printed by the controller).
4. Tap **Save**. The phone appears in the controller's `devices` list within a
   second or two.

> This release ships with **no server preconfigured**. Nothing connects until
> you add your own controller.

### 4. Open the browser UI

On the controller machine (or any machine that can reach it):

```
http://192.168.1.20:8080/
```

The **Screen** tab is the main view: click = tap, drag = swipe, wheel =
scroll, right-click = Back, and your keyboard types into the phone.

---

<details>
<summary><b>📱 The phone app in detail</b></summary>

### What it does

The app is a foreground service with an accessibility service and a small
battery watchdog. It keeps an encrypted link to every enabled controller and
reconnects every second when the link drops. It does not need root.

### First run

- Password setup (stored as PBKDF2-HMAC-SHA256, never in plain text).
- A setup checklist with buttons that open the exact Android settings pages:
  accessibility, notification access, battery optimisation, overlay, all-files
  access, install unknown apps, device admin.
- Server list (up to 5), each with type, host, port, optional certificate pin
  and "allow self-signed".
- **Hide launcher icon**, **stealth notification** and **uninstall guard**
  toggles. All three are **off/on as follows**: icon visible, normal
  notification, guard **on**, autostart **on**.

### Staying alive

- Starts at boot (`RECEIVE_BOOT_COMPLETED`) and after an update.
- A 15-minute watchdog alarm restarts the service if an OEM kills it.
- Partial wake lock and low-latency Wi-Fi while connected.
- 1-second heartbeat; a silent peer is declared dead after 5 seconds; retry is
  always 1 second, with no backoff and no give-up.
- Remembers the last endpoint that worked per server and tries it first.

### Stealth options

- **Hidden icon** removes the launcher entry. The app still appears under
  Settings → Apps, and some launchers cache the icon until a restart.
- **Stealth notification** uses a minimum-importance channel and a transparent
  status-bar icon. Android still requires *a* foreground-service notification;
  on many phones you can hide it completely by turning the app's
  **System service** notification channel off (Setup has a shortcut). The
  service keeps running — verified on vivo.
- **Uninstall guard** uses the accessibility service to intercept the system
  uninstall/force-stop sheet and press Cancel. It is a deterrent, not a
  security boundary: Safe Mode, recovery, or disabling accessibility bypasses
  it.

### Secret entry point

If the icon is hidden, dial `*#*#8422#*#*` in the Phone app to open Setup.

### What the phone sends

Only what you ask for: screen frames, file bytes, command output, and the
results of the commands you run. There is no analytics, no crash reporting and
no third-party SDK.

</details>

<details>
<summary><b>🖥️ The controller in detail</b></summary>

### Requirements

- Python 3.8 or newer. Standard library only; `cryptography` is used
  automatically if installed (faster AES-GCM, optional).
- No database, no service file, no root. One process, one data directory.

### Command line

```bash
python3 vnc_controll.py --all                 # everything (recommended)
python3 vnc_controll.py --https               # 8443 only
python3 vnc_controll.py --http --port 8080    # HTTP only
python3 vnc_controll.py --tcp                 # raw TCP 9443
python3 vnc_controll.py --unified --unified-port 4444
python3 vnc_controll.py --all --no-terminal   # headless / background
python3 vnc_controll.py --all --open-browser
```

| Flag | Meaning |
|---|---|
| `--password` | Enrol the controller key once (or `VNCGUARD_PASSWORD`). Later runs read the saved verifier. |
| `--https` / `--http` / `--tcp` / `--unified` / `--all` | Which listeners to start. |
| `--host` | Bind address, default `0.0.0.0` (all interfaces). Use `127.0.0.1` behind a tunnel. |
| `--https-port` / `--http-port` / `--tcp-port` / `--unified-port` | Ports, defaults 8443 / 8080 / 9443 / 4444. `0` picks a free port. |
| `--cert` / `--key` | Your own TLS certificate instead of the auto self-signed one. |
| `--data-dir` | Where keys, certificates and downloads live. Default `vnc_controll_data/`. |
| `--no-terminal` | Do not read terminal commands (for systemd, Docker, `&`). |
| `--open-browser` | Open the UI after the listeners are up. |
| `--verbose` | More logging. |

If a port is busy the controller moves to the next free one and prints the
real port. A pid file lets a new start take over from a controller left behind
by a closed terminal.

### Terminal commands

```
devices                 list connected devices
use <n|id>              select a device
info                    device information
screen [fps] [quality]  start screen streaming (view in browser)
stopscreen              stop screen streaming
render [seconds] [q]    silent screenshots every N s (0.5-300), view in browser
renderstop              stop screenshot-render
tap <x> <y>             tap (normalized 0..1)
swipe <x1> <y1> <x2> <y2>
key <name>              home/back/recents/power/volume_up/...
text <text>             type into the focused field
shell [--root] [cmd]    no cmd: interactive terminal; with cmd: run and stream
term [--root]           interactive terminal (same as `shell` with no command)
ls [path]               list a directory
get <remote> [local]    download a file
put <local> [remote]    upload a file
shot | screenshot       silent screenshot (saved to downloads/)
camera [front|back]     camera photo (saved to downloads/)
camera-render [front|back] [sec]  camera frames every N s (default 1)
camera-renderstop       stop camera rendering
mic-live                stream microphone audio live to the browser
mic-stop                stop microphone streaming/recording
mic-record [sec]        record N s (default 5) and save a WAV
mic-video-live [facing] [sec]     camera frames + live audio (view only)
mic-video-record [facing] [secs]  record a real MP4 (H.264 video + AAC audio)
ring [seconds]          full-volume find siren (0 or no arg: until ring-stop)
ring-stop               stop the find siren
search <query> [root]   search file names and contents (default /sdcard)
loc / notif / sms / contacts / calls / apps
install <apk> [remote]  upload and install an APK
uninstall <package>     uninstall an app
open <package>          launch an app
servers                 list configured agent servers
addserver <type> <host> [port]
password <old> <new>    change the device password
hide [on|off]           hide the launcher icon
stealth [on|off]        minimize the service notification
guard [on|off]          accessibility uninstall guard
restart / stopagent     restart or stop the agent
raw <command> <json>    send an arbitrary command
help / quit
```

`quit` (and the **Quit** button in the browser, and Ctrl+C) stops **only the
controller**. The phone notices the closed socket and keeps retrying every
second until the controller comes back.

### Browser UI

| Tab | What you can do |
|---|---|
| **Screen** | Live view, click/drag/wheel input, on-screen keys, six swipe/scroll buttons, send text, Backspace, Enter, wake, clipboard, **camera render** (front/back, interval), **microphone** (live, record WAV) and **camera + mic** (live view with its own interval box, or a real MP4 with a separate facing and duration; the saved path and a player appear). A **Find device** row at the top takes any number of seconds (0 = until **Stop sound**) and has the Stop button next to Ring. **Start render (no click)** is a view-only screenshot stream. Camera render, camera + mic live and no-click render never move the phone. |
| **Files** | Browse, **search names or contents**, upload files, **upload a whole folder to the current directory**, download files, **download a folder** (choose where to save it; the controller unzips it there), new folder, rename, delete. |
| **Apps** | List, search, open, install an APK, uninstall, force-stop. |
| **Messages** | Read/send SMS, search contacts, read the call log. |
| **Device** | Battery, Wi-Fi, location, permissions, logcat, volume, brightness, screenshots, camera, settings shortcuts, **Become owner / Drop owner** (device owner needs adb once, on a phone with no accounts). |
| **Shell** | A real terminal with a **PTY**: one persistent `sh -i` per link, so `cd`, variables, pipes, `read`, scripts that ask questions (numbers, y/n, numbered menus), echo and job control work. Enter sends, ↑/↓ history, **Ctrl+C** interrupts, **Ctrl+Z stop** terminates the foreground program, **Ctrl+B background** stops it and resumes it with `bg`, Ctrl+D ends input, Clear/Logcat buttons, optional root. The native helper is arm64; other ABIs fall back to a pipe shell (no job control). |
| **Settings** | Add/remove servers, change the password, hide icon, stealth, guard. |
| **Raw** | Send any JSON command and see the raw reply. |

### Where files go

```
vnc_controll_data/
├── controller-auth.json     PBKDF2 verifier (0600) — no plaintext password
├── controller-cert.pem      auto-generated TLS certificate
├── controller-key.pem       TLS private key
├── controller.pid           running instance
└── downloads/<device>/      screenshots, camera photos, downloads,
                             mic-*.wav, video-*.mp4 (copied from the phone)
```

</details>

<details>
<summary><b>🎮 Remote screen, mouse and keyboard</b></summary>

### Three ways to see the screen

**Live stream (`screen_start`)** uses Android's MediaProjection API. It gives
the smoothest result (JPEG frames, typically 5–15 fps depending on the phone
and network). Android 14+ asks for consent **per capture session**; the app
auto-accepts the system sheet through its accessibility service when it can,
and keeps the projection alive for 90 seconds across a dropped link so a
controller restart does not trigger a new dialog.

**Silent screenshot render (`render_start`)** takes a normal screenshot every
N seconds — from **0.5 s to 300 s**, your choice — and sends it to the browser,
which displays the frames like a slow video. It uses the accessibility
screenshot API, so there is **no consent dialog and no "Sharing screen" chip**
in the status bar. It is ideal for monitoring; it is not smooth enough for
dragging windows.

**Silent render, view only (`screen-render-no-click`)** is the same stream with
the input layer switched off: moving, clicking, scrolling and typing in the
page do nothing on the phone. Use it when you only want to watch.

### Cameras and microphone

- **Camera render** (front or back) sends a JPEG every N seconds — **0.1 s to
  24 h**, your choice. A low-rate preview request stays open underneath, so
  auto-exposure and white balance keep adapting: walking from a dark room into
  sunlight no longer gives a white frame, and the reverse no longer gives a
  black one.
- **Camera + mic live** has its own **interval box** (s/frame) next to the
  facing and duration controls, plus **Live**, **Record video** and **Stop**.
- **Record video** writes a real **MP4 (H.264 + AAC)** to
  `Movies/VNCGuard/` on the phone, with a separate facing and duration; the
  controller copies it to `vnc_controll_data/downloads/<device>/` and shows a
  player.
- **Microphone** streams live audio or records a WAV; the browser plays live
  audio through Web Audio.

### Mouse and keyboard

Input works in **live stream** and in the normal **screenshot render**. It is
off in **camera render**, **camera + mic live**, **microphone live** and
**screen-render-no-click** — the page says "View only" and never sends input
there. A reloaded page restores the mode it was in.

- **Click** = tap, **drag** = swipe (the gesture follows your drag duration).
- **Wheel** = scroll; **right-click** = Back.
- Buttons for **← Left / Right → / ↑ Up / ↓ Down** and **↑ Scroll up /
  ↓ Scroll down** when a trackpad is awkward.
- Typing goes to the focused field. Printable text is batched; Backspace and
  Enter are sent as key actions.
- If an app's keyboard ignores synthetic keys, the app falls back to editing
  the field directly, then to the optional built-in remote IME.

### Keys

Home, Back, Recents, Notifications, Quick Settings, Power, Volume ±, Lock,
Wake, Find device.

</details>

<details>
<summary><b>📁 Files and folders</b></summary>

- **Any file type, any size.** Transfers are chunked, flow-controlled and
  resumable; a dropped link resumes from the last acknowledged offset.
- **Upload** from the Files tab (multiple files) or drag-and-drop.
- **Upload a folder**: the picker sends every file with its relative path;
  three transfers run in parallel; parent folders are created on the phone.
- **Download a folder**: the phone builds a zip in its own cache, the
  controller downloads that single stream, then the temporary zip is deleted.
  Empty folders are preserved.
- Downloads land in `vnc_controll_data/downloads/<device>/` and are also
  served at `/downloads/...` for the browser.
- On Android 11+, reading arbitrary folders needs **All files access**
  (`MANAGE_EXTERNAL_STORAGE`); the setup screen links to it.

</details>

<details>
<summary><b>💬 Messages, apps and device management</b></summary>

- **SMS**: list threads, read, send, unread count, live new-message events.
- **Contacts**: search and list.
- **Call log**: list recent calls.
- **Notifications**: snapshot, live events, dismiss, post a test notification.
- **Apps**: list (with icons), open, details, install APK, uninstall,
  force-stop, enable/disable (root or device-owner for other apps).
- **Location**: one-shot fix with accuracy; "Find device" rings and reports.
- **Find device**: the row sits at the top of the Screen tab — type any
  number of seconds (0 = until **Stop sound**) and press **Ring**. It is a
  Google-style siren on the alarm stream at **maximum volume**, even when the
  phone is on silent or the volume is at zero; pressing Ring again while it
  rings re-times it. **Stop sound** stops it at once. Your volume and mute
  state come back afterwards. The Device tab has the same controls.
- **Device**: battery, Wi-Fi/mobile data status, volume, brightness, wake,
  lock, clipboard, shell, logcat, screenshots, camera photo (front/back),
  camera render, live/recorded microphone.
- **Device admin** (optional): lock, wipe (typed confirmation), reboot,
  disable camera, block uninstall — requires device-admin or device-owner.
- **Device owner** (optional): **Become owner / Drop owner** in the Device
  tab. Android grants this only once, from adb, while the phone has **no
  accounts**: `adb shell dpm set-device-owner com.vncguard.agent/.AdminReceiver`.
  The app shows that exact command when it cannot do it itself (no root).
- **Protection**: password gate for sensitive actions, uninstall guard,
  hidden icon, stealth notification, boot persistence.

</details>

<details>
<summary><b>🔐 Security model</b></summary>

1. **Password lives on the phone.** The controller derives a PBKDF2-HMAC-SHA256
   verifier (120,000 iterations) and stores only that. A stolen controller
   disk does not reveal the password.
2. **Challenge-response.** The phone proves knowledge of the password with an
   HMAC over a random challenge; the password is never sent.
3. **Session encryption.** Both sides derive a session key with HKDF. HTTPS
   uses TLS; plain HTTP/TCP wrap every frame in AES-256-GCM.
4. **Certificate pinning.** The controller prints its TLS SHA-256 pin. Paste it
   in the app (or use "allow self-signed" for a LAN-only setup).
5. **No cloud.** There is no account, no telemetry and no relay. Traffic goes
   only between your phone and your controller (or through a tunnel you run).

**The browser UI has no login.** Anyone who can reach the controller's port can
control the phone. Run it on a trusted LAN, bind it to `127.0.0.1` behind a
tunnel, or firewall the ports. Do not expose 8080/8443/4444 to the public
internet without TLS and a strong password.

</details>

<details>
<summary><b>🌍 Connecting over the internet</b></summary>

The phone connects out, so any tunnel that forwards TCP works. Recommended:

- **Tailscale** (private): install Tailscale on the controller and phone, then
  add the controller's tailnet IP and port 8443. No public exposure.
- **Tailscale Funnel / Serve** (public HTTPS): map `443` to the unified port
  `4444`. The controller auto-detects TLS/HTTP/TCP on that port.
- **Cloudflare Tunnel / ngrok**: forward to `127.0.0.1:4444` and use the HTTPS
  URL they give you.

If you use a tunnel hostname with a trusted certificate, do **not** tick
"allow self-signed"; leave the pin empty. If you use the controller's
self-signed certificate, tick it or paste the pin.

</details>

<details>
<summary><b>🔨 Building from source</b></summary>

Requirements: JDK 17+, Android SDK build-tools 35.0.1 and platform 35 under
`Work/tools/sdk`, `zip`, `openssl`.

```bash
cd /home/boss/Music/VNC_For_Android
VERSION_NAME=1.3.0 VERSION_CODE=31 \
  Our_version/Source_code/android/build.sh
```

The script compiles resources with `aapt2`, compiles Java with `javac`,
dexes with `d8`, aligns with `zipalign`, signs with `apksigner`, and prints the
certificate. Output: `Our_version/Apps/vnc_client.apk`.

The shell's PTY helper is prebuilt under
`Our_version/Source_code/android/prebuilt/arm64-v8a/libptyexec.so`; rebuild it
with `Our_version/Source_code/android/native/build_native.sh` (needs Zig, kept
in `Work/tools/zig`). Without it the APK still builds and the shell uses pipes.

- The keystore is generated once at `Our_version/keystore/`. **Back it up** —
  losing it means you cannot update an installed app.
- For a local test build you can pre-add a server:
  `DEFAULT_SERVER=https://192.168.1.20:8443 ./build.sh`. The release default is
  empty.
- `build.sh` refuses to run if a build tool is missing.

</details>

<details>
<summary><b>📦 Publishing this repository</b></summary>

Before pushing to GitHub:

- **Never commit `Our_version/keystore/`.** It contains the signing key and its
  password; anyone with it can sign updates that Android accepts as yours.
  `.gitignore` already excludes it, together with `vnc_controll_data/` (TLS
  key, auth verifier, captured files) and the build directory.
- `Work/tools/` (the Android SDK, ~500 MB), `Parental_Control/` and
  `NEED_help/` (third-party reference material, ~1.4 GB) are ignored by
  default to keep the repository small and free of redistributed APKs. Delete
  those lines from `.gitignore` only if you have the rights to publish them.
- The release APK in `Our_version/Apps/` **is** committed on purpose, so users
  can download it without building.
- Keep the consent warning at the top of this README.

</details>

<details>
<summary><b>⚠️ Limitations and known gaps</b></summary>

**Screen**

- JPEG only — no H.264/WebRTC, no hardware video path. Expect 5–15 fps.
- Microphone audio is live, 16 kHz mono 16-bit — clear for voice, not music.
  There is no speaker/phone-call audio capture (Android blocks it for normal
  apps).
- `camera-render` is a JPEG slideshow; below ~0.5 s the phone cannot keep up
  and frames arrive as fast as the camera allows.
- While recording an MP4 there are no preview frames: the encoder and a
  preview surface together produced files with almost no video, so the preview
  was removed. The row shows the recording state and the saved file.
- DRM-protected and "secure" windows appear black, by Android design.
- MediaProjection consent is per session on Android 14+; the auto-click covers
  the common OEM sheets but a determined OEM may still require a tap.
- `render_start` needs Android 11+ (accessibility screenshot API) and is a
  slideshow, not real-time video.

**Android behaviour**

- Non-root only. Root-only actions (silent install, disabling system apps,
  full logcat, reboot) need root, device-owner or user confirmation.
- Aggressive OEM battery managers (vivo, Xiaomi, Huawei, Samsung) can still
  kill the service; enable autostart and battery exemption.
- A user **force-stop** in Settings stops everything until the app is opened
  again — no app can survive that without device-owner/root.
- The uninstall guard is bypassable in Safe Mode; the hidden icon is still
  visible under Settings → Apps.
- Background activity limits can block the "install APK" prompt; the
  device-owner path is reliable.
- SMS sending depends on the carrier; MMS is not implemented.
- Location is one-shot, not continuous tracking.
- English only; no localisation yet.

**Controller**

- The browser UI has no authentication (see Security).
- One controller instance per data directory (a second start takes over).
- Python 3.8+; tested mainly on Linux. Windows/macOS should work but are less
  exercised.
- Downloads are stored on the controller disk; downloading a large folder
  needs free space for the zip in the phone's cache while it is built.

**Publishing**

- Google Play restricts accessibility-based automation, hidden launcher icons,
  `MANAGE_EXTERNAL_STORAGE`, `QUERY_ALL_PACKAGES`, SMS and Call Log. A Play
  release normally needs declarations and may still be rejected; many
  deployments sideload the APK or use an MDM/device-owner distribution.

</details>

<details>
<summary><b>🩺 Troubleshooting</b></summary>

**The phone does not appear in `devices`**

- Same network? Try `http://<controller-ip>:8080/health` from the phone's
  browser.
- Firewall blocking 8443/8080/9443/4444? Open the port or use a tunnel.
- In the app: is the server row enabled, the type/port right, and the password
  the same one the controller used on first run?
- Wrong password makes the app retry every 30 s (not 1 s) — fix it in Setup.

**Screen stays black**

- Android 14+ consent sheet was not accepted. Run `screen_start` again; the
  app tries to click it automatically.
- The foreground app may be a secure/DRM window.
- Try `render_start` instead — it needs no consent.

**Backspace or Enter does nothing in one app**

- That app's custom keyboard may ignore synthetic key events. Use the
  **Send text** box, or the Backspace/Enter buttons under the screen.
- Make sure the accessibility service is enabled and connected.

**Files tab cannot see folders**

- Grant **All files access** on Android 11+ (Setup → All files).

**The notification is still visible**

- Setup → Hide service notification → turn the app's **System service**
  channel off. The service keeps running.

**`quit` stopped the controller but the phone keeps retrying**

- That is by design. Start the controller again; the phone reconnects within a
  second or two.

**Port already in use**

- The controller picks the next free port and prints it. Check the banner.

</details>

<details>
<summary><b>🗂️ Repository layout</b></summary>

```
VNC_For_Android/
├── Our_version/
│   ├── Apps/vnc_client.apk          signed release APK
│   ├── vnc_controll.py              controller (deliverable)
│   ├── Source_code/
│   │   ├── android/                 Java sources, manifest, resources, build.sh
│   │   └── controller/              controller source mirror
│   └── keystore/                    signing key (BACK THIS UP)
├── Work/
│   ├── tests/                       Python test suite (run_all.py)
│   └── tools/sdk/                   Android build tools used by build.sh
├── Progress/                        design notes, protocol, worklog, roadmap
├── README.md                        this file
└── Parental_Control/, NEED_help/    reference material (not part of the build)
```

</details>

---

## License and disclaimer

This project is provided for lawful remote support and parental control. There
is no warranty; test before relying on it. The authors are not responsible for
misuse or for any damage caused by the software.

If you publish a modified version, keep the consent warning and make sure your
users understand that the app can see their screen, messages and location.
