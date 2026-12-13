# Security and Play Store notes

Last updated: 2026-11-29.

This is a **dual-use remote-support / parental-control agent**. It is powerful by
design. Read this before distributing it, and especially before submitting it to
Google Play.

---

## 1. Threat model

### Assets

- Screen contents (messages, banking, photos, passwords typed on screen).
- Files on shared storage.
- SMS, contacts, call log, notifications, location.
- Camera and microphone.
- The ability to install/uninstall apps, run shell commands, lock/wipe.
- The parent password and the controller’s auth key.

### Adversaries

| Adversary | Capability | Mitigation |
|---|---|---|
| Passive network observer | Sees packets on Wi-Fi/ISP | TLS for HTTPS; AES-256-GCM for HTTP/TCP; password never sent |
| Active network attacker (no TLS) | Can relay/modify packets | GCM authentication prevents forgery; **relay is still possible**; use HTTPS + pin |
| Attacker with a captured transcript | Replay | Fresh server nonce per connection; HMAC proof; per-frame counters |
| Malicious/compromised controller | Full control of the device | Password gate, visible notification, device-owner limits, user education |
| Child trying to disable/uninstall | Physical access to the device | Password gate, accessibility overlay, device-owner mode, boot persistence |
| Malicious app on the device | Reads app data | `allowBackup=false`, private SharedPreferences, no exported file provider |
| Thief | Physical access | Device admin lock/wipe, strong device lock, no password recovery |
| Root/ADB user | Full access | Cannot be defended against; root detection is informational only |

### Non-goals

- Resistance to a factory reset, ADB with debugging enabled, or a rooted device.
- Covert operation. The app shows a foreground-service notification (Android
  requires it); “stealth” only minimizes it.
- Hiding from the device owner. The parent is expected to disclose the agent.

---

## 2. Cryptographic design

### Password storage and authentication

```
passwordHash = PBKDF2-HMAC-SHA256(password, random16_salt, 120000, 32)
authKey      = PBKDF2-HMAC-SHA256(password, "vncguard-auth-v1", 120000, 32)
proof        = HMAC-SHA256(authKey, server_nonce)
```

- The password is never transmitted.
- The local hash uses a random salt; the auth key uses a fixed protocol salt so
  the controller can derive the same key.
- Compare in constant time (`MessageDigest.isEqual` / custom XOR).
- 120,000 PBKDF2 iterations is a reasonable 2026 baseline for a mobile app, but
  PBKDF2 is not memory-hard; a strong parent password is still essential.
- An attacker who captures a nonce + proof can mount an **offline dictionary
  attack** on the password. Use a long, random parent password (12+ chars), not
  `123456`.

### Session encryption (HTTP/TCP)

```
sessionKey = HKDF-SHA256(authKey, clientNonce || serverNonce,
                         "vncguard-session-v1", 32)
T_ENC      = [dir:4][counter:8] || AES-256-GCM(type||payload,
                                               aad="vncguard-frame-v1")
```

- Fresh 32-byte nonces per side per connection.
- Strict per-direction counters reject replay/reorder.
- GCM authentication rejects tampering.
- The controller uses `cryptography` when available; otherwise a pure-Python
  AES/GHASH fallback with the same output.

### TLS

- HTTPS is the default and preferred transport.
- Default verification uses the system trust store.
- Optional SHA-256 pin (`Config.Server.pin`) protects against a compromised CA.
- “Allow self-signed” (`insecure`) accepts any certificate — it still encrypts
  but is vulnerable to MITM. It exists for LAN/self-hosted controllers. Prefer
  pinning instead.
- Minimum TLS 1.2 on the controller.

### Transport-layer caveat

Without TLS, the protocol is **application-encrypted but not server-authenticated
at the transport layer**. An active attacker can relay the connection between
device and controller (they cannot read or forge frames without `authKey`, but
they can proxy). Use HTTPS + pin on untrusted networks.

---

## 3. Application hardening present

- Path traversal protection in `FileManager` and `/downloads/`.
- Frame size caps (`MAX_FRAME = 16 MiB`) and body caps (16 MB JSON, 2 GB upload).
- Bounded queues and per-connection threads.
- Timeouts on handshake, commands, transfers, heartbeats; partial frames close
  the connection.
- `allowBackup=false`; no exported file provider; `ApkProvider` is
  `exported=false` with URI grants.
- Password gate in `SetupActivity` (5 wrong unlocks finish the activity) and an
  accessibility overlay on uninstall/force-stop/deactivate screens.
- Device-admin lock/wipe; optional device-owner uninstall blocking.
- No analytics, ads, or third-party SDKs.
- Hidden launcher icon disables only `LauncherActivity`; the service keeps
  running (reopen via secret dialer code or notification).

## 4. Known security limitations

1. **Accessibility guard is bypassable.** The user can disable the accessibility
   service in Settings (the guard tries to block that screen), use ADB, boot into
   safe mode, or factory reset. Only device-owner mode gives OS-level uninstall
   blocking.
2. **Root/ADB defeats everything.** The app cannot protect data from a root user.
3. **Self-signed TLS without pinning** is vulnerable to MITM. The controller
   prints its pin; paste it or use a real certificate.
4. **HTTP/TCP exposure to the internet** is not recommended. Bind to a LAN/
   Tailscale interface, use a firewall, or use HTTPS.
5. **Screenshot/screen capture may include sensitive data.** Treat downloads and
   the controller data directory as sensitive.
6. **Logs may contain PII** (package names, paths, SMS counts). Clear logs before
   sharing a device.
7. **No remote wipe of the controller data**; delete `vnc_controll_data/`
   manually.
8. **Password recovery does not exist.** A lost password means reinstall/
   factory reset by design.
9. **PBKDF2 on the UI thread** (P0-2) is a denial-of-service/ANR risk, not a
   cryptographic weakness.

### Operational recommendations

- Use a 12+ character random parent password; store it in a password manager.
- Prefer HTTPS with a pin; do not expose HTTP/TCP ports to the public internet.
- Use Tailscale/ngrok/pinggy or a VPN instead of port-forwarding.
- Keep the controller host patched; the data directory contains device files.
- Change the password if the controller host is lost; re-add servers.
- Enable device-owner mode on managed devices if uninstall resistance matters.
- Keep the release keystore offline and backed up.

---

## 5. Google Play policy reality

**The requested feature set is very likely incompatible with Google Play
policy as-is.** This is not a code bug; it is a product/policy decision. The
following are the main conflicts. Verify the current policy text before
submitting, because Google changes it.

| Feature / permission | Policy area | Likely outcome |
|---|---|---|
| Hidden launcher icon + stealth notification | Deceptive behaviour / malware; user must know an app is installed | **Rejected** unless clearly disclosed and reversible; “stealth” is a red flag |
| Accessibility service used for remote control and uninstall blocking | Accessibility API policy: must be for accessibility, with disclosure/consent; not for remote control or preventing uninstall | **Rejected** in this form |
| `MANAGE_EXTERNAL_STORAGE` | All-files access is limited to file managers, backup, anti-virus, etc.; parental control usually does not qualify | **Rejected** without a strong declaration; use SAF |
| `QUERY_ALL_PACKAGES` | Restricted package visibility; needs a declared core use | **Rejected/declaration required** |
| `REQUEST_INSTALL_PACKAGES` | Restricted; must be core functionality and disclosed | **Declaration required** |
| `READ_SMS`, `SEND_SMS`, `READ_CALL_LOG` | Restricted permissions; default-handler or narrow exceptions; parental-control exception may exist but needs declaration | **Declaration + review; often rejected** |
| `ACCESS_BACKGROUND_LOCATION` | Background location declaration and prominent disclosure | **Declaration required** |
| Remote screen viewing/control | Device and Network Abuse; must not facilitate unauthorized control; parental control is allowed with consent/disclosure | **Allowed with strict disclosure**, otherwise rejected |
| Foreground service types (camera/mic/location/mediaProjection) | Must match active use and permissions | Review risk |
| Target API level | Must target a recent API (currently 35+) | Must comply |
| Data safety / privacy policy | Must disclose collection/sharing of screen, files, SMS, location | **Required** |
| Families policy (if targeting children) | Additional restrictions on ads, data, permissions | **Required if in Families** |

### What a policy-safe variant would need

If Play distribution is required, consider a separate “consent-first” build:

1. **No hidden icon / no stealth.** Always show the launcher icon and a clear
   ongoing notification with a “stop” action.
2. **Accessibility**: either remove it, or make it an explicitly disclosed
   accessibility feature with an in-app consent screen; do not use it to block
   uninstall or for covert remote control.
3. **Files**: use the Storage Access Framework (user picks folders) instead of
   `MANAGE_EXTERNAL_STORAGE`.
4. **Apps**: drop `QUERY_ALL_PACKAGES`; query only declared packages or use
   user-selected packages.
5. **SMS/Call Log**: make the app a default handler or remove the feature; file
   the restricted-permission declaration with a clear core use.
6. **Uninstall protection**: rely on device-owner/enterprise provisioning, not
   on blocking the Settings UI. Publish as an enterprise/MDM app or side-load.
7. **Prominent disclosure** before enabling remote screen/files/SMS/location,
   with affirmative consent, and a privacy policy.
8. **Data safety** form covering screen, files, SMS, contacts, location,
   diagnostics.
9. **Target the current API** and declare every foreground-service type.

### Recommended distribution for the current build

- **Side-load** for family/personal use with informed consent, or
- **Enterprise/MDM** (device owner) distribution, or
- Keep it as an internal/private build and do not upload to Play.

Do not attempt to disguise the app to pass review. That is a policy violation
and can lead to account termination.

---

## 6. Signing and release hygiene

- **Current keystore:** `Our_version/keystore/vncguard-release.jks` +
  `keystore.properties` (generated for local testing).
- The keystore password is stored in `keystore.properties` in plain text. Keep
  that file private; do not commit it to a public repo.
- **Replace it with your Play upload key** before publishing. Use Play App
  Signing.
- Back up the keystore and passwords offline. Losing them prevents updates.
- Increment `versionCode` for every upload (`build.sh` and the manifest).
- `apksigner verify --print-certs` must pass before distribution.
- The `.idsig` file is a v4 signature sidecar; keep it with the APK if using
  `adb install --incremental`.

---

## 7. Incident response

If a controller host or password is compromised:

1. Change the parent password on the device (Setup → Change password). All
   links reconnect with the new auth key.
2. Remove unknown servers from the device (Setup → servers → Delete/Disable).
3. Stop the agent if necessary (Setup → Stop, or notification action).
4. On the controller, delete `vnc_controll_data/` (cert, downloads, uploads) and
   rotate the TLS certificate (`controller-cert.pem`/`controller-key.pem`).
5. Review `Logx` on the device and controller logs for unexpected commands.
6. If the device is lost, use device-admin lock/wipe (if configured) or a
   device finder; do not rely on the agent alone.

---

## 8. Security checklist before delivery

- [ ] No hardcoded passwords or test credentials in the APK/controller.
- [ ] `keystore.properties` not shipped publicly.
- [ ] `allowBackup=false`; no exported components without a permission.
- [ ] All intents/`PendingIntent`s use the correct mutability/export flags for
      API 31+.
- [ ] TLS verification is not disabled by default.
- [ ] HTTP/TCP warning is visible in the setup UI.
- [ ] Accessibility disclosure is present and honest.
- [ ] Privacy policy / data-safety text prepared if distributing.
- [ ] Play policy decision documented (side-load vs policy-safe variant).