# Protocol — VNC Guard v1

Last updated: 2026-11-29.

This is the contract between `com.vncguard.agent` (Java) and
`vnc_controll.py` (Python). **Any change here must be made on both sides in the
same commit/session.** The constants live in
`Our_version/Source_code/android/src/com/vncguard/agent/Wire.java` and at the
top of `vnc_controll.py`.

---

## 1. Transports and endpoints

| Mode | Device socket | Controller listener | Framing | Encryption |
|---|---|---|---|---|
| **HTTPS** (primary) | TLS → HTTP Upgrade → WebSocket `/agent` | `--https`, default **8443** | WS binary `[type][payload]`, text = JSON | TLS + (inside) plain frames |
| **HTTP** | plain HTTP Upgrade → WebSocket `/agent` | `--http`, default **8080** | same | AES-256-GCM (`T_ENC`) |
| **TCP** | raw TCP | `--tcp`, default **9443** | `[len:4][type][payload]` | AES-256-GCM (`T_ENC`) |
| **Unified** | any of the above | `--unified`, default **4444** | detected per connection | same as the detected mode |

- WebSocket subprotocol requested/sent: `vncguard.v1`.
- **Unified port:** the controller peeks the first byte. `0x16`/`0x80` is a
  TLS ClientHello, an ASCII letter is an HTTP method, and a 1 s silence is a
  raw-TCP agent (it waits for the controller's `auth` frame). One port can
  therefore sit behind a tunnel that speaks plain HTTP (Tailscale Funnel/
  Serve, ngrok, Pinggy) or be dialed directly with TLS, HTTP or TCP.
- **App fallback:** for a configured server the app tries the configured
  endpoint first, then `https:443`, `https:8443`, `http:8080`, `tcp:9443`
  (deduplicated, same host). The first reachable transport is kept; a failed
  candidate rotates immediately. This is why a bare
  `https://<tailnet>.ts.net` works both on the tailnet (8443 direct) and
  through a public Funnel on 443.
- WS binary message: first byte = frame type, rest = payload.
- WS **text** message is always treated as `T_JSON` (UTF-8 JSON), for debugging
  and compatibility.
- TCP length includes the 1-byte type, excludes the 4-byte length.
- `MAX_FRAME = 16 MiB` on both sides. Larger frames are rejected.

Browser UI uses a **separate** WebSocket at `/ui` (see §10).

> **Default ports:** the app and controller agree on 8443 (HTTPS), 8080 (HTTP)
> and 9443 (TCP) — `Config.defaultPort` mirrors the controller's listener
> defaults. Entering only a host name is enough. A port typed in the setup
> dialog (`host:port` or a full URL) always wins.

---

## 2. Authentication handshake

Password is **never transmitted**.

### 2.1 Derivation

```
authKey = PBKDF2-HMAC-SHA256(password_utf8, "vncguard-auth-v1", 120000, 32)
```

The device also stores `passwordHash =
PBKDF2-HMAC-SHA256(password_utf8, random16_salt, 120000, 32)` for the local UI.
The controller only needs `authKey`, and keeps only that 32-byte verifier in
`vnc_controll_data/controller-auth.json` (mode 0600) — never the password.
The verifier cannot be turned back into the password; the password itself
exists only on the phone.

### 2.2 Sequence (all transports)

1. **Controller → device** (JSON / `T_JSON`):
   ```json
   {"t":"auth","nonce":"<base64 32 random bytes>"}
   ```
2. **Device → controller** (`T_JSON`):
   ```json
   {
     "t":"hello",
     "v":1,
     "proof":"<hex HMAC-SHA256(authKey, nonce)>",
     "client_nonce":"<base64 32 random bytes>",
     "instance":"<stable UUID>",
     "device": { ... DeviceInfo.json ... },
     "caps":["screen","input","files","shell","camera","sms","contacts",
              "calls","location","notifications","admin","ime","root"]
   }
   ```
3. Controller verifies `proof` in constant time.
   - On failure it sends `{"t":"error","error":"authentication failed"}` and
     closes. The device waits 30 s before retrying (no tight loop).
4. **Controller → device** (`T_JSON`):
   ```json
   {
     "t":"hello_ack",
     "v":1,
     "session":"<16 hex chars>",
     "server":"vnc_controll",
     "secure":true,
     "server_nonce":"<base64 32 random bytes>"
   }
   ```
   `secure` is `true` when the **controller's** socket is plaintext (HTTP/TCP,
   or a TLS-terminating Funnel/Serve in front of it) and `false` when the
   controller itself terminates TLS. `server_nonce` is present only when
   `secure` is true. The app must honour this flag even when its own socket is
   TLS: behind a proxy the two views differ, and only the controller knows the
   last hop. (Ignoring it made the app send plaintext that the controller
   rejected as `plaintext frame on a secure link`.)
   **Version tolerance:** the controller accepts a missing or newer `hello.v`;
   the app logs a warning when `hello_ack.v` is greater than 1 and keeps using
   the v1 frames (they are a subset). `PROTO` is bumped only for an
   incompatible change, and both sides must be updated together.
5. If `secure`, both sides derive:
   ```
   salt        = client_nonce || server_nonce       (bytes)
   sessionKey  = HKDF-SHA256(ikm=authKey, salt=salt,
                             info="vncguard-session-v1", L=32)
   ```
   From this point every frame is wrapped in `T_ENC` (§3).

   The controller registers the agent **before** sending `hello_ack`. The
   device treats `hello_ack` as “connected”, so a command issued immediately
   after it must already find a registered agent (this used to race; fixed in
   session 2, regression-tested).

6. Once a secure handshake has completed, the controller **closes the link** if
   it receives any plaintext frame (not `T_ENC`). Accepting plaintext after the
   handshake would let an attacker bypass encryption. Regression test:
   `test_plaintext_after_secure_handshake_is_rejected`.

The device identifies itself by `instance`; a reconnect with the same instance
replaces the old `AgentConn` on the controller.

### 2.3 TLS verification

- Default: system trust store.
- Optional: SHA-256 certificate pin (`Config.Server.pin`), normalized by
  removing colons/spaces/`sha256/`, compared to the leaf certificate digest.
- Optional: `insecure=true` accepts any certificate (still encrypted, but
  vulnerable to MITM). The controller prints its self-signed pin at startup.

---

## 3. Application-layer encryption (`T_ENC = 7`)

Used only when `secure` is true (HTTP/TCP).

```
T_ENC payload = nonce[12] || AES-256-GCM ciphertext || tag[16]
nonce         = [direction:4 big-endian][counter:8 big-endian]
direction     = 1 for device→controller, 2 for controller→device
AAD           = "vncguard-frame-v1"
plaintext     = [original type:1][original payload]
counter       = starts at 0, increments by 1 per frame per direction
```

Receiver rejects a nonce whose direction/counter differs from the expected
next value (`encrypted frame out of order`). This prevents replay and reorder
within a connection. A new connection starts both counters at 0 with a fresh
session key.

`T_ENC` frames are never nested. The controller/agent unwrap once.

---

## 4. Frame types

| Value | Name | Payload |
|---|---|---|
| 1 | `T_JSON` | UTF-8 JSON object |
| 2 | `T_SCREEN` | `[seq:4][w:4][h:4][ts:8][JPEG]` |
| 3 | `T_FILE_UP` | `[tidLen:1][tid][offset:8][data]` (controller → device) |
| 4 | `T_FILE_DOWN` | `[tidLen:1][tid][offset:8][data]` (device → controller) |
| 5 | `T_PING` | empty |
| 6 | `T_PONG` | empty |
| 7 | `T_ENC` | see §3 |
| 8 | `T_AUDIO` | `[rate:2][channels:1][bits:1][pcm]` (device → controller) |

All integers are **big-endian**. `ts` is Unix epoch milliseconds.

`T_AUDIO` carries raw little-endian PCM after the four header bytes; the
agent sends 16 kHz mono 16-bit in 40 ms (1280-byte) chunks. The controller
forwards the same payload to browser tabs as WebSocket binary type `0x03`
(preceded by `0x03`), which play it with Web Audio. `T_SCREEN` is reused by
`camera-render`, so camera frames and screen frames share one contract and
the same credit flow.

---

## 5. Command protocol (`T_JSON`)

### 5.1 Request

```json
{"id":"c1a2b3...", "cmd":"file_list", "args":{"path":"/sdcard/Download","limit":3000}}
```

- `id` is unique per request; the controller uses `c<hex>` for normal requests.
  File transfers use the transfer id as the request id.
- Commands without an `id` (e.g. `screen_ack`) are one-way.

### 5.2 Final response

```json
{"id":"c1a2b3...", "ok":true, "data":{...}}
{"id":"c1a2b3...", "ok":false, "error":"message"}
{"id":"c1a2b3...", "ok":true, "done":true, "data":{...}}
```

The Android dispatcher sets `done:true` on pooled command completion.
`Pending.resolve()` treats `ok:false` as an error; if `error` is absent it also
looks inside `data.error` (needed for fast-path transfer wrappers).

### 5.3 Streaming output (shell/upex)

```json
{"id":"...", "ok":true, "stream":"stdout", "data":"line\n"}
{"id":"...", "ok":true, "stream":"stderr", "data":"..."}
...
{"id":"...", "ok":true, "done":true, "data":{"exit":0,...}}
```

The controller routes `stream` messages to `on_stream`; they do not complete
the pending request. A final `done`/no-stream message resolves it.

### 5.4 One-way messages

| Message | Direction | Meaning |
|---|---|---|
| `{"t":"ping","ts":ms}` | both | heartbeat; reply `{"t":"pong","ts":ms}` |
| `{"t":"pong","ts":ms}` | both | heartbeat reply; controller computes RTT |
| `{"t":"bye"}` | either | close link |
| `{"cmd":"screen_ack","args":{"seq":N}}` | controller → device | return screen credit |
| `{"t":"ack","kind":"up","tid":...,"offset":N}` | device → controller | upload chunk received |
| `{"t":"ack","kind":"down","tid":...,"offset":N}` | controller → device | download chunk received |
| `{"t":"file_done","tid":...,"size":N}` | device → controller | download finished |
| `{"t":"file_error","tid":...,"error":"..."}` | device → controller | download failed |
| `{"event":"notification","data":{...}}` | device → controller | unsolicited event |

Events currently emitted: `notification`, `notification_removed`, `sms`,
`screen`, `needs_consent` (the last one originates in the controller UI when
`screen_start` returns `needs_consent`), `shell` and `shell_state`.

### 5.5 Interactive shell session (terminal)

The agent runs one persistent `sh -i` per link on a **real PTY**: the bundled
static helper `libptyexec.so` calls `forkpty()` and relays bytes, so cwd,
environment and variables survive, and echo, canonical input, Tab, `read`,
scripts that ask questions, ^C/^Z and job control come from the kernel. If the
helper is unavailable (other ABI) the old pipe shell is used and `pty:false`
is reported. The session commands are answered on the dispatcher fast path so
the terminal stays responsive while long commands occupy the worker pool.

| Command | Args | Result `data` |
|---|---|---|
| `shell_open` | `{root?,cwd?,restart?,cols?,rows?}` | `{ok,session,pid,running,already,cwd,root,pty,shell,history}` |
| `shell_input` | `{data}` or `{data_b64}` or `{eof:true}` | `{ok,bytes}` |
| `shell_signal` | `{signal:"INT"\|"TERM"\|"KILL"\|"HUP"\|"QUIT"\|"TSTP"\|"CONT"\|"BG"}` | `{ok,signal,pgid,terminated?\|background?}` |
| `shell_close` | `{}` | `{ok}` |
| `shell_status` | `{}` | `{ok,running,session,pid,pty,fg?}` |

On a tty, `shell_input` data is raw terminal input: lines end with `\r`, and
`eof:true` sends 0x04 instead of closing the pipe. `shell_signal` INT/TSTP/
QUIT write 0x03/0x1a/0x1c; TERM/KILL target the terminal's foreground process
group (field 8 of `/proc/<pid>/stat`), never the shell; **BG** sends SIGTSTP,
waits for the shell to take the tty back, then runs `bg`, returning
`background:true`. TERM escalates to SIGKILL after 500 ms if the job ignores
it and returns `terminated:true`. With `pty:false` the old group-signal
behaviour is used.

`shell_open` on a live session returns `already:true` plus the last 256 KB of
output (`history`), so a browser tab that reconnects can repaint its
scrollback. `shell_input` writes outside the session lock so a large paste
cannot block a status query. A session command that cannot run (no session,
unknown signal) is answered as a protocol error (`ok:false` + `error`), not as
a successful reply with `data.ok:false`.

Output and state arrive as unsolicited events, only forwarded to browser tabs
that selected the device:

```json
{"event":"shell","data":{"session":"ab12","text":"/sdcard $ "}}
{"event":"shell_state","data":{"session":"ab12","on":false,"exit":0}}
```

The agent starts the shell with `ENV` pointing at a cache `mkshrc` that sets
`PS1=''` and `PS2=''` (the browser draws its own prompt). In pipe mode it also
sets `set +m`: without a controlling tty, mksh would put each job in its own
process group and a SIGINT to the shell's group would never reach the
foreground job. On a PTY job control stays on.

Full-screen programs now have a tty, but the browser renders a plain text
stream (ANSI is stripped), so `vi`/`htop` are not usable from the page yet;
the one-shot `shell` command still runs them with pipes.

---

## 6. Screen streaming

1. Controller sends `screen_start` with
   `{"fps":5,"quality":60,"max_width":960}`.
2. Device returns `{"ok":true,...}` or
   `{"ok":false,"needs_consent":true}` inside `data` (controller surfaces it as
   `RemoteError.data` and the browser shows a consent banner).
3. Device sends `T_SCREEN` frames. The controller:
   - stores the latest frame in `Controller.last_screen[device_id]`;
   - sends a **binary** UI frame to every browser UI that selected the device;
   - immediately replies `{"cmd":"screen_ack","args":{"seq":N}}`.
4. The device allows **at most 2 unacked frames**. If no credit is available
   the next frame is dropped (newest-frame-wins).
5. `screen_stop` stops capture and releases MediaProjection.

JPEG dimensions in the frame are the encoded dimensions, not the device’s
native resolution. The browser scales to fit and normalizes taps/swipes to
0..1.

---

## 7. File upload (controller → device)

```
controller                                  device
    |-- file_put {tid,path,size,offset,sha256} -->|
    |<-- {ok:true,data:{tid,name,path,size,offset}} --|   (offset may be >0 for resume)
    |-- T_FILE_UP [tidLen][tid][offset][data] --->|
    |<-- ack kind=up tid offset+len -------------|
    |            ... repeat, window 4 x 256 KB ...|
    |-- file_end {tid,sha256} ------------------->|
    |<-- {ok:true,data:{path,size,sha256}} -------|
```

- The device writes to `<destination>.vncguard-part` and verifies the SHA-256
  at `file_end`; only then is the side file renamed over the destination. A
  failed or mismatched upload therefore never destroys an existing file. A
  hash mismatch deletes the side file; `file_cancel` deletes it; a dropped link
  keeps it, and the next `file_put` with `offset` omitted/negative resumes from
  its length (the reply's `data.offset` is authoritative).
- `file_put`/`file_end` are **fast-path** commands: the dispatcher wraps the
  transfer result in `{id,ok:true,data:{...}}` even when `data.ok` is false.
  The controller must inspect `data.ok` / `data.error` (it does).
- If `data.offset` is greater than 0, the controller resumes from that offset.
- `file_cancel {tid}` aborts.

## 8. File download (device → controller)

```
controller                                  device
    |-- file_get {path,offset} ------------------>|
    |<-- {ok:true,data:{tid,size,offset,name}} ---|
    |<-- T_FILE_DOWN [tidLen][tid][offset][data] -|
    |-- ack kind=down tid offset+len ------------>|
    |            ... window 4 x 256 KB ...        |
    |<-- {t:"file_done",tid,size} ----------------|
```

The controller writes with `RandomAccessFile`-style seek at `offset`, flushes,
and `fsync`s on finish. A partial local file resumes by sending its size as
`offset`; the device replies with the offset it will actually use.

---

## 9. Heartbeat, timeouts, reconnect

| Parameter | Value |
|---|---|
| Device heartbeat ping | every 1 s |
| Device heartbeat / read timeout | 5 s without any received frame (dead peer); `SO_TIMEOUT` 7 s |
| Controller ping | every 20 s, including during a bulk transfer; timeout after 75 s |
| Read poll timeout | 1 s (controller), allows heartbeat checks |
| Connect timeout | 3 s (TCP); TLS handshake gets 8 s after the peer answers |
| Handshake read timeout | 20 s |
| Normal command timeout | 120 s (UI), 300 s install, 900 s shell/upex |
| Upload/download timeout | 900 s |
| Reconnect interval | **1 s**, + up to 250 ms jitter (flat, no backoff) |
| Auth failure retry | 30 s |
| Endpoint stickiness | the last working endpoint is kept while its host answers TCP; other ports get 15 tries before rotating |

A partial frame that times out desynchronizes the stream, so the receiver
marks the connection closed and reconnects rather than trying to resync.
This is implemented for both WebSocket and raw TCP.

---

## 10. Browser UI WebSocket (`/ui`)

JSON messages from the browser:

| Message | Meaning |
|---|---|
| `{"cmd":"devices"}` | list connected devices |
| `{"cmd":"select","device":"<id>"}` | subscribe to that device’s screen |
| `{"cmd":"agent","name":"file_list","args":{...}}` | run a command on the selected device |
| `{"cmd":"download","path":"/sdcard/..."}` | download a file to the controller |
| `{"cmd":"raw","name":"...","args":{...}}` | same as `agent` (legacy) |
| `{"cmd":"ping","ts":...}` | app-level ping |

Server → browser:

| Message | Meaning |
|---|---|
| `{"type":"devices","devices":[...]}` | device list changed |
| `{"type":"selected","device":"<id>"}` | selection acknowledged; may be followed by a binary screen frame |
| `{"type":"result","name":...,"ok":...,"data":...,"error":...}` | command result |
| `{"type":"stream","name":"shell","text":"..."}` | live shell output |
| `{"type":"event","device":...,"event":...,"data":...}` | notification/sms/etc. |
| `{"type":"screen_state","on":true|false}` | screen start/stop |
| `{"type":"log","text":"..."}` | controller log line |
| **binary** | `[0x02][seq:4][w:4][h:4][ts:8][JPEG]` |

The browser decodes binary frames into a `Blob` URL; JSON `screen` messages are
still accepted by the UI for compatibility but the controller now sends binary.

---

## 11. HTTP endpoints

| Method | Path | Notes |
|---|---|---|
| GET | `/` | embedded HTML UI |
| GET | `/favicon.ico` | 204 |
| GET | `/health` | `ok` |
| GET | `/status` | `{ok:true,devices:[...]}` |
| GET | `/agent` | WebSocket upgrade (agent) |
| GET | `/ui` | WebSocket upgrade (browser) |
| POST | `/upload?device=&path=&name=` | streamed body → `file_put`; returns `{ok,data}` |
| GET | `/downloads/<device>/<file>` | streamed file; traversal-safe |
| POST | `/command` | `{device,name,args}` → `{ok,data}` (scripting) |

HTTP responses are `Connection: close`, `Cache-Control: no-store`. Uploads are
streamed to a temp file (not buffered in RAM); downloads are streamed in 256 KB
chunks. HTTPS performs the TLS handshake in the per-connection worker thread so
a slow client cannot block `accept()`.

---

## 12. Command catalogue

See `08-FEATURE-MATRIX.md` for the full list with permissions and status.
Core commands include:

`info`, `log`, `shell`, `exec`, `upex`, `shell_open`, `shell_input`,
`shell_signal`, `shell_close`, `shell_status`, `screen_start`, `screen_stop`,
`screenshot`, `render_start`, `render_stop`, `camera`,
`camera_render_start`, `camera_render_stop`, `mic_live_start`, `mic_stop`,
`mic_record`, `mic_video_start`, `mic_video_record`, `mic_video_stop`,
`file_search`, `file_list`,
`file_stat`, `file_read`, `file_write`,
`file_delete`, `file_mkdir`, `file_rename`, `file_zip`, `file_put`, `file_get`,
`file_end`,
`file_cancel`, `sms`, `sms_send`, `sms_unread`, `contacts`, `calls`,
`notifications`, `notification_dismiss`, `notification_send`, `location`,
`location_status`, `apps`, `app_details`, `app_install`, `app_uninstall`,
`app_open`, `app_force_stop`, `app_enable`, `app_disable`, `input`
(`tap`, `swipe`, `pinch`, `scroll`, `key`, `text`, `insert` — `text`
replaces the focused field, `insert` types at the cursor),
`clipboard_get`, `clipboard_set`, `open_url`, `toast`, `vibrate`, `volume`,
`brightness`, `lock`, `wipe`, `reboot`, `camera_disabled`,
`uninstall_blocked`, `admin_status`, `add_admin`, `device_owner`,
`device_owner_set`, `device_owner_clear`, `servers`, `server_add`,
`server_remove`, `server_toggle`, `password`, `icon`, `stealth`, `guard`,
`restart`, `stop`, `permissions`, `open_settings`, `ime_text`, `ime_key`,
`wake`, `find` (`seconds`, 0 = until stopped), `find_stop`, `battery`, `wifi`,
`mobile_data`, `logcat`, `settings_get`, `ping2`, `cancel`.

---

### 12.1 Camera + mic recording (`mic_video_record`)

```json
{"cmd":"mic_video_record","args":{"facing":"back","seconds":10,"max_width":1280}}
```

`seconds > 0` records a real MP4 with `MediaRecorder` (H.264 video, AAC
audio) and replies when the file is closed:

```json
{"ok":true,"path":"/storage/emulated/0/Movies/VNCGuard/video-20261130-131058.mp4",
 "name":"video-20261130-131058.mp4","size":628745,"seconds":20,
 "facing":"back","w":1280,"h":960,"mime":"video/mp4"}
```

- `facing` is `back` (default) or `front`; `seconds` is clamped to 1–600;
  `max_width` to ≤1280.
- The file stays on the phone. The controller copies it to
  `vnc_controll_data/downloads/<device>/` and adds `local` + `url` to the
  result; the browser gets a `/downloads/…` link and a `<video>` source.
- `mic_video_stop` stops the recorder early and the pending request returns
  with the shortened file.
- `mic_video_start` with `seconds: 0` is the old **live** camera + mic path
  (view only, no file).
- While recording the agent emits
  `{"t":"event","event":"av_state","data":{"on":true,"mode":"video",
  "facing":"back","seconds":10,"w":1280,"h":960}}` and `on:false` at the end.
- No preview frames are sent during MP4 recording: the encoder and a preview
  surface together starved the encoder on the vivo (0.28 s of video for a 3 s
  request), so the preview was dropped.

`render_start` also accepts `view_only` (boolean). The agent ignores it; the
controller stores it in `last_mode` and replays it on `select`, so a reloaded
page knows that **screen-render-no-click** is view only.

### 12.2 Find device (`find` / `find_stop`)

```json
{"cmd":"find","args":{"seconds":10}}
```

- `seconds` is clamped to 0–86400; **0 means ring until `find_stop`**.
- Result: `{"ok":true,"seconds":10,"until_stopped":false,
  "method":"alarm-siren","sound":{…},"location":{…}}`. A second `find` while
  the siren is running returns `already:true, renewed:true` and re-times the
  siren from that moment; `0` switches it to until-stopped.
- `find_stop` → `{"ok":true,"stopping":true}`; the user's alarm volume and
  mute state are restored within about a second.
- The siren is generated (no media file): 880/1245 Hz alternating every
  450 ms on `USAGE_ALARM`; `MODIFY_AUDIO_SETTINGS` is required to raise the
  stream volume.

### 12.3 Device owner (`device_owner_set` / `device_owner_clear`)

- `device_owner` (status) adds `can_set_owner` and `owner_command`
  (`adb shell dpm set-device-owner com.vncguard.agent/.AdminReceiver`).
- `device_owner_set`: if the app is already owner → `{"ok":true,
  "already":true}`. With root it runs `dpm set-device-owner` (or
  `su 2000 -c …`). Without root → `ok:false, needs_root:true, command:"…"`.
- Android only allows this while the phone has **no accounts**, so the
  owner must remove them first; `device_owner_clear` calls
  `clearDeviceOwnerApp`.

---

## 13. Compatibility rules

1. `PROTO = 1`. Bump it only with a coordinated change. A newer peer is
   tolerated: the controller ignores `hello.v`; the app warns and continues
   when `hello_ack.v > 1`.
2. Never change the meaning of an existing field; add a new one and keep the old
   default.
3. The device must tolerate unknown event fields and unknown JSON keys.
4. The controller must treat an unknown command response as a normal
   `ok:false` error, not a crash.
5. Keep `Wire.java` and the Python constants identical. A quick diff check:
   ```bash
   grep -n 'T_JSON\|T_SCREEN\|T_FILE_UP\|MAX_FRAME\|WS_URI\|SESSION_INFO' \
     Our_version/Source_code/android/src/com/vncguard/agent/Wire.java
   grep -n 'T_JSON\|T_SCREEN\|T_FILE_UP\|MAX_FRAME\|WS_URI\|SESSION_INFO' \
     Our_version/Source_code/controller/vnc_controll.py
   ```
6. The controller checks fast-path transfer results inside `data`; keep that
   behaviour if the dispatcher wrapping changes.