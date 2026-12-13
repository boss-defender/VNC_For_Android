# Architecture — VNC Guard

Last updated: 2026-11-29.

This document describes how the two halves are put together and **why**. The
wire-level details are in `03-PROTOCOL.md`.

---

## 1. Big picture

```
┌──────────────────────────── Android device ────────────────────────────┐
│                                                                        │
│  SetupActivity (programmatic UI, password gate)                        │
│        │                                                               │
│        ├── Config (SharedPreferences: password hash, auth key, servers)│
│        ├── Stealth (icon hide, notification channels)                  │
│        └── starts AgentService                                         │
│                                                                        │
│  AgentService (foreground service, single instance)                    │
│        ├── LinkManager ──► Link #1 … Link #5 (one per enabled server)  │
│        │                     ├── Tls / plain Socket                    │
│        │                     ├── WsTransport or TcpTransport           │
│        │                     ├── SecureChannel (AES-GCM for non-TLS)   │
│        │                     ├── reader thread                         │
│        │                     ├── writer thread (bounded queue)         │
│        │                     └── heartbeat thread                      │
│        ├── CommandDispatcher (12-worker pool per Link)                 │
│        │     ├── feature handlers (info/shell/files/apps/…)            │
│        │     ├── ShellSession (real PTY via libptyexec.so)             │
│        │     └── TransferManager (upload/download windows)             │
│        ├── ScreenStreamer (MediaProjection → ImageReader → JPEG)       │
│        ├── CameraRender (persistent Camera2 session → JPEG → T_SCREEN) │
│        ├── FindDevice (alarm-stream siren, max volume, restores after) │
│        ├── MicCapture (AudioRecord → T_AUDIO live / WAV record)        │
│        ├── AvRecorder (Camera2 + MediaRecorder → MP4 H.264 + AAC)      │
│        ├── FileSearch (BFS + Boyer–Moore–Horspool content search)      │
│        ├── NotificationWatcher, SmsStore, ContactsStore, CallLogStore  │
│        ├── GuardAccessibilityService (remote input + uninstall guard)  │
│        └── RemoteImeService (optional text injection)                  │
└────────────────────────────────────────────────────────────────────────┘
                              │ outbound TCP/TLS
                              ▼
┌──────────────────────── Python controller ─────────────────────────────┐
│  vnc_controll.py                                                       │
│    ├── crypto: PBKDF2, HMAC, HKDF, AES-256-GCM (stdlib fallback)       │
│    ├── WebSocket server endpoint (RFC 6455, server side)               │
│    ├── AgentTransport (WS binary / raw TCP framing)                    │
│    ├── AgentConn (one per device: handshake, read loop, requests,      │
│    │              screen callback, file upload/download state)         │
│    ├── Controller (registry of agents + browser UIs, broadcast)        │
│    ├── UIClient (browser WebSocket: commands, results, binary screen)  │
│    ├── HTTP Handler (serves UI, /agent, /ui, /upload, /downloads/)     │
│    ├── TCP listener (same AgentConn)                                   │
│    ├── Unified listener (peeks first byte: TLS / HTTP / raw TCP)       │
│    └── Terminal (CLI) + embedded single-page WEB_UI                    │
└────────────────────────────────────────────────────────────────────────┘
```

The device always dials **out**. No inbound port is opened on the phone.

---

## 2. Android modules

### 2.1 Lifecycle / entry points

| Class | Role |
|---|---|
| `App` | Application. Creates channels; re-applies hidden icon after an update; starts the agent on app launch if auto-start + password + servers exist. |
| `LauncherActivity` | Invisible trampoline to `SetupActivity`; this is the component disabled when “hide icon” is on. |
| `SetupActivity` | The only real UI. First-run password + confirm, unlock screen, device name, server list (max 5), permissions, protection/stealth switches, logs, device-admin actions. Programmatic views only. |
| `DialerReceiver` | `*#*#8422#*#*` secret code opens `SetupActivity` when the launcher icon is hidden. |
| `BootReceiver` | Not exported. Starts the agent on `BOOT_COMPLETED` / `MY_PACKAGE_REPLACED` / `USER_PRESENT` / OEM `QUICKBOOT_POWERON`, respecting `autoStart`. Also receives the one-shot `ACTION_WATCHDOG` alarm: it re-arms it and restarts the service only when the process is gone. `LOCKED_BOOT_COMPLETED` and the restricted `CONNECTIVITY_CHANGE` action were removed in session 2; network recovery is handled by a `ConnectivityManager.NetworkCallback` inside `AgentService`. |
| `AgentService` | Foreground service that owns `LinkManager`, `CommandDispatcher`s, `ScreenStreamer`, watchers and the notification. Handles `START`/`STOP`/`RESTART`/`SCREEN_READY`; returns `START_STICKY` except for an explicit stop. `onTaskRemoved` schedules a 15 s restart alarm; a 15-minute one-shot watchdog re-arms itself through `BootReceiver`. Keeps a `foregroundServiceType` bitmask: `connectedDevice` always, `camera`/`location`/`mediaProjection`/`microphone` added only while the matching feature is active (Android 14+ requirement); `dataSync` is deliberately absent (Android 15 forbids it from a `BOOT_COMPLETED` launch). |
| `ConsentActivity` | Transparent dialog activity for `MediaProjection` consent; passes the result to `ScreenPermission` and the service. |
| `ScreenPermission` | One-shot holder for the consent result between activity and service. |

### 2.2 Networking

| Class | Role |
|---|---|
| `Link` | One persistent connection to one `Config.Server`. Owns connect/read/writer/heartbeat threads, handshake, HMAC proof, session key, state machine, retry loop and queue. Session 7 adds an ordered candidate list per server (configured endpoint, then 443/8443/8080/9443), so the same hostname works on the tailnet (8443), behind a Funnel/Serve (443) or on a LAN (8080/9443). Session 11 retries every 1 s (flat), never abandons the working endpoint while its host answers, and uses a 3 s connect timeout. |
| `LinkManager` | Creates/stops one `Link` per enabled server, max 5. `init()` replaces the singleton and stops stale links when the service is recreated. |
| `Tls` | Raw socket or TLS socket; optional SHA-256 certificate pin; “allow self-signed” mode; 3 s connect timeout, 8 s TLS-handshake budget. |
| `WsTransport` | Minimal RFC 6455 **client** (masked frames), HTTP Upgrade on `/agent` with `Sec-WebSocket-Protocol: vncguard.v1`, validates `Sec-WebSocket-Accept`. One binary message = `[type][payload]`; text frames accepted as JSON. |
| `TcpTransport` | Raw framing: `[len:4][type:1][payload]`. |
| `Transport` | Interface: `connect/send/recv/close/isTls/description`. |
| `SecureChannel` | AES-256-GCM sealing/opening for non-TLS transports with per-direction counters. |
| `Wire` | Shared constants (types, max frame, WS URI, HKDF info, user agent). |
| `Crypto` | PBKDF2-HMAC-SHA256 (pure Java for API 24), HMAC, SHA-1/256, HKDF, AES-GCM, constant-time compare, hex/base64. |

**Link state machine:** `STOPPED → CONNECTING → AUTHING → READY → (DISCONNECTED → RETRY_WAIT → …)`.
Backoff starts at 1 s, doubles to 30 s, auth failures wait 30 s. Jitter is
added. A heartbeat ping goes out every 20 s; no traffic for 75 s forces a
reconnect.

**Write path:** `send()` enqueues into a bounded `LinkedBlockingQueue` (512).
Non-droppable control messages wait up to 5 s. Screen frames are droppable:
when the queue is full the oldest droppable item is discarded (newest-frame-wins)
so a slow controller cannot create seconds of lag.

### 2.3 Commands / features

| Class | Role |
|---|---|
| `CommandDispatcher` | Parses `{cmd,args,id}`, fast-paths `screen_ack`, `file_put/get/end/cancel`, `cancel`, `ping` and the terminal commands `shell_open/input/signal/close/status`; runs everything else on a fixed 12-thread pool. Sends `{id,ok,data}` or `{id,ok:false,error}`; streams shell output as `{id,stream,data}`. |
| `FileManager` | Path resolution under shared storage, list/stat/read/write/mkdir/rename/delete, traversal protection. |
| `AppManager` | Installed app list, details, open, force-stop, enable/disable, install (root/device-owner/session where possible), uninstall. |
| `ShellRunner` | Runs one command as the app user, or `su -c` when root; streams stdout/stderr; timeout and cancellation. Starts under `setsid` with a pidfile so a timeout kills the whole pipeline. |
| `ShellSession` | One persistent `sh -i` per link on a **real PTY**: the bundled static helper `libptyexec.so` (`native/ptyexec.c`, arm64/musl) calls `forkpty()`, runs the shell on the slave and relays bytes between the agent's pipes and the master. The kernel then provides echo, canonical input, ^C/^Z and job control, so interactive scripts (numbers, y/n, numbered menus), Tab and `bg` work. The helper writes the shell pid to a pidfile; `shell_signal` reads `/proc/<pid>/stat` field 8 (the terminal's foreground group) to TERM/KILL the running job, or stops it and runs `bg` for Ctrl+B. `shell_open` reports `pty` and takes `cols`/`rows`. If the helper is missing (other ABI), the old `setsid sh -i` pipe shell with `set +m` is the fallback (no job control). Output is UTF-8-safe across reads, keeps 256 KB of scrollback and is emitted as `shell` / `shell_state` events. |
| `DeviceInfo` | JSON inventory (name, model, SDK, IPs, battery, storage, screen, root/admin/accessibility flags, uptime, network). |
| `DeviceAdminController` | Device-admin status/request, lock, wipe, reboot, camera disable, uninstall block, device-owner instructions; `setDeviceOwner()` tries `dpm set-device-owner` when root is available and otherwise returns `needs_root` plus the exact adb command; `clearDeviceOwner()` reverses it. |
| `SmsStore` | Read/send SMS, unread count, lightweight new-message observer. |
| `ContactsStore` | Contacts + phone numbers, query/limit. |
| `CallLogStore` | Call log, limit/offset. |
| `LocationService` | Last-known location + single update with timeout. |
| `FindDevice` | Google-style find sound: raises `STREAM_ALARM` to max (unmutes), takes a partial wakelock, vibrates, and streams a 880/1245 Hz two-tone `AudioTrack` siren (`USAGE_ALARM`) for N seconds or until `find_stop` (cap 86400 s); a second `find` re-times the running siren; the user's volume/mute state is restored in `finally`. |
| `CameraCapture` | Camera2 one-shot JPEG (front/back), scaled/quality. |
| `AvRecorder` | Camera + microphone to a real MP4 (H.264 + AAC) with `MediaRecorder`: 30 fps, bitrate from resolution (2–12 Mbps), AAC 16 kHz mono, orientation hint from sensor + display rotation, ≤600 s, ≤1280 px. One recording at a time; `stop()` lets the owning request finalise the file. Saves to `Movies/VNCGuard/`, then app external Movies, then cache. Emits `av_state`. No preview surface (it starved the encoder). |
| `NotificationWatcher` | `NotificationListenerService`; forwards posted/removed notifications; keeps a small snapshot; dismiss by key. |
| `InputController` | Accessibility gestures (tap/swipe/keys/text), clipboard, wake, toast, volume, brightness; root fallback where useful. |
| `GuardAccessibilityService` | (a) remote input gestures/keys, (b) password-protected overlay on Settings/PackageInstaller screens that mention VNC Guard + Uninstall / Force stop / Deactivate / turn off accessibility. Correct password gives a 2-minute bypass; otherwise the action is blocked. Session 7: accepts MIUI/HyperOS `*packageinstaller*`, `*launcher*` and `*home*` packages, presses BACK to dismiss an OEM sheet that can sit above an accessibility overlay, then prompts. The UI warns when the service is off. |
| `RemoteImeService` | Optional remote keyboard; `commit(text)` / `sendKey(code)` when selected by the user. |
| `Stealth` | Notification channels, minimal/stealth service notification (transparent status-bar icon), hidden launcher icon, alert notifications. Session 7: `nudgeLauncher()` refreshes the OEM launcher cache, `applyIconState()` re-hides after an update/reboot, and `serviceNotificationHidden()` detects a blocked channel so the UI can report it. |
| `Perms` | Permission status JSON shared by UI and controller. |
| `Root` | Cheap cached root probe (`su -c id`). |
| `Logx` | Small in-memory ring log for UI/controller diagnostics. |
| `ApkProvider` | Minimal read-only `ContentProvider` for APK `content://` URIs; avoids AndroidX `FileProvider`. |
| `AdminReceiver` | `DeviceAdminReceiver`; password gate is not here (accessibility guard is). |

### 2.4 Screen streaming

`ScreenStreamer`:

1. `MainActivity`/`SetupActivity` asks for `MediaProjection` consent through
   `ConsentActivity`.
2. Service gets a `MediaProjection`, creates a `VirtualDisplay` backed by an
   `ImageReader` (RGBA).
3. On each image: crop/scale to `max_width`, JPEG-compress at the requested
   quality, build
   `[seq:4][w:4][h:4][ts:8][JPEG]`, send as `T_SCREEN`.
4. **Credit flow:** max 2 frames in flight per subscriber. The controller sends
   `screen_ack` after processing; without credit the frame is dropped.
5. `stop()` releases the virtual display, reader and projection.

Android 14+ requires a fresh consent for each capture session; the app surfaces
`needs_consent` in the command result so the controller can tell the parent to
open the app.

### 2.5 File transfers

`TransferManager` implements resumable, windowed transfers:

- **Upload (controller → app):** `file_put` JSON gives `tid/path/size/offset/
  sha256`; app opens a `RandomAccessFile`, replies with the offset it can
  continue from; controller sends `T_FILE_UP` chunks
  `[tidLen:1][tid][offset:8][data]`; app acks each chunk with
  `{t:"ack",kind:"up",tid,offset}`; controller sends `file_end`; app verifies
  size and SHA-256.
- **Download (app → controller):** `file_get` JSON; app replies `tid/size`;
  app sends `T_FILE_DOWN` chunks with a 4-chunk window; controller acks each
  chunk with `{t:"ack",kind:"down",tid,offset}`; app sends
  `{t:"file_done",tid,size}` or `{t:"file_error",tid,error}`.
- Chunk size 256 KB, window 4 chunks (1 MB in flight). Resume is supported from
  a partial local file.

---

## 3. Controller modules (`vnc_controll.py`)

Single file, standard library only. Optional `cryptography` is imported for
AES-GCM when available.

| Section | Contents |
|---|---|
| Constants / logging | protocol version, ports, `MAX_FRAME`, colored log helpers |
| Crypto helpers | `derive_auth_key`, `hmac_sha256`, `hkdf` |
| Pure-Python AES-256-GCM | S-box, T-tables, key expansion, GHASH nibble table, `AESGCM`, `SecureChannel` |
| WebSocket | server-side RFC 6455 endpoint with fragmentation, ping/pong, close, whole-frame timeout; reads the socket directly (`Handler.rbufsize = 0`) because Python 3.14 rejects further reads on a buffered `rfile` after any timeout |
| `AgentTransport` | WS binary `[type][payload]` or TCP `[len][type][payload]`, whole-frame timeout |
| `Pending`/`RemoteError` | request futures with error extraction from `data` |
| `DownloadState`/`UploadState` | resumable file state and upload ack condition |
| `AgentConn` | handshake, read loop, JSON dispatch, screen frame, file chunks, requests, upload/download, status |
| `Controller` | agent registry, UI registry, screen fan-out, event fan-out, `run_ui_command`, `download_for_ui`, `handle_upload` |
| `UIClient` | browser WebSocket session: `devices`, `select`, `agent`, `download`, `raw`, `bye`; sends results, streams, events, binary screen |
| `ControllerHTTPServer`/`Handler` | ThreadingHTTPServer; TLS handshake per worker thread; `/`, `/health`, `/status`, `/agent`, `/ui`, `/upload`, `/downloads/`, `/command` |
| TCP listener | pre-bound listener + per-connection `AgentConn` |
| Unified listener | one socket; `MSG_PEEK` classifies TLS (0x16/0x80), HTTP (ASCII method) or raw TCP (1 s silence); reuses `Handler`/`AgentConn` |
| TLS helpers | auto self-signed cert via `openssl`, SANs, SHA-256 pin |
| startup/banner | `start_servers`, actual-port recording, `print_banner` |
| `Terminal` | interactive CLI (devices/use/info/screen/tap/swipe/key/text/shell/ls/get/put/shot/camera/sms/contacts/calls/apps/install/uninstall/open/servers/addserver/password/hide/stealth/guard/restart/stopagent/raw) |
| `WEB_UI` | embedded single-page HTML/CSS/JS browser UI; no external assets. The screen tab is an input surface, not a picture: click = tap, drag = swipe (duration follows the gesture), wheel = scroll, right-click = Back, keyboard goes to the phone (printable text is batched, Backspace/Enter/Tab/Esc/arrows become key events). |
| `main` | argparse, password from flag/env/TTY, data dir, server startup, terminal/browser loop |

### 3.1 Browser UI

- Served at `/`; WebSocket at `/ui` (no subprotocol).
- Commands from browser: `devices`, `select`, `agent` (name+args), `download`,
  `raw`, `bye`.
- Server → browser:
  - JSON `{type:"devices"}`, `{type:"selected"}`, `{type:"result"}`,
    `{type:"stream"}`, `{type:"event"}`, `{type:"screen_state"}`.
  - **Binary screen frame:** `[0x02][seq:4][w:4][h:4][ts:8][JPEG]`. The UI
    decodes it with `Blob` + `URL.createObjectURL` (no base64 overhead).
- Tabs: Screen, Files, Apps, Messages (SMS/contacts/calls), Device, Shell,
  Settings, Raw.
- Screen tap/swipe is normalized 0..1 and sent as `input` with
  `normalized:true`.

### 3.2 HTTP endpoints

| Method / path | Purpose |
|---|---|
| `GET /` | embedded browser UI |
| `GET /health` | plain `ok` |
| `GET /status` | JSON device list |
| `GET /agent` | WebSocket upgrade for the Android agent |
| `GET /ui` | WebSocket upgrade for the browser |
| `POST /upload?device=&path=&name=` | streamed upload → `AgentConn.upload` |
| `GET /downloads/<device>/<file>` | streamed download (path-traversal safe) |
| `POST /command` | JSON `{device,name,args}` → one command (for scripts) |

---

## 4. Key design decisions

1. **Outbound-only device.** Works behind NAT/CGNAT, Tailscale, ngrok, pinggy.
2. **Multiple servers, independent links.** Each link reconnects on its own;
   the device is reachable if any configured endpoint is up. Max 5.
3. **Transport-agnostic core.** The same `AgentConn`/`Link` logic runs over
   TLS-WebSocket, plain WebSocket, or raw TCP; only framing and optional
   encryption differ.
4. **TLS first.** HTTPS is the default and preferred; HTTP/TCP are still
   encrypted at the application layer with AES-256-GCM, so a passive observer
   cannot read commands/files even without TLS.
5. **HMAC challenge-response.** The password is never sent. A stolen transcript
   cannot be replayed because the server nonce is fresh per connection.
6. **Credit-based screen flow.** Prevents the classic “video queue grows and
   latency explodes” failure; newest frame wins.
7. **Bounded queues + per-link writer.** A slow controller cannot block the UI
   or the reader; screen frames are dropped rather than queued.
8. **Per-command workers.** Shell, file transfer, camera and screen commands run
   concurrently instead of one global serial session (a known defect in the old
   `NEED_help` project).
9. **Windowed/resumable transfers.** 256 KB chunks, 4-chunk window, SHA-256,
   offset resume; bounded memory.
10. **Password gate at the app layer plus accessibility overlay.** A normal app
    cannot truly prevent uninstall; device-owner mode is the only OS-level
    guarantee. This limitation is documented in `07-SECURITY-PLAYSTORE.md`.
11. **No third-party dependencies.** Smaller APK, fewer supply-chain and Play
    policy problems, predictable behaviour on old Android.

---

## 5. Threading summary

### Android

| Thread | Work |
|---|---|
| main | UI, service lifecycle, notifications |
| `link-<host>` (one per Link) | connect, handshake, read loop |
| `link-writer-<host>` | dequeue and write frames |
| heartbeat (one per Link) | ping every 1 s / 5 s silence timeout |
| `cmd` pool (12 per Link) | command execution |
| `transfer` cached pool | upload/download chunk loops |
| `ScreenStreamer` handler | ImageReader images → JPEG → send |
| accessibility main thread | gestures/overlay |

### Controller

| Thread | Work |
|---|---|
| main | argparse, banner, terminal or wait loop |
| HTTPServer worker (per connection) | HTTP request or upgraded WebSocket |
| `AgentConn` thread (per connection) | handshake + read loop; acks screen/file frames |
| `UIClient` thread (per browser) | browser commands |
| `run_ui_command` thread (per command) | waits for the agent response |
| `download_for_ui` thread | file download |
| `tcp` accept thread | accepts raw TCP connections |
| terminal thread | CLI |

Shared state is protected by `agents_lock`, `ui_lock`, `_pending_lock`,
`_send_lock` (frame writes), and per-transfer locks/conditions.

---

## 6. Complexity / performance notes

- Agent/UI lookup: `dict` / `ConcurrentHashMap` → **O(1)**.
- Pending requests: `dict` keyed by request id → **O(1)** resolve/timeout.
- File list: one directory scan, **O(n)** in entries; UI caps at 3000 and apps
  at 2000/1200 rendered rows.
- Transfer: **O(bytes / chunk)**; window bounds memory at 1 MB per direction.
- Screen: JPEG encode is the dominant cost; scaling is done before encode;
  frames are dropped instead of queued, so latency is bounded.
- AES-GCM fallback: T-table AES + 4-bit GHASH table → table build **O(1)** per
  key (512 GF multiplies), encryption **O(blocks)**. The optional
  `cryptography` path is used automatically when installed.
- Reconnect: flat 1 s retry with ≤250 ms jitter (30 s only after a wrong
  password/pin) → the phone reappears about a second after the controller
  does. Failed attempts are cheap: 3 s connect timeout, and a host that
  answered TCP keeps being retried instead of rotating to dead ports.

---

## 7. Known architectural limitations

- Screen capture is JPEG-over-WebSocket, not a low-latency video codec. It is
  fine for support/parental monitoring at 5–15 fps, not for 60 fps gaming.
- MediaProjection consent cannot be bypassed on modern Android; Android 14+
  asks again for each capture session.
- A foreground-service notification cannot be completely hidden on modern
  Android; “stealth” only minimizes it.
- Accessibility-based uninstall protection can be defeated by disabling the
  accessibility service (the guard tries to block that screen) or by ADB/
  factory reset. Device-owner mode is the real enforcement.
- iOS cannot run the Android agent; the controller itself runs on iOS Python
  (e.g. Pythonista/a-Shell) only if that environment provides sockets/SSL.
- HTTP/TCP are application-encrypted but unauthenticated at the transport
  layer; use HTTPS whenever possible.