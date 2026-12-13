#!/usr/bin/env python3
"""
vnc_controll.py - single-file controller for VNC Guard (vnc_client.apk).

Runs on any OS with Python 3.8+.  HTTPS/HTTP use a built-in WebSocket server;
TCP uses the raw length-prefixed protocol.  The browser UI is served from the
same HTTP(S) port as the agent endpoint (/agent), so a phone only needs the
controller host and port.

No third-party packages are required.  If `cryptography` is installed the
AES-GCM path uses it; otherwise a pure-Python AES-256-GCM implementation is
used (HTTP/TCP only - HTTPS uses TLS from the standard library).
"""

from __future__ import annotations

import argparse
import base64
import hashlib
import hmac
import json
import os
import queue
import re
import secrets
import shlex
import shutil
import signal
import socket
import ssl
import struct
import subprocess
import sys
import threading
import time
import traceback
import urllib.parse
import uuid
import webbrowser
import zipfile
from dataclasses import dataclass, field
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any, Callable, Dict, List, Optional, Tuple

# --------------------------------------------------------------------------
# Protocol constants (must match Wire.java)
# --------------------------------------------------------------------------
PROTO = 1
T_JSON = 1
T_SCREEN = 2
T_FILE_UP = 3
T_FILE_DOWN = 4
T_PING = 5
T_PONG = 6
T_ENC = 7
# Live microphone PCM: [rate:2][channels:1][bits:1][pcm...]
T_AUDIO = 8
MAX_FRAME = 16 * 1024 * 1024
WS_URI = "/agent"
WS_PROTOCOL = "vncguard.v1"
SESSION_INFO = b"vncguard-session-v1"
AUTH_SALT = b"vncguard-auth-v1"
PBKDF2_ITERATIONS = 120000
AUTH_KEY_BYTES = 32
CHUNK = 256 * 1024
WINDOW = 4
SCREEN_WINDOW = 2

LOG_LOCK = threading.Lock()
VERBOSE = False
TLS_FAIL_LOCK = threading.Lock()
TLS_FAIL_LAST: Dict[str, float] = {}


def log(msg: str, level: str = "INFO") -> None:
    stamp = time.strftime("%H:%M:%S")
    with LOG_LOCK:
        print("[%s] %-5s %s" % (stamp, level, msg), flush=True)


def note_tls_failure(ip: str, exc: Exception) -> None:
    """Explain a failed TLS handshake once per minute per client IP.

    A phone that does not trust the self-signed certificate and a Tailscale
    Serve proxy that speaks plain HTTP to the HTTPS port both look like
    "no connection" in the app; the message names the actual cause.
    """
    now = time.time()
    with TLS_FAIL_LOCK:
        if now - TLS_FAIL_LAST.get(ip, 0.0) < 60.0:
            return
        TLS_FAIL_LAST[ip] = now
    text = str(exc)
    low = text.lower()
    if "certificate unknown" in low or "unknown ca" in low or "certificate_unknown" in low:
        log("TLS from %s rejected: the client does not trust the controller's "
            "self-signed certificate. In the Android app tick 'Allow "
            "self-signed certificate' or paste the pin from the banner; in a "
            "browser choose Advanced -> Proceed." % ip, "WARN")
    elif "wrong version number" in low or "http request" in low:
        log("TLS from %s rejected: the client sent plain HTTP to the HTTPS "
            "port. Use https:// (port 8443) or the HTTP listener." % ip, "WARN")
    else:
        log("TLS handshake from %s failed: %s" % (ip, text), "WARN")


def vlog(msg: str) -> None:
    if VERBOSE:
        log(msg, "DEBUG")


def b64e(data: bytes) -> str:
    return base64.b64encode(data).decode("ascii")


def b64d(text: str) -> bytes:
    return base64.b64decode(text or "")


def sha256_hex(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def constant_time_eq(a: bytes, b: bytes) -> bool:
    return hmac.compare_digest(a, b)


# --------------------------------------------------------------------------
# Password / HKDF
# --------------------------------------------------------------------------
def derive_auth_key(password: str) -> bytes:
    return hashlib.pbkdf2_hmac(
        "sha256", password.encode("utf-8"), AUTH_SALT, PBKDF2_ITERATIONS, AUTH_KEY_BYTES
    )


# The controller never stores the password itself, only the 32-byte PBKDF2
# verifier used for the HMAC challenge.  The password stays on the phone
# (and in the operator's head); this file cannot be turned back into it.
def auth_key_path(data_dir: Path) -> Path:
    return data_dir / "controller-auth.json"


def load_saved_auth_key(data_dir: Path) -> bytes:
    try:
        obj = json.loads(auth_key_path(data_dir).read_text("utf-8"))
        key = b64d(str(obj.get("key", "")))
        if len(key) == AUTH_KEY_BYTES:
            return key
    except Exception:
        pass
    return b""


def save_auth_key(data_dir: Path, key: bytes) -> None:
    path = auth_key_path(data_dir)
    try:
        path.parent.mkdir(parents=True, exist_ok=True)
        old = load_saved_auth_key(data_dir)
        if old and not constant_time_eq(old, key):
            # Keep the previous verifier so a mistyped --password can be
            # undone by restoring the backup.
            try:
                os.replace(path, path.with_name(path.name + ".bak"))
            except Exception:
                pass
        tmp = path.with_suffix(".tmp")
        tmp.write_text(json.dumps({
            "version": 1,
            "kdf": "PBKDF2-HMAC-SHA256",
            "iterations": PBKDF2_ITERATIONS,
            "key": b64e(key),
        }, indent=2) + "\n", "utf-8")
        try:
            os.chmod(tmp, 0o600)
        except Exception:
            pass
        os.replace(tmp, path)
    except Exception as e:
        log("could not save the controller key: %s" % e, "WARN")


def hmac_sha256(key: bytes, data: bytes) -> bytes:
    return hmac.new(key, data, hashlib.sha256).digest()


def hkdf(ikm: bytes, salt: bytes, info: bytes, length: int) -> bytes:
    prk = hmac.new(salt if salt else b"\x00" * 32, ikm, hashlib.sha256).digest()
    out = b""
    t = b""
    counter = 1
    while len(out) < length:
        t = hmac.new(prk, t + info + bytes([counter]), hashlib.sha256).digest()
        out += t
        counter += 1
    return out[:length]


# --------------------------------------------------------------------------
# Pure-Python AES-256 + GCM (fallback when `cryptography` is unavailable)
# --------------------------------------------------------------------------
SBOX = bytes.fromhex(
    "637c777bf26b6fc53001672bfed7ab76"
    "ca82c97dfa5947f0add4a2af9ca472c0"
    "b7fd9326363ff7cc34a5e5f171d83115"
    "04c723c31896059a071280e2eb27b275"
    "09832c1a1b6e5aa0523bd6b329e32f84"
    "53d100ed20fcb15b6acbbe394a4c58cf"
    "d0efaafb434d338545f9027f503c9fa8"
    "51a3408f929d38f5bcb6da2110fff3d2"
    "cd0c13ec5f974417c4a77e3d645d1973"
    "60814fdc222a908846eeb814de5e0bdb"
    "e0323a0a4906245cc2d3ac629195e479"
    "e7c8376d8dd54ea96c56f4ea657aae08"
    "ba78252e1ca6b4c6e8dd741f4bbd8b8a"
    "703eb5664803f60e613557b986c11d9e"
    "e1f8981169d98e949b1e87e9ce5528df"
    "8ca1890dbfe6426841992d0fb054bb16"
)


def _xtime(a: int) -> int:
    a <<= 1
    if a & 0x100:
        a ^= 0x11B
    return a & 0xFF


def _mul(a: int, b: int) -> int:
    r = 0
    while b:
        if b & 1:
            r ^= a
        a = _xtime(a)
        b >>= 1
    return r


def _ror32(x: int, n: int) -> int:
    return ((x >> n) | (x << (32 - n))) & 0xFFFFFFFF


TE0: List[int] = []
for _i in range(256):
    _s = SBOX[_i]
    _s2 = _xtime(_s)
    _s3 = _s2 ^ _s
    TE0.append((_s2 << 24) | (_s << 16) | (_s << 8) | _s3)
TE1 = [_ror32(x, 8) for x in TE0]
TE2 = [_ror32(x, 16) for x in TE0]
TE3 = [_ror32(x, 24) for x in TE0]


def _sub_word(x: int) -> int:
    return (
        (SBOX[(x >> 24) & 0xFF] << 24)
        | (SBOX[(x >> 16) & 0xFF] << 16)
        | (SBOX[(x >> 8) & 0xFF] << 8)
        | SBOX[x & 0xFF]
    )


def _rot_word(x: int) -> int:
    return ((x << 8) | (x >> 24)) & 0xFFFFFFFF


def _expand_key(key: bytes) -> Tuple[List[int], int]:
    nk = len(key) // 4
    nr = nk + 6
    w = list(struct.unpack(">%dI" % nk, key))
    rcon = 1
    for i in range(nk, 4 * (nr + 1)):
        temp = w[i - 1]
        if i % nk == 0:
            temp = _sub_word(_rot_word(temp)) ^ (rcon << 24)
            rcon = _xtime(rcon)
        elif nk > 6 and i % nk == 4:
            temp = _sub_word(temp)
        w.append((w[i - nk] ^ temp) & 0xFFFFFFFF)
    return w, nr


def _encrypt_block(w: List[int], nr: int, block: bytes) -> bytes:
    s0, s1, s2, s3 = struct.unpack(">4I", block)
    s0 ^= w[0]
    s1 ^= w[1]
    s2 ^= w[2]
    s3 ^= w[3]
    k = 4
    for _ in range(1, nr):
        t0 = TE0[(s0 >> 24) & 0xFF] ^ TE1[(s1 >> 16) & 0xFF] ^ TE2[(s2 >> 8) & 0xFF] ^ TE3[s3 & 0xFF] ^ w[k]
        t1 = TE0[(s1 >> 24) & 0xFF] ^ TE1[(s2 >> 16) & 0xFF] ^ TE2[(s3 >> 8) & 0xFF] ^ TE3[s0 & 0xFF] ^ w[k + 1]
        t2 = TE0[(s2 >> 24) & 0xFF] ^ TE1[(s3 >> 16) & 0xFF] ^ TE2[(s0 >> 8) & 0xFF] ^ TE3[s1 & 0xFF] ^ w[k + 2]
        t3 = TE0[(s3 >> 24) & 0xFF] ^ TE1[(s0 >> 16) & 0xFF] ^ TE2[(s1 >> 8) & 0xFF] ^ TE3[s2 & 0xFF] ^ w[k + 3]
        s0, s1, s2, s3 = t0, t1, t2, t3
        k += 4
    out = (
        ((SBOX[(s0 >> 24) & 0xFF] << 24) | (SBOX[(s1 >> 16) & 0xFF] << 16) | (SBOX[(s2 >> 8) & 0xFF] << 8) | SBOX[s3 & 0xFF]) ^ w[k],
        ((SBOX[(s1 >> 24) & 0xFF] << 24) | (SBOX[(s2 >> 16) & 0xFF] << 16) | (SBOX[(s3 >> 8) & 0xFF] << 8) | SBOX[s0 & 0xFF]) ^ w[k + 1],
        ((SBOX[(s2 >> 24) & 0xFF] << 24) | (SBOX[(s3 >> 16) & 0xFF] << 16) | (SBOX[(s0 >> 8) & 0xFF] << 8) | SBOX[s1 & 0xFF]) ^ w[k + 2],
        ((SBOX[(s3 >> 24) & 0xFF] << 24) | (SBOX[(s0 >> 16) & 0xFF] << 16) | (SBOX[(s1 >> 8) & 0xFF] << 8) | SBOX[s2 & 0xFF]) ^ w[k + 3],
    )
    return struct.pack(">4I", *out)


def _gf_mul(x: int, y: int) -> int:
    z = 0
    v = y
    for i in range(128):
        if (x >> (127 - i)) & 1:
            z ^= v
        if v & 1:
            v = (v >> 1) ^ 0xE1000000000000000000000000000000
        else:
            v >>= 1
    return z


def _ghash_table(h: int) -> List[List[int]]:
    table: List[List[int]] = []
    for i in range(32):
        row = []
        shift = 124 - 4 * i
        for nib in range(16):
            row.append(_gf_mul(nib << shift, h))
        table.append(row)
    return table


def _mul_h(table: List[List[int]], x: int) -> int:
    z = 0
    for i in range(32):
        z ^= table[i][(x >> (124 - 4 * i)) & 0xF]
    return z


def _pad16(data: bytes) -> bytes:
    return data + b"\x00" * ((16 - len(data) % 16) % 16)


class AESGCM:
    """AES-256-GCM, using cryptography if available, else pure Python."""

    def __init__(self, key: bytes):
        if len(key) != 32:
            raise ValueError("AES-256 requires a 32-byte key")
        self.key = key
        self._crypto = None
        try:
            from cryptography.hazmat.primitives.ciphers.aead import AESGCM as _C  # type: ignore
            self._crypto = _C(key)
        except Exception:
            self._crypto = None
        if self._crypto is None:
            self._w, self._nr = _expand_key(key)
            h = int.from_bytes(self._enc_block(b"\x00" * 16), "big")
            self._h = h
            self._tab = _ghash_table(h)

    def _enc_block(self, block: bytes) -> bytes:
        return _encrypt_block(self._w, self._nr, block)

    def _ghash(self, aad: bytes, ct: bytes) -> int:
        data = _pad16(aad) + _pad16(ct) + struct.pack(">QQ", len(aad) * 8, len(ct) * 8)
        y = 0
        for off in range(0, len(data), 16):
            y = _mul_h(self._tab, y ^ int.from_bytes(data[off:off + 16], "big"))
        return y

    def encrypt(self, nonce: bytes, plaintext: bytes, aad: bytes) -> bytes:
        if len(nonce) != 12:
            raise ValueError("GCM nonce must be 12 bytes")
        if self._crypto is not None:
            return self._crypto.encrypt(nonce, plaintext, aad)
        j0 = nonce + b"\x00\x00\x00\x01"
        ctr = int.from_bytes(j0, "big")
        out = bytearray()
        for off in range(0, len(plaintext), 16):
            # GCM increments only the low 32 bits; the 12-byte nonce is fixed.
            ctr = (ctr & ~0xFFFFFFFF) | ((ctr + 1) & 0xFFFFFFFF)
            ks = self._enc_block(ctr.to_bytes(16, "big"))
            chunk = plaintext[off:off + 16]
            out.extend(a ^ b for a, b in zip(chunk, ks))
        ct = bytes(out)
        s = self._ghash(aad, ct)
        tag = bytes(a ^ b for a, b in zip(self._enc_block(j0), s.to_bytes(16, "big")))
        return ct + tag

    def decrypt(self, nonce: bytes, data: bytes, aad: bytes) -> bytes:
        if len(nonce) != 12 or len(data) < 16:
            raise ValueError("bad GCM input")
        if self._crypto is not None:
            return self._crypto.decrypt(nonce, data, aad)
        ct, tag = data[:-16], data[-16:]
        j0 = nonce + b"\x00\x00\x00\x01"
        s = self._ghash(aad, ct)
        want = bytes(a ^ b for a, b in zip(self._enc_block(j0), s.to_bytes(16, "big")))
        if not constant_time_eq(tag, want):
            raise ValueError("GCM tag mismatch")
        ctr = int.from_bytes(j0, "big")
        out = bytearray()
        for off in range(0, len(ct), 16):
            ctr = (ctr & ~0xFFFFFFFF) | ((ctr + 1) & 0xFFFFFFFF)
            ks = self._enc_block(ctr.to_bytes(16, "big"))
            chunk = ct[off:off + 16]
            out.extend(a ^ b for a, b in zip(chunk, ks))
        return bytes(out)


class SecureChannel:
    """Matches SecureChannel.java: T_ENC = [dir:4][counter:8] || AES-GCM(type||payload)."""

    AAD = b"vncguard-frame-v1"

    def __init__(self, key: bytes, client: bool = False):
        self._aes = AESGCM(key)
        self.tx_dir = 1 if client else 2
        self.rx_dir = 2 if client else 1
        self.tx = 0
        self.rx = 0
        self._tx_lock = threading.Lock()
        self._rx_lock = threading.Lock()

    @staticmethod
    def _nonce(direction: int, counter: int) -> bytes:
        return struct.pack(">I", direction) + struct.pack(">Q", counter)

    def seal(self, ftype: int, payload: bytes) -> Tuple[int, bytes]:
        plain = bytes([ftype & 0xFF]) + (payload or b"")
        with self._tx_lock:
            nonce = self._nonce(self.tx_dir, self.tx)
            self.tx += 1
        return T_ENC, nonce + self._aes.encrypt(nonce, plain, self.AAD)

    def open(self, ftype: int, payload: bytes) -> Tuple[int, bytes]:
        if ftype != T_ENC:
            return ftype, payload
        if len(payload) < 28:
            raise ValueError("short encrypted frame")
        nonce, ct = payload[:12], payload[12:]
        with self._rx_lock:
            want = self._nonce(self.rx_dir, self.rx)
            if not constant_time_eq(nonce, want):
                raise ValueError("encrypted frame out of order")
            self.rx += 1
        plain = self._aes.decrypt(nonce, ct, self.AAD)
        if not plain:
            raise ValueError("empty plaintext")
        return plain[0], plain[1:]


# --------------------------------------------------------------------------
# WebSocket / raw TCP framing
# --------------------------------------------------------------------------
WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"


class WebSocket:
    """Small RFC 6455 server endpoint. Client frames must be masked."""

    def __init__(self, sock: socket.socket, rfile=None, is_tls: bool = False):
        self.sock = sock
        # rfile is kept only for signature compatibility; reads go straight
        # to the socket. Python 3.14's buffered socket reader refuses further
        # reads after any timeout ("cannot read from timed out object"), and
        # this reader deliberately polls with a short timeout.
        self.rfile = rfile
        self.is_tls = is_tls
        self._send_lock = threading.Lock()
        self.closed = False

    def _read_exact(self, n: int, deadline: Optional[float] = None) -> bytes:
        data = bytearray()
        while len(data) < n:
            if deadline is not None and time.time() > deadline:
                raise socket.timeout("frame read deadline")
            chunk = self.sock.recv(n - len(data))
            if not chunk:
                raise EOFError("peer closed")
            data.extend(chunk)
        return bytes(data)

    def recv(self, timeout: Optional[float] = None) -> Optional[Tuple[int, bytes]]:
        """Return (opcode, payload), or None if no frame starts in timeout.

        The timeout only applies while waiting for the first byte of a frame.
        Once a frame has started, a slow link (a 256 KiB chunk over a tunnel)
        may pause for seconds between TCP segments; dropping it would kill a
        healthy transfer. A 30 s per-read stall plus a 120 s whole-frame
        deadline still bounds a dead peer.
        """
        old = self.sock.gettimeout()
        if timeout is not None:
            self.sock.settimeout(timeout)
        try:
            try:
                first = self._read_exact(1)
            except socket.timeout:
                return None
            deadline = time.time() + 120.0
            if timeout is not None:
                self.sock.settimeout(30.0)
            frag_op: Optional[int] = None
            frag = bytearray()
            while True:
                if frag_op is None:
                    b0 = first[0]
                else:
                    b0 = self._read_exact(1, deadline)[0]
                b1 = self._read_exact(1, deadline)[0]
                fin = bool(b0 & 0x80)
                opcode = b0 & 0x0F
                masked = bool(b1 & 0x80)
                ln = b1 & 0x7F
                if ln == 126:
                    ln = struct.unpack(">H", self._read_exact(2, deadline))[0]
                elif ln == 127:
                    ln = struct.unpack(">Q", self._read_exact(8, deadline))[0]
                if ln > MAX_FRAME:
                    raise ValueError("WebSocket frame too large")
                mask = self._read_exact(4, deadline) if masked else b""
                payload = self._read_exact(ln, deadline)
                if masked:
                    payload = bytes(payload[i] ^ mask[i & 3] for i in range(len(payload)))
                if opcode == 0x8:
                    # Do not answer here: AgentConn.close() sends one close
                    # frame and then closes the socket, atomically under the
                    # send lock. Writing from both places could race with the
                    # peer's descriptor being reused.
                    raise EOFError("WebSocket closed by peer")
                if opcode == 0x9:
                    try:
                        self.send(0xA, payload)
                    except Exception:
                        pass
                    continue
                if opcode == 0xA:
                    continue
                if opcode in (0x1, 0x2):
                    if fin:
                        return opcode, payload
                    frag_op = opcode
                    frag = bytearray(payload)
                    continue
                if opcode == 0x0:
                    if frag_op is None:
                        raise ValueError("unexpected continuation")
                    frag.extend(payload)
                    if len(frag) > MAX_FRAME:
                        raise ValueError("fragmented message too large")
                    if fin:
                        return frag_op, bytes(frag)
                    continue
                raise ValueError("unknown WebSocket opcode %d (b0=0x%02x b1=0x%02x)"
                                 % (opcode, b0, b1))
        except socket.timeout:
            # A partial frame was already consumed; the stream is desynced.
            self.closed = True
            raise EOFError("WebSocket frame timed out")
        except (EOFError, OSError, ssl.SSLError):
            self.closed = True
            raise
        finally:
            if timeout is not None:
                try:
                    self.sock.settimeout(old)
                except Exception:
                    pass

    def send(self, opcode: int, payload: bytes) -> None:
        # Check `closed` under the same lock close() takes. Otherwise a send
        # that passed the check can write after the socket was closed, and on
        # TLS the SSL layer may then write a record to a reused descriptor
        # (seen as a stray TLS record on an unrelated connection).
        with self._send_lock:
            if self.closed:
                raise OSError("closed")
            self._send_locked(opcode, payload)

    def _send_locked(self, opcode: int, payload: bytes) -> None:
        ln = len(payload)
        if ln > MAX_FRAME:
            raise ValueError("WebSocket frame too large")
        header = bytearray()
        header.append(0x80 | (opcode & 0x0F))
        if ln < 126:
            header.append(ln)
        elif ln <= 0xFFFF:
            header.append(126)
            header.extend(struct.pack(">H", ln))
        else:
            header.append(127)
            header.extend(struct.pack(">Q", ln))
        self.sock.sendall(bytes(header) + payload)

    def send_text(self, text: str) -> None:
        self.send(0x1, text.encode("utf-8"))

    def send_json(self, obj: Any) -> None:
        self.send_text(json.dumps(obj, separators=(",", ":"), ensure_ascii=False))

    def close(self) -> None:
        # Serialize with send(): the close frame, the closed flag and the
        # socket teardown must be one step, or a concurrent send can touch a
        # descriptor the OS has already reused.
        with self._send_lock:
            if self.closed:
                return
            try:
                self._send_locked(0x8, b"")
            except Exception:
                pass
            self.closed = True
            try:
                self.sock.close()
            except Exception:
                pass


class AgentTransport:
    """WS binary messages carry [type][payload]; TCP carries [len:4][type][payload]."""

    def __init__(self, ws: Optional[WebSocket] = None, tcp: Optional[socket.socket] = None,
                 is_tls: bool = False):
        self.ws = ws
        self.tcp = tcp
        self.is_tls = is_tls
        self._lock = threading.Lock()

    def recv(self, timeout: Optional[float] = None) -> Optional[Tuple[int, bytes]]:
        if self.ws is not None:
            msg = self.ws.recv(timeout)
            if msg is None:
                return None
            opcode, data = msg
            if opcode == 0x1:
                return T_JSON, data
            if not data:
                raise ValueError("empty binary WebSocket message")
            return data[0], data[1:]
        if self.tcp is not None:
            old = self.tcp.gettimeout()
            if timeout is not None:
                self.tcp.settimeout(timeout)
            try:
                try:
                    head = self._read_exact_tcp(4)
                except socket.timeout:
                    return None
                ln = struct.unpack(">I", head)[0]
                if ln < 1 or ln > MAX_FRAME:
                    raise ValueError("bad TCP frame length")
                try:
                    body = self._read_exact_tcp(ln)
                except socket.timeout:
                    # A partial frame was consumed; the stream is desynced.
                    raise EOFError("TCP frame timed out")
                return body[0], body[1:]
            finally:
                if timeout is not None:
                    try:
                        self.tcp.settimeout(old)
                    except Exception:
                        pass
        raise ValueError("no transport")

    def _read_exact_tcp(self, n: int) -> bytes:
        data = bytearray()
        while len(data) < n:
            chunk = self.tcp.recv(n - len(data))
            if not chunk:
                raise EOFError("peer closed")
            data.extend(chunk)
        return bytes(data)

    def send(self, ftype: int, payload: bytes) -> None:
        payload = payload or b""
        if self.ws is not None:
            self.ws.send(0x2, bytes([ftype & 0xFF]) + payload)
            return
        if self.tcp is not None:
            ln = 1 + len(payload)
            if ln > MAX_FRAME:
                raise ValueError("frame too large")
            with self._lock:
                self.tcp.sendall(struct.pack(">I", ln) + bytes([ftype & 0xFF]) + payload)
            return
        raise ValueError("no transport")

    def close(self) -> None:
        if self.ws is not None:
            self.ws.close()
        if self.tcp is not None:
            try:
                self.tcp.close()
            except Exception:
                pass


# --------------------------------------------------------------------------
# Pending requests / transfers
# --------------------------------------------------------------------------
class RemoteError(Exception):
    pass


class Pending:
    def __init__(self, name: str):
        self.name = name
        self.event = threading.Event()
        self.response: Optional[Dict[str, Any]] = None
        self.error: Optional[str] = None
        self.stream_cb: Optional[Callable[[str], None]] = None

    def resolve(self, obj: Dict[str, Any]) -> None:
        self.response = obj
        if not obj.get("ok", True):
            error = obj.get("error")
            data = obj.get("data")
            if not error and isinstance(data, dict):
                error = data.get("error")
            self.error = str(error or "command failed")
        self.event.set()

    def fail(self, error: str) -> None:
        self.error = error
        self.event.set()

    def wait(self, timeout: float) -> Dict[str, Any]:
        if not self.event.wait(timeout):
            raise TimeoutError("timed out waiting for %s" % self.name)
        if self.error:
            raise RemoteError(self.error)
        return self.response or {}


class DownloadState:
    def __init__(self, path: Path, start: int):
        self.path = path
        self.start = start
        self.size = 0
        self.received = start
        self.file = None
        self.done = threading.Event()
        self.error: Optional[str] = None
        self.lock = threading.Lock()
        self._open(start)

    def _open(self, start: int) -> None:
        self.path.parent.mkdir(parents=True, exist_ok=True)
        mode = "r+b" if self.path.exists() else "w+b"
        self.file = open(self.path, mode)
        if start == 0:
            self.file.truncate(0)
        self.file.seek(start)
        self.received = start

    def write(self, offset: int, data: bytes) -> None:
        with self.lock:
            if self.file is None:
                return
            self.file.seek(offset)
            self.file.write(data)
            self.file.flush()
            self.received = max(self.received, offset + len(data))

    def finish(self, size: int) -> None:
        with self.lock:
            if self.file is not None:
                self.file.flush()
                os.fsync(self.file.fileno())
                self.file.close()
                self.file = None
            if self.error is None and self.received != size:
                self.error = "download incomplete: %d of %d bytes" % (self.received, size)
            self.size = size
        self.done.set()

    def fail(self, error: str) -> None:
        with self.lock:
            self.error = error
            if self.file is not None:
                try:
                    self.file.close()
                except Exception:
                    pass
                self.file = None
        self.done.set()

    def wait(self, timeout: float) -> None:
        if not self.done.wait(timeout):
            raise TimeoutError("download timed out")
        if self.error:
            raise RemoteError(self.error)


class UploadState:
    def __init__(self):
        self.acked = 0
        self.cond = threading.Condition()

    def ack(self, offset: int) -> None:
        with self.cond:
            self.acked = max(self.acked, offset)
            self.cond.notify_all()

    def wait_for(self, target: int, timeout: float) -> None:
        end = time.time() + timeout
        with self.cond:
            while self.acked < target:
                left = end - time.time()
                if left <= 0:
                    raise TimeoutError("upload ack timed out")
                self.cond.wait(min(left, 1.0))


# --------------------------------------------------------------------------
# One connected Android agent
# --------------------------------------------------------------------------
class AgentConn:
    def __init__(self, controller: "Controller", transport: AgentTransport):
        self.controller = controller
        self.transport = transport
        self.id = ""
        self.session = ""
        self.device: Dict[str, Any] = {}
        self.channel: Optional[SecureChannel] = None
        self.closed = False
        self.connected_at = time.time()
        self.last_recv = time.time()
        self.last_ping = 0.0
        self.rtt = -1
        self.server_name = "vnc_controll"
        self._send_lock = threading.Lock()
        self._pending: Dict[str, Pending] = {}
        self._pending_lock = threading.Lock()
        self._downloads: Dict[str, DownloadState] = {}
        self._uploads: Dict[str, UploadState] = {}
        self._screen_cb: Optional[Callable[["AgentConn", int, int, int, int, bytes], None]] = None
        self._event_cb: Optional[Callable[["AgentConn", str, Any], None]] = None
        self._audio_cb: Optional[Callable[["AgentConn", int, int, int, bytes], None]] = None

    # --------------------------------------------------------------- handshake
    def run(self) -> None:
        try:
            self._handshake()
            self._read_loop()
        except Exception as e:
            if not self.closed:
                log("agent %s disconnected: %s" % (self.id or "?", e), "WARN")
                vlog(traceback.format_exc())
        finally:
            self.close()
            self.controller.remove_agent(self)

    def _handshake(self) -> None:
        nonce = secrets.token_bytes(32)
        self._send_json({"t": "auth", "nonce": b64e(nonce)})
        msg = self.transport.recv(20.0)
        if msg is None:
            raise TimeoutError("no hello")
        ftype, payload = msg
        try:
            hello = json.loads(payload.decode("utf-8"))
        except Exception:
            raise ValueError("bad hello JSON")
        if hello.get("t") != "hello":
            raise ValueError("expected hello")
        try:
            proof = bytes.fromhex(hello.get("proof", ""))
        except Exception:
            raise ValueError("bad proof")
        want = hmac_sha256(self.controller.auth_key, nonce)
        if not constant_time_eq(proof, want):
            self._send_json({"t": "error", "error": "authentication failed"})
            raise PermissionError("authentication failed")
        try:
            client_nonce = b64d(hello.get("client_nonce", ""))
        except Exception:
            raise ValueError("bad client nonce")
        if len(client_nonce) < 16:
            raise ValueError("short client nonce")
        device = hello.get("device")
        self.device = device if isinstance(device, dict) else {}
        self.id = str(hello.get("instance") or self.device.get("instance") or uuid.uuid4())[:128]
        self.session = secrets.token_hex(8)
        server_nonce = secrets.token_bytes(32)
        secure = not self.transport.is_tls
        ack = {
            "t": "hello_ack",
            "v": PROTO,
            "session": self.session,
            "server": self.server_name,
            "secure": secure,
        }
        if secure:
            ack["server_nonce"] = b64e(server_nonce)
        # Register before the ack: the device treats hello_ack as "connected",
        # so a command sent immediately after it must find this agent.
        self.controller.add_agent(self)
        self._send_json(ack)
        if secure:
            key = hkdf(self.controller.auth_key, client_nonce + server_nonce, SESSION_INFO, 32)
            self.channel = SecureChannel(key, client=False)
        self.connected_at = time.time()
        self.last_recv = time.time()

    # --------------------------------------------------------------- read loop
    def _read_loop(self) -> None:
        while not self.closed:
            try:
                msg = self.transport.recv(1.0)
            except socket.timeout:
                msg = None
            except (EOFError, OSError, ssl.SSLError) as e:
                vlog("agent %s: recv ended (%s: %s)" % (self.id or "?", type(e).__name__, e))
                break
            now = time.time()
            # Ping even while a bulk transfer is streaming in. The agent's
            # read timeout is 45 s, and during a long download the controller
            # sends nothing else until the last chunk, so a ping only in the
            # idle branch would let the agent drop a healthy transfer.
            if now - self.last_ping > 20:
                self.last_ping = now
                try:
                    self._send_json({"t": "ping", "ts": int(now * 1000)})
                except Exception:
                    break
            if msg is None:
                if now - self.last_recv > 75:
                    raise TimeoutError("heartbeat timeout")
                continue
            self.last_recv = now
            ftype, payload = msg
            if self.channel is not None:
                # After the encrypted handshake every frame must be T_ENC.
                # Accepting plaintext here would let an active attacker on an
                # HTTP/TCP path inject commands after authentication.
                if ftype != T_ENC:
                    log("agent %s: plaintext frame on a secure link; closing" % self.id, "WARN")
                    break
                try:
                    ftype, payload = self.channel.open(ftype, payload)
                except Exception as e:
                    log("agent %s: encrypted frame rejected (%s); closing" % (self.id, e), "WARN")
                    break
            try:
                if ftype == T_JSON:
                    self._handle_json(payload)
                elif ftype == T_SCREEN:
                    self._handle_screen(payload)
                elif ftype == T_AUDIO:
                    self._handle_audio(payload)
                elif ftype == T_FILE_DOWN:
                    self._handle_file_down(payload)
                elif ftype == T_PING:
                    self.transport.send(T_PONG, b"")
                elif ftype == T_PONG:
                    pass
            except Exception as e:
                log("agent %s frame error: %s" % (self.id, e), "WARN")
                vlog(traceback.format_exc())

    def _handle_json(self, payload: bytes) -> None:
        try:
            obj = json.loads(payload.decode("utf-8"))
        except Exception:
            return
        if not isinstance(obj, dict):
            return
        t = obj.get("t")
        if t == "ping":
            self._send_json({"t": "pong", "ts": obj.get("ts", int(time.time() * 1000))})
            return
        if t == "pong":
            ts = int(obj.get("ts", 0) or 0)
            if ts > 0:
                self.rtt = max(0, int(time.time() * 1000) - ts)
            return
        if t == "bye":
            self.close()
            return
        if "event" in obj:
            event = str(obj.get("event"))
            data = obj.get("data")
            if self._event_cb is not None:
                try:
                    self._event_cb(self, event, data)
                except Exception:
                    pass
        rid = obj.get("id")
        if rid is not None:
            with self._pending_lock:
                pending = self._pending.get(str(rid))
            if pending is not None:
                if obj.get("stream") is not None:
                    # Streaming output is delivered through the callback, not
                    # through the pending future.
                    if pending.stream_cb is not None:
                        try:
                            pending.stream_cb(str(obj.get("data", "")))
                        except Exception:
                            pass
                elif obj.get("done") or not obj.get("stream"):
                    with self._pending_lock:
                        self._pending.pop(str(rid), None)
                    pending.resolve(obj)
        if t == "ack":
            kind = obj.get("kind")
            tid = str(obj.get("tid", ""))
            if kind == "up":
                up = self._uploads.get(tid)
                if up is not None:
                    try:
                        up.ack(int(obj.get("offset", 0)))
                    except Exception:
                        pass
        elif t in ("file_done", "file_error"):
            tid = str(obj.get("tid", ""))
            dl = self._downloads.get(tid)
            if dl is not None:
                if t == "file_done":
                    dl.finish(int(obj.get("size", dl.received)))
                else:
                    dl.fail(str(obj.get("error") or "download failed"))

    def _handle_screen(self, payload: bytes) -> None:
        if len(payload) < 20:
            return
        seq, w, h, ts = struct.unpack(">IIIQ", payload[:20])
        jpeg = payload[20:]
        if self._screen_cb is not None:
            try:
                self._screen_cb(self, seq, w, h, ts, jpeg)
            except Exception:
                pass
        # Return the credit promptly; ScreenStreamer allows 2 in flight.
        try:
            self._send_json({"cmd": "screen_ack", "args": {"seq": seq}})
        except Exception:
            pass

    def _handle_audio(self, payload: bytes) -> None:
        """Live microphone PCM -> every browser watching this device."""
        if len(payload) < 5:
            return
        rate, channels, bits = struct.unpack(">HBB", payload[:4])
        if self._audio_cb is not None:
            try:
                self._audio_cb(self, rate, channels, bits, payload[4:])
            except Exception:
                pass

    def _handle_file_down(self, payload: bytes) -> None:
        if len(payload) < 10:
            return
        tl = payload[0]
        if len(payload) < 1 + tl + 8:
            return
        tid = payload[1:1 + tl].decode("utf-8", "replace")
        offset = struct.unpack(">Q", payload[1 + tl:1 + tl + 8])[0]
        data = payload[1 + tl + 8:]
        dl = self._downloads.get(tid)
        if dl is None:
            return
        try:
            dl.write(offset, data)
            self._send_json({
                "t": "ack", "kind": "down", "tid": tid,
                "offset": offset + len(data),
            })
        except Exception as e:
            dl.fail(str(e))

    # --------------------------------------------------------------- sending
    def _send_json(self, obj: Dict[str, Any]) -> None:
        self._send_frame(T_JSON, json.dumps(obj, separators=(",", ":"), ensure_ascii=False).encode("utf-8"))

    def _send_frame(self, ftype: int, payload: bytes) -> None:
        if self.closed:
            raise OSError("agent closed")
        with self._send_lock:
            if self.channel is not None:
                ftype, payload = self.channel.seal(ftype, payload)
            self.transport.send(ftype, payload)

    def request(self, cmd: str, args: Optional[Dict[str, Any]] = None, timeout: float = 60.0,
                on_stream: Optional[Callable[[str], None]] = None) -> Dict[str, Any]:
        rid = "c" + uuid.uuid4().hex[:14]
        return self.request_with_id(rid, cmd, args, timeout, on_stream)

    def request_with_id(self, rid: str, cmd: str, args: Optional[Dict[str, Any]] = None,
                        timeout: float = 60.0,
                        on_stream: Optional[Callable[[str], None]] = None) -> Dict[str, Any]:
        pending = Pending(cmd)
        pending.stream_cb = on_stream
        with self._pending_lock:
            self._pending[rid] = pending
        try:
            self._send_json({"id": rid, "cmd": cmd, "args": args or {}})
        except Exception:
            with self._pending_lock:
                self._pending.pop(rid, None)
            raise
        end = time.time() + timeout
        while True:
            left = max(0.0, end - time.time())
            if not pending.event.wait(min(left, 0.5)):
                if time.time() >= end:
                    with self._pending_lock:
                        self._pending.pop(rid, None)
                    raise TimeoutError("timed out waiting for %s" % cmd)
                continue
            break
        if pending.error:
            err = RemoteError(pending.error)
            err.data = (pending.response or {}).get("data") or {}
            raise err
        obj = pending.response or {}
        return obj.get("data") or {}

    # --------------------------------------------------------------- screen
    def set_screen_callback(self, cb: Optional[Callable[["AgentConn", int, int, int, int, bytes], None]]) -> None:
        self._screen_cb = cb

    def set_event_callback(self, cb: Optional[Callable[["AgentConn", str, Any], None]]) -> None:
        self._event_cb = cb

    def set_audio_callback(self, cb: Optional[Callable[["AgentConn", int, int, int, bytes], None]]) -> None:
        self._audio_cb = cb

    def start_screen(self, args: Optional[Dict[str, Any]] = None) -> Dict[str, Any]:
        return self.request("screen_start", args or {}, timeout=30)

    def stop_screen(self) -> Dict[str, Any]:
        return self.request("screen_stop", {}, timeout=15)

    # --------------------------------------------------------------- files
    def download(self, remote: str, local: Path, timeout: float = 900.0,
                 progress: Optional[Callable[[int, int], None]] = None) -> Dict[str, Any]:
        local = Path(local)
        start = local.stat().st_size if local.exists() else 0
        tid = "d" + uuid.uuid4().hex[:14]
        state = DownloadState(local, start)
        self._downloads[tid] = state
        try:
            data = self.request_with_id(
                tid, "file_get",
                {"path": remote, "offset": start}, timeout=30,
            )
            # Fast-path commands are wrapped by CommandDispatcher with
            # ok:true even when the transfer itself reports an error.
            if data.get("ok") is False or data.get("error"):
                raise RemoteError(str(data.get("error") or "download rejected"))
            size = int(data.get("size", 0))
            start2 = int(data.get("offset", start))
            if start2 != start:
                state._open(start2)
            state.size = size
            if progress:
                progress(state.received, size)
            # The app sends chunks asynchronously after the response.
            end = time.time() + timeout
            while not state.done.wait(0.5):
                if progress:
                    progress(state.received, size)
                if time.time() > end:
                    raise TimeoutError("download timed out")
            if state.error:
                raise RemoteError(state.error)
            return {"path": str(local), "size": size}
        finally:
            self._downloads.pop(tid, None)

    def upload(self, local: Path, remote: str, timeout: float = 900.0,
               progress: Optional[Callable[[int, int], None]] = None) -> Dict[str, Any]:
        local = Path(local)
        size = local.stat().st_size
        sha = _file_sha256(local)
        tid = "u" + uuid.uuid4().hex[:14]
        state = UploadState()
        self._uploads[tid] = state
        try:
            data = self.request_with_id(
                tid, "file_put",
                {"tid": tid, "path": remote, "size": size, "offset": 0, "sha256": sha},
                timeout=30,
            )
            if data.get("ok") is False or data.get("error"):
                raise RemoteError(str(data.get("error") or "upload rejected"))
            start = max(0, min(size, int(data.get("offset", 0))))
            state.acked = start
            sent = start
            with open(local, "rb") as f:
                f.seek(start)
                while sent < size:
                    while sent - state.acked >= WINDOW * CHUNK:
                        state.wait_for(sent - (WINDOW - 1) * CHUNK, timeout)
                    chunk = f.read(min(CHUNK, size - sent))
                    if not chunk:
                        break
                    payload = bytes([len(tid)]) + tid.encode("utf-8") + struct.pack(">Q", sent) + chunk
                    self._send_frame(T_FILE_UP, payload)
                    sent += len(chunk)
                    if progress:
                        progress(sent, size)
            state.wait_for(size, timeout)
            data = self.request("file_end", {"tid": tid, "sha256": sha}, timeout=60)
            if data.get("ok") is False or data.get("error"):
                raise RemoteError(str(data.get("error") or "upload failed"))
            return {"path": data.get("path", remote), "size": int(data.get("size", size)),
                    "sha256": data.get("sha256", sha)}
        finally:
            self._uploads.pop(tid, None)

    # --------------------------------------------------------------- close
    def close(self) -> None:
        if self.closed:
            return
        self.closed = True
        try:
            self.transport.close()
        except Exception:
            pass
        with self._pending_lock:
            pending = list(self._pending.values())
            self._pending.clear()
        for p in pending:
            p.fail("connection closed")
        for dl in list(self._downloads.values()):
            dl.fail("connection closed")
        self._downloads.clear()
        self._uploads.clear()

    def status(self) -> Dict[str, Any]:
        return {
            "id": self.id,
            "session": self.session,
            "name": self.device.get("name") or self.device.get("model") or "Android",
            "model": self.device.get("model", ""),
            "manufacturer": self.device.get("manufacturer", ""),
            "android": self.device.get("android", ""),
            "sdk": self.device.get("sdk", 0),
            "ips": self.device.get("ips", []),
            "root": bool(self.device.get("root")),
            "connected_at": self.connected_at,
            "rtt": self.rtt,
            "transport": "https" if self.transport.is_tls else ("http" if self.transport.ws is not None else "tcp"),
            "secure": self.channel is not None,
            "server": self.server_name,
        }


def _file_sha256(path: Path) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as f:
        while True:
            chunk = f.read(1024 * 1024)
            if not chunk:
                break
            h.update(chunk)
    return h.hexdigest()

# --------------------------------------------------------------------------
# Controller: connected agents, browser clients, transfers
# --------------------------------------------------------------------------
class Controller:
    def __init__(self, auth_key: bytes, data_dir: Path):
        self.auth_key = auth_key
        self.data_dir = Path(data_dir)
        self.downloads_dir = self.data_dir / "downloads"
        self.uploads_dir = self.data_dir / "uploads"
        self.downloads_dir.mkdir(parents=True, exist_ok=True)
        self.uploads_dir.mkdir(parents=True, exist_ok=True)
        self.agents: Dict[str, AgentConn] = {}
        self.agents_lock = threading.RLock()
        self.ui_clients: List["UIClient"] = []
        self.ui_lock = threading.RLock()
        self.last_screen: Dict[str, Tuple[int, int, int, float, bytes]] = {}
        self.last_audio: Dict[str, Tuple[float, int]] = {}
        # Which capture modes each phone is running, so a browser that
        # reloads (or a second tab) gets the same view-only/control state.
        self.last_mode: Dict[str, Dict[str, Any]] = {}
        self.mode_lock = threading.Lock()
        self.stop_event = threading.Event()
        # Terminal mode (vnc> shell with no command): print live shell output.
        self.term_device: Optional[str] = None
        self.term_lock = threading.Lock()

    # ------------------------------------------------------------- agents
    def add_agent(self, agent: AgentConn) -> None:
        with self.agents_lock:
            old = self.agents.get(agent.id)
            self.agents[agent.id] = agent
        agent.set_screen_callback(self.on_screen)
        agent.set_event_callback(self.on_event)
        agent.set_audio_callback(self.on_audio)
        if old is not None and old is not agent:
            try:
                old.close()
            except Exception:
                pass
        log("device connected: %s (%s, %s)" % (
            agent.device.get("name") or agent.device.get("model") or agent.id,
            agent.id, "HTTPS" if agent.transport.is_tls else ("HTTP" if agent.transport.ws else "TCP")))
        self.broadcast_devices()

    def remove_agent(self, agent: AgentConn) -> None:
        removed = False
        with self.agents_lock:
            if self.agents.get(agent.id) is agent:
                del self.agents[agent.id]
                removed = True
        if removed:
            log("device disconnected: %s" % agent.id, "WARN")
            with self.mode_lock:
                self.last_mode.pop(agent.id, None)
            with self.term_lock:
                if self.term_device == agent.id:
                    self.term_device = None
            # The shell died with the link: tell the browser so it does not
            # keep a dead terminal that only errors on the next keystroke.
            gone = {"type": "event", "device": agent.id, "event": "shell_state",
                    "data": {"session": "", "on": False, "gone": True}}
            for ui in self.ui_snapshot():
                if ui.selected == agent.id:
                    ui.send(gone)
            self.broadcast_devices()

    def get_agent(self, device_id: str) -> Optional[AgentConn]:
        with self.agents_lock:
            return self.agents.get(device_id)

    def devices_payload(self) -> List[Dict[str, Any]]:
        now = time.time()
        with self.agents_lock:
            out = []
            for a in self.agents.values():
                st = a.status()
                frame = self.last_screen.get(a.id)
                if frame is not None:
                    w, h, seq, ts, _jpeg = frame
                    st["screen"] = {"w": w, "h": h, "seq": seq,
                                    "age_ms": int((now - ts) * 1000)}
                audio = self.last_audio.get(a.id)
                if audio is not None:
                    st["audio"] = {"age_ms": int((now - audio[0]) * 1000),
                                   "bytes": audio[1]}
                out.append(st)
            return out

    def broadcast_devices(self) -> None:
        payload = {"type": "devices", "devices": self.devices_payload()}
        for ui in self.ui_snapshot():
            ui.send(payload)

    # ------------------------------------------------------------- browser
    def add_ui(self, ui: "UIClient") -> None:
        with self.ui_lock:
            self.ui_clients.append(ui)

    def remove_ui(self, ui: "UIClient") -> None:
        with self.ui_lock:
            if ui in self.ui_clients:
                self.ui_clients.remove(ui)

    def ui_snapshot(self) -> List["UIClient"]:
        with self.ui_lock:
            return list(self.ui_clients)

    def broadcast(self, payload: Dict[str, Any], selected_only: Optional[str] = None) -> None:
        for ui in self.ui_snapshot():
            if selected_only is not None and ui.selected != selected_only:
                continue
            ui.send(payload)

    def on_screen(self, agent: AgentConn, seq: int, w: int, h: int, ts: int, jpeg: bytes) -> None:
        self.last_screen[agent.id] = (w, h, seq, time.time(), jpeg)
        targets = [u for u in self.ui_snapshot() if u.selected == agent.id]
        if not targets:
            return
        for ui in targets:
            ui.send_screen(seq, w, h, ts, jpeg)

    def on_event(self, agent: AgentConn, event: str, data: Any) -> None:
        if event in ("shell", "shell_state"):
            # Terminal traffic is large and private to the selected device:
            # never fan it out to every browser tab.
            payload = {"type": "event", "device": agent.id, "event": event, "data": data}
            for ui in self.ui_snapshot():
                if ui.selected == agent.id:
                    ui.send(payload)
            if self.term_device == agent.id:
                self._term_print(event, data)
            return
        self.broadcast({
            "type": "event", "device": agent.id, "event": event, "data": data,
        })
        if event not in ("notification", "notification_removed", "sms", "audio_state"):
            log("event %s from %s" % (event, agent.id))

    def _term_print(self, event: str, data: Any) -> None:
        if not isinstance(data, dict):
            return
        if event == "shell":
            text = data.get("text") or ""
            if text:
                try:
                    sys.stdout.write(text)
                    sys.stdout.flush()
                except Exception:
                    pass
        elif event == "shell_state":
            if data.get("on"):
                print("\n[shell session started]")
            else:
                print("\n[shell session ended (exit %s)]" % data.get("exit", "?"))

    def on_audio(self, agent: AgentConn, rate: int, channels: int, bits: int, pcm: bytes) -> None:
        self.last_audio[agent.id] = (time.time(), len(pcm))
        targets = [u for u in self.ui_snapshot() if u.selected == agent.id]
        for ui in targets:
            ui.send_audio(rate, channels, bits, pcm)

    # ------------------------------------------------------------- commands
    def set_mode(self, device: str, key: str, value: Any) -> None:
        """Remember what a phone is doing (screen / render / camera / mic / av)."""
        with self.mode_lock:
            modes = self.last_mode.setdefault(device, {})
            if value:
                modes[key] = value
            else:
                modes.pop(key, None)
            if not modes:
                self.last_mode.pop(device, None)

    def modes_payload(self, device: str) -> Dict[str, Any]:
        with self.mode_lock:
            return dict(self.last_mode.get(device) or {})

    def replay_modes(self, ui: "UIClient", device: str) -> None:
        """Re-send the phone's active modes so a fresh page knows the rules."""
        modes = self.modes_payload(device)
        if modes.get("screen"):
            ui.send({"type": "screen_state", "on": True})
        render = modes.get("render")
        if render:
            ui.send({"type": "render_state", "on": True, "mode": "screenshot",
                     "interval_ms": render.get("interval_ms", 1000),
                     "view_only": bool(render.get("view_only"))})
        camera = modes.get("camera")
        if camera:
            ui.send({"type": "render_state", "on": True, "mode": "camera",
                     "facing": camera.get("facing", ""),
                     "interval_ms": camera.get("interval_ms", 1000)})
        if modes.get("mic"):
            ui.send({"type": "audio_state", "on": True, "mode": "live"})
        av = modes.get("av")
        if av:
            ui.send({"type": "event", "device": device, "event": "av_state",
                     "data": {"on": True, "mode": "video", "facing": av.get("facing", ""),
                              "seconds": av.get("seconds", 0), "w": 0, "h": 0}})

    def run_ui_command(self, ui: "UIClient", name: str, args: Dict[str, Any]) -> None:
        agent = self.get_agent(ui.selected)
        if agent is None:
            ui.send_result(name, False, None, "select a device first")
            return
        args = args or {}
        if name in ("shell", "upex"):
            timeout = 900.0
        elif name in ("shell_open", "shell_input", "shell_signal", "shell_close", "shell_status"):
            timeout = 30.0
        elif name == "app_install":
            timeout = 300.0
        elif name == "mic_record":
            try:
                secs = float(args.get("seconds", 5) or 5)
            except (TypeError, ValueError):
                secs = 5.0
            timeout = secs + 120.0
        elif name in ("mic_video_start", "mic_video_record"):
            try:
                secs = float(args.get("seconds", 0) or 0)
            except (TypeError, ValueError):
                secs = 0.0
            timeout = (secs + 120.0) if secs > 0 else 90.0
        else:
            timeout = 120.0

        def on_stream(text: str) -> None:
            ui.send_stream(name, text)

        try:
            data = agent.request(name, args, timeout=timeout,
                                 on_stream=on_stream if name in ("shell", "upex") else None)
            # Recorded audio lives in the phone cache: copy it here, delete
            # it there, and hand the browser a /downloads/ URL.
            if isinstance(data, dict) and name == "mic_record" and data.get("path"):
                data = self._save_audio(agent, data)
            elif isinstance(data, dict) and name == "mic_video_record" and data.get("path"):
                # Keep the MP4 on the phone (it is the user's recording) and
                # put a copy in the controller downloads for playback.
                data = self._save_video(agent, data)
            elif isinstance(data, dict) and name == "mic_video_start" and data.get("path"):
                # A client may pass seconds > 0 here; the agent then records
                # an MP4 instead of streaming. Treat it like mic_video_record.
                data = self._save_video(agent, data)
            elif isinstance(data, dict) and name == "mic_video_start":
                audio = data.get("audio")
                if isinstance(audio, dict) and audio.get("path"):
                    data["audio"] = self._save_audio(agent, audio)
            ui.send_result(name, True, data)
            ok = not (isinstance(data, dict) and data.get("ok") is False)
            d = data if isinstance(data, dict) else {}
            if name == "screen_start":
                self.set_mode(agent.id, "camera", False)   # the agent stops it
                self.set_mode(agent.id, "screen", True)
                ui.send({"type": "screen_state", "on": True})
            elif name == "screen_stop":
                self.set_mode(agent.id, "screen", False)
                ui.send({"type": "screen_state", "on": False})
            elif name in ("render_start", "camera_render_start"):
                if name == "camera_render_start":
                    self.set_mode(agent.id, "render", False)   # the agent stops it
                else:
                    self.set_mode(agent.id, "camera", False)
                if ok:
                    self.set_mode(agent.id, "camera" if name == "camera_render_start" else "render",
                                  {"interval_ms": d.get("interval_ms", 1000),
                                   "facing": d.get("facing", ""),
                                   "view_only": bool(args.get("view_only"))})
                else:
                    self.set_mode(agent.id, "camera" if name == "camera_render_start" else "render", False)
                ui.send({"type": "render_state", "on": ok,
                         "mode": "camera" if name == "camera_render_start" else "screenshot",
                         "facing": d.get("facing", ""),
                         "interval_ms": d.get("interval_ms", 1000),
                         "view_only": bool(args.get("view_only"))})
            elif name in ("render_stop", "camera_render_stop", "mic_video_stop"):
                self.set_mode(agent.id, "camera" if name == "camera_render_stop" else "render", False)
                if name == "mic_video_stop":
                    self.set_mode(agent.id, "av", False)
                ui.send({"type": "render_state", "on": False,
                         "mode": "camera" if name != "render_stop" else "screenshot"})
                if name == "mic_video_stop":
                    ui.send({"type": "audio_state", "on": False})
            elif name == "mic_live_start":
                self.set_mode(agent.id, "mic", ok)
                ui.send({"type": "audio_state", "on": ok, "mode": "live"})
            elif name == "mic_video_start":
                # Live camera + mic (seconds == 0) is view only; the agent
                # stops any screen render / camera render first.
                recorded = bool(d.get("path"))
                if recorded:
                    self.set_mode(agent.id, "av", False)
                else:
                    self.set_mode(agent.id, "render", False)
                    self.set_mode(agent.id, "camera", False)
                    self.set_mode(agent.id, "av", {"facing": d.get("facing", ""),
                                                   "seconds": 0} if ok else False)
                ui.send({"type": "event", "device": agent.id, "event": "av_state",
                         "data": {"on": ok and not recorded, "mode": "video",
                                  "facing": d.get("facing", ""), "seconds": 0,
                                  "w": d.get("w", 0), "h": d.get("h", 0)}})
            elif name in ("mic_stop",):
                self.set_mode(agent.id, "mic", False)
                ui.send({"type": "audio_state", "on": False})
        except RemoteError as e:
            data = getattr(e, "data", None)
            ui.send_result(name, False, data, str(e))
            if name == "screen_start" and isinstance(data, dict) and data.get("needs_consent"):
                ui.send({"type": "event", "device": agent.id, "event": "needs_consent",
                         "data": {"kind": "screen"}})
            if name in ("render_start", "camera_render_start"):
                ui.send({"type": "render_state", "on": False})
            if name in ("mic_live_start",):
                ui.send({"type": "audio_state", "on": False})
        except Exception as e:
            ui.send_result(name, False, None, str(e))
            if name in ("render_start", "camera_render_start"):
                ui.send({"type": "render_state", "on": False})
            if name in ("mic_live_start",):
                ui.send({"type": "audio_state", "on": False})

    def term(self, agent: AgentConn, root: bool = False) -> None:
        """Interactive terminal on the device: a persistent `sh -i` session.

        The phone's shell keeps cwd, variables and environment between lines.
        A real tty (when the agent supports it) makes interactive programs,
        echo and job control work; Ctrl+C interrupts.  `:stop` terminates the
        running program, `:bg` moves it to the background, `exit` leaves.
        """
        try:
            size = shutil.get_terminal_size((100, 24))
            data = agent.request("shell_open", {
                "root": bool(root),
                "cols": max(40, size.columns), "rows": max(10, size.lines - 2),
            }, timeout=30)
        except Exception as e:
            print("shell:", e)
            return
        if not isinstance(data, dict) or not data.get("ok"):
            print("shell:", (data or {}).get("error") or "cannot open a shell")
            return
        pty = bool(data.get("pty"))
        history = data.get("history") or ""
        if history:
            sys.stdout.write(history)
            sys.stdout.flush()
        with self.term_lock:
            self.term_device = agent.id
        print("Interactive shell on %s (%s). Ctrl+C interrupts, :stop ends the"
              " running program, :bg backgrounds it, 'exit' leaves."
              % (data.get("cwd") or "device", "tty" if pty else "pipe"))
        try:
            while True:
                try:
                    line = input()
                except EOFError:
                    break
                except KeyboardInterrupt:
                    print()
                    try:
                        agent.request("shell_signal", {"signal": "INT"}, timeout=10)
                    except Exception:
                        pass
                    continue
                if line.strip() in ("exit", "quit"):
                    break
                if line.strip() == ":stop":
                    try:
                        r = agent.request("shell_signal", {"signal": "TERM"}, timeout=20)
                        print("[shell] %s" % ("stopped" if (r or {}).get("ok")
                                              else (r or {}).get("error") or "failed"))
                    except Exception as e:
                        print("[shell] %s" % e)
                    continue
                if line.strip() == ":bg":
                    try:
                        r = agent.request("shell_signal", {"signal": "BG"}, timeout=20)
                        print("[shell] %s" % ("in the background" if (r or {}).get("ok")
                                              else (r or {}).get("error") or "failed"))
                    except Exception as e:
                        print("[shell] %s" % e)
                    continue
                try:
                    r = agent.request("shell_input",
                                      {"data": line + ("\r" if pty else "\n")}, timeout=15)
                    if isinstance(r, dict) and r.get("ok") is False:
                        print("[shell] %s" % (r.get("error") or "input failed"))
                        break
                except Exception as e:
                    print("[shell] %s" % e)
                    break
        finally:
            with self.term_lock:
                self.term_device = None
            try:
                agent.request("shell_close", {}, timeout=15)
            except Exception:
                pass
            print()

    def _save_video(self, agent: AgentConn, info: Dict[str, Any]) -> Dict[str, Any]:
        """Copy the MP4 to the controller downloads; keep the phone original."""
        info = dict(info)
        remote = str(info.get("path") or "")
        if not remote:
            return info
        try:
            dest_dir = self.downloads_dir / re.sub(
                r"[^A-Za-z0-9._-]+", "_", agent.id)[:24]
            dest_dir.mkdir(parents=True, exist_ok=True)
            name = str(info.get("name") or "").strip() or (
                "video-%s.mp4" % time.strftime("%Y%m%d-%H%M%S"))
            if not name.lower().endswith(".mp4"):
                name += ".mp4"
            dest = dest_dir / name
            n = 1
            while dest.exists():
                dest = dest_dir / ("%s-%d.mp4" % (name[:-4], n))
                n += 1
            data = agent.download(remote, dest, timeout=900)
            rel = dest.relative_to(self.downloads_dir).as_posix()
            info["local"] = str(dest)
            info["url"] = "/downloads/" + urllib.parse.quote(rel)
            info["size"] = data.get("size", dest.stat().st_size if dest.exists() else 0)
            log("video %s -> %s" % (remote, dest))
        except Exception as e:
            info["save_error"] = str(e)
        return info

    def _save_audio(self, agent: AgentConn, info: Dict[str, Any]) -> Dict[str, Any]:
        info = dict(info)
        remote = str(info.get("path") or "")
        if not remote:
            return info
        try:
            dest_dir = self.downloads_dir / re.sub(
                r"[^A-Za-z0-9._-]+", "_", agent.id)[:24]
            dest_dir.mkdir(parents=True, exist_ok=True)
            dest = dest_dir / ("mic-%s.wav" % time.strftime("%Y%m%d-%H%M%S"))
            data = agent.download(remote, dest, timeout=600)
            rel = dest.relative_to(self.downloads_dir).as_posix()
            info["local"] = str(dest)
            info["url"] = "/downloads/" + urllib.parse.quote(rel)
            info["size"] = data.get("size", dest.stat().st_size if dest.exists() else 0)
            log("audio %s -> %s" % (remote, dest))
        except Exception as e:
            info["save_error"] = str(e)
        finally:
            try:
                agent.request("file_delete",
                              {"path": remote, "recursive": False, "confirm": True},
                              timeout=30)
            except Exception:
                pass
        return info

    @staticmethod
    def _extract_zip(zip_path: Path, target: Path) -> int:
        """Extract a phone zip into target, refusing absolute/.. entries."""
        target = target.resolve()
        target.mkdir(parents=True, exist_ok=True)
        files = 0
        with zipfile.ZipFile(zip_path) as z:
            for info in z.infolist():
                rel = Path(info.filename.replace("\\", "/"))
                if rel.is_absolute() or any(p == ".." for p in rel.parts):
                    continue
                out = (target / rel).resolve()
                if out != target and target not in out.parents:
                    continue
                if info.is_dir():
                    out.mkdir(parents=True, exist_ok=True)
                else:
                    out.parent.mkdir(parents=True, exist_ok=True)
                    with z.open(info) as src, open(out, "wb") as dst:
                        shutil.copyfileobj(src, dst, 256 * 1024)
                    files += 1
        return files

    def download_for_ui(self, ui: "UIClient", remote: str, zip_folder: bool = False,
                        dest: str = "") -> None:
        agent = self.get_agent(ui.selected)
        if agent is None:
            ui.send_result("download", False, None, "select a device first")
            return
        zip_path = ""
        zip_name = ""
        try:
            if zip_folder:
                ui.send_result("download", True, {"status": "zipping", "path": remote})
                z = agent.request("file_zip", {"path": remote}, timeout=3600)
                if z.get("ok") is False or z.get("error"):
                    raise RemoteError(str(z.get("error") or "zip failed"))
                zip_path = str(z.get("path", ""))
                zip_name = str(z.get("name", ""))
                remote = zip_path
            name = zip_name or Path(
                str(remote).replace("\\", "/")).name or "download.bin"
            name = re.sub(r"[^A-Za-z0-9._-]+", "_", name)[:120] or "download.bin"

            # Explicit destination on the controller machine: folder downloads
            # are unzipped there, single files are written there directly.
            if dest:
                target = Path(os.path.expanduser(dest))
                if not target.is_absolute():
                    target = (Path.cwd() / target)
                if zip_folder:
                    tmp = self.downloads_dir / ("zip-%d-%s.zip" % (
                        int(time.time()), uuid.uuid4().hex[:6]))
                    try:
                        agent.download(remote, tmp)
                        files = self._extract_zip(tmp, target)
                    finally:
                        try:
                            tmp.unlink()
                        except Exception:
                            pass
                    ui.send_result("download", True, {
                        "status": "done", "folder": str(target.resolve()),
                        "path": str(target.resolve()), "files": files,
                    })
                    log("folder %s -> %s (%d files)" % (remote, target, files))
                    return
                if target.is_dir() or str(dest).endswith(("/", os.sep)):
                    target = target / name
                target.parent.mkdir(parents=True, exist_ok=True)
                data = agent.download(remote, target)
                ui.send_result("download", True, {
                    "status": "done", "path": str(target),
                    "size": data.get("size", target.stat().st_size if target.exists() else 0),
                })
                log("download %s -> %s" % (remote, target))
                return

            dest_dir = self.downloads_dir / re.sub(r"[^A-Za-z0-9._-]+", "_", agent.id)[:24]
            dest_dir.mkdir(parents=True, exist_ok=True)
            dest_path = dest_dir / name
            if dest_path.exists():
                stem, suffix = dest_path.stem, dest_path.suffix
                dest_path = dest_dir / ("%s-%d%s" % (stem, int(time.time()), suffix))
            ui.send_result("download", True, {"status": "started", "path": str(dest_path)})
            data = agent.download(remote, dest_path)
            rel = dest_path.relative_to(self.downloads_dir).as_posix()
            url = "/downloads/" + urllib.parse.quote(rel)
            ui.send_result("download", True, {
                "path": data.get("path", str(dest_path)),
                "size": data.get("size", dest_path.stat().st_size if dest_path.exists() else 0),
                "url": url,
            })
            log("download %s -> %s" % (remote, dest_path))
        except Exception as e:
            ui.send_result("download", False, None, str(e))
        finally:
            if zip_path:
                try:
                    agent.request("file_delete",
                                  {"path": zip_path, "recursive": False, "confirm": True},
                                  timeout=30)
                except Exception:
                    pass

    def handle_upload(self, device_id: str, remote: str, local: Path) -> Dict[str, Any]:
        agent = self.get_agent(device_id)
        if agent is None:
            raise RemoteError("device is not connected")
        try:
            return agent.upload(local, remote)
        finally:
            try:
                local.unlink()
            except Exception:
                pass

    def set_password(self, new_password: str) -> None:
        self.auth_key = derive_auth_key(new_password)
        save_auth_key(self.data_dir, self.auth_key)

    def shutdown(self) -> None:
        self.stop_event.set()
        with self.agents_lock:
            agents = list(self.agents.values())
        for a in agents:
            try:
                a.close()
            except Exception:
                pass
        for ui in self.ui_snapshot():
            try:
                ui.ws.close()
            except Exception:
                pass


class UIClient:
    # Start/stop pairs must reach the phone in the order the user clicked
    # them: a slow "stop" that lands after the next "start" would leave the
    # new session looking view-only. These run on one worker, in order.
    MODE_COMMANDS = frozenset({
        "screen_start", "screen_stop", "render_start", "render_stop",
        "camera_render_start", "camera_render_stop", "mic_live_start",
        "mic_stop",
    })

    def __init__(self, controller: Controller, ws: WebSocket):
        self.controller = controller
        self.ws = ws
        self.selected = ""
        self.closed = False
        self._mode_q: "queue.Queue[Any]" = queue.Queue()
        self._mode_thread: Optional[threading.Thread] = None

    def submit_mode(self, name: str, args: Dict[str, Any]) -> None:
        if self._mode_thread is None:
            self._mode_thread = threading.Thread(target=self._mode_worker,
                                                 name="ui-modes", daemon=True)
            self._mode_thread.start()
        self._mode_q.put((name, args))

    def _mode_worker(self) -> None:
        while True:
            item = self._mode_q.get()
            if item is None:
                return
            name, args = item
            try:
                self.controller.run_ui_command(self, name, args)
            except Exception as e:
                vlog("mode command %s failed: %s" % (name, e))

    def send(self, obj: Dict[str, Any]) -> None:
        if self.closed:
            return
        try:
            self.ws.send_json(obj)
        except Exception:
            self.closed = True

    def send_result(self, name: str, ok: bool, data: Any = None, error: Optional[str] = None) -> None:
        self.send({"type": "result", "name": name, "ok": bool(ok),
                   "data": data, "error": error or ""})

    def send_stream(self, name: str, text: str) -> None:
        self.send({"type": "stream", "name": name, "text": text})

    def send_screen(self, seq: int, w: int, h: int, ts: int, jpeg: bytes) -> None:
        """Binary UI frame: [type=2][seq:4][w:4][h:4][ts:8][jpeg]."""
        if self.closed:
            return
        try:
            self.ws.send(0x2, b"\x02" + struct.pack(">IIIQ", seq, w, h, ts) + jpeg)
        except Exception:
            self.closed = True

    def send_audio(self, rate: int, channels: int, bits: int, pcm: bytes) -> None:
        """Binary UI frame: [type=3][rate:2][channels:1][bits:1][pcm]."""
        if self.closed or not pcm:
            return
        try:
            self.ws.send(0x2, b"\x03" + struct.pack(">HBB", rate, channels, bits) + pcm)
        except Exception:
            self.closed = True

    def run(self) -> None:
        self.controller.add_ui(self)
        self.send({"type": "devices", "devices": self.controller.devices_payload()})
        try:
            while not self.closed:
                msg = self.ws.recv(None)
                if msg is None:
                    continue
                opcode, data = msg
                if opcode != 0x1:
                    continue
                try:
                    obj = json.loads(data.decode("utf-8"))
                except Exception:
                    continue
                if not isinstance(obj, dict):
                    continue
                cmd = str(obj.get("cmd", ""))
                if cmd == "ping":
                    self.send({"type": "pong", "ts": obj.get("ts", 0)})
                elif cmd == "devices":
                    self.send({"type": "devices", "devices": self.controller.devices_payload()})
                elif cmd == "select":
                    self.selected = str(obj.get("device", ""))
                    self.send({"type": "selected", "device": self.selected})
                    self.controller.replay_modes(self, self.selected)
                    frame = self.controller.last_screen.get(self.selected)
                    if frame is not None:
                        w, h, seq, _ts, jpeg = frame
                        self.send_screen(seq, w, h, int(time.time() * 1000), jpeg)
                elif cmd == "agent":
                    name = str(obj.get("name", ""))
                    args = obj.get("args") or {}
                    if not isinstance(args, dict):
                        args = {}
                    if name in self.MODE_COMMANDS:
                        self.submit_mode(name, args)
                    else:
                        threading.Thread(target=self.controller.run_ui_command,
                                         args=(self, name, args), daemon=True).start()
                elif cmd == "download":
                    remote = str(obj.get("path", ""))
                    zip_folder = bool(obj.get("zip"))
                    dest = str(obj.get("dest", "") or "")
                    threading.Thread(target=self.controller.download_for_ui,
                                     args=(self, remote, zip_folder, dest), daemon=True).start()
                elif cmd == "raw":
                    name = str(obj.get("name", ""))
                    args = obj.get("args") or {}
                    if name in self.MODE_COMMANDS:
                        self.submit_mode(name, args)
                    else:
                        threading.Thread(target=self.controller.run_ui_command,
                                         args=(self, name, args), daemon=True).start()
                elif cmd == "quit":
                    # Quit stops the controller only. The phone keeps retrying
                    # every second and comes back as soon as a controller runs.
                    self.send({"type": "bye", "reason": "controller stopped from the browser"})
                    self.controller.stop_event.set()
                    break
                elif cmd == "bye":
                    break
        except Exception as e:
            vlog("UI disconnected: %s" % e)
        finally:
            self.closed = True
            self.controller.remove_ui(self)
            try:
                self.ws.close()
            except Exception:
                pass


# --------------------------------------------------------------------------
# HTTP(S) + WebSocket server
# --------------------------------------------------------------------------
class ControllerHTTPServer(ThreadingHTTPServer):
    daemon_threads = True
    allow_reuse_address = True
    request_queue_size = 128

    def __init__(self, addr, handler, controller: Controller, tls_context: Optional[ssl.SSLContext] = None):
        self.controller = controller
        self.tls_context = tls_context
        super().__init__(addr, handler)


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    server_version = "VNCGuard/1.0"
    sys_version = ""
    # No read-ahead: after the upgrade the WebSocket reader owns the socket,
    # and a buffered rfile would hide (or later reject) frame bytes.
    rbufsize = 0
    _tls_failed = False

    def setup(self) -> None:
        # Do the TLS handshake in the per-connection worker thread.  Wrapping
        # in get_request() would block the accept loop on a slow client.
        ctx = getattr(self.server, "tls_context", None)
        if ctx is not None:
            try:
                self.request.settimeout(15)
                self.request = ctx.wrap_socket(self.request, server_side=True)
                self.request.settimeout(None)
            except Exception as exc:
                # Browsers (and apps that do not trust the self-signed cert)
                # abort the handshake.  That is a client decision, not a
                # controller bug: close quietly instead of letting
                # socketserver print a traceback for every attempt.
                self._tls_failed = True
                try:
                    self.request.close()
                except Exception:
                    pass
                try:
                    note_tls_failure(self.client_address[0], exc)
                except Exception:
                    pass
                return
        super().setup()

    def handle(self) -> None:
        if self._tls_failed:
            return
        super().handle()

    def finish(self) -> None:
        if self._tls_failed:
            return
        super().finish()

    def log_message(self, fmt: str, *args) -> None:
        if VERBOSE:
            log("http " + (fmt % args), "DEBUG")

    def _send_bytes(self, code: int, body: bytes, content_type: str,
                    extra: Optional[Dict[str, str]] = None) -> None:
        try:
            self.send_response(code)
            self.send_header("Content-Type", content_type)
            self.send_header("Content-Length", str(len(body)))
            self.send_header("Cache-Control", "no-store")
            self.send_header("Connection", "close")
            if extra:
                for k, v in extra.items():
                    self.send_header(k, v)
            self.end_headers()
            if self.command != "HEAD":
                self.wfile.write(body)
            self.wfile.flush()
        except Exception:
            pass
        self.close_connection = True

    def _json(self, code: int, obj: Any) -> None:
        self._send_bytes(code, json.dumps(obj, ensure_ascii=False).encode("utf-8"),
                         "application/json; charset=utf-8")

    def _upgrade(self, subprotocol: Optional[str] = None) -> Optional[WebSocket]:
        key = self.headers.get("Sec-WebSocket-Key", "")
        if not key:
            self._json(400, {"ok": False, "error": "missing Sec-WebSocket-Key"})
            return None
        accept = base64.b64encode(hashlib.sha1((key + WS_GUID).encode("ascii")).digest()).decode("ascii")
        lines = [
            "HTTP/1.1 101 Switching Protocols",
            "Upgrade: websocket",
            "Connection: Upgrade",
            "Sec-WebSocket-Accept: " + accept,
        ]
        if subprotocol:
            lines.append("Sec-WebSocket-Protocol: " + subprotocol)
        lines.append("")
        lines.append("")
        try:
            self.wfile.write("\r\n".join(lines).encode("ascii"))
            self.wfile.flush()
        except Exception:
            return None
        self.close_connection = True
        is_tls = isinstance(self.connection, ssl.SSLSocket)
        return WebSocket(self.connection, self.rfile, is_tls=is_tls)

    def do_HEAD(self) -> None:
        self.do_GET()

    def do_GET(self) -> None:
        parsed = urllib.parse.urlparse(self.path)
        path = parsed.path
        if path == "/":
            body = WEB_UI.encode("utf-8")
            self._send_bytes(200, body, "text/html; charset=utf-8")
        elif path == "/favicon.ico":
            self._send_bytes(204, b"", "image/x-icon")
        elif path == "/health":
            self._send_bytes(200, b"ok", "text/plain; charset=utf-8")
        elif path == "/status":
            self._json(200, {"ok": True, "devices": self.server.controller.devices_payload()})
        elif path == "/paths":
            self._json(200, {
                "ok": True,
                "downloads": str(self.server.controller.downloads_dir.resolve()),
                "data": str(self.server.controller.data_dir.resolve()),
                "cwd": os.getcwd(),
            })
        elif path == WS_URI:
            if self.headers.get("Upgrade", "").lower() != "websocket":
                self._json(426, {"ok": False, "error": "WebSocket upgrade required"})
                return
            ws = self._upgrade(WS_PROTOCOL)
            if ws is None:
                return
            AgentConn(self.server.controller, AgentTransport(ws=ws, is_tls=ws.is_tls)).run()
        elif path == "/ui":
            if self.headers.get("Upgrade", "").lower() != "websocket":
                self._json(426, {"ok": False, "error": "WebSocket upgrade required"})
                return
            ws = self._upgrade(None)
            if ws is None:
                return
            UIClient(self.server.controller, ws).run()
        elif path.startswith("/downloads/"):
            self._serve_download(path[len("/downloads/"):])
        else:
            self._json(404, {"ok": False, "error": "not found"})

    def _serve_download(self, name: str) -> None:
        safe = Path(urllib.parse.unquote(name)).name
        if not safe:
            self._json(404, {"ok": False, "error": "not found"})
            return
        root = self.server.controller.downloads_dir
        # Download URLs can include a device subfolder.
        rel = Path(urllib.parse.unquote(name))
        if len(rel.parts) > 1:
            safe = str(Path(*[Path(p).name for p in rel.parts]))
        path = (root / safe).resolve()
        try:
            path.relative_to(root.resolve())
        except Exception:
            self._json(404, {"ok": False, "error": "not found"})
            return
        if not path.is_file():
            self._json(404, {"ok": False, "error": "not found"})
            return
        ctype = "application/octet-stream"
        if path.suffix.lower() in (".jpg", ".jpeg"):
            ctype = "image/jpeg"
        elif path.suffix.lower() == ".png":
            ctype = "image/png"
        elif path.suffix.lower() == ".txt":
            ctype = "text/plain; charset=utf-8"
        # Stream the file instead of read_bytes(): downloads can be large and
        # must not double their size in controller memory.
        try:
            f = open(path, "rb")
            size = os.fstat(f.fileno()).st_size
        except Exception:
            self._json(500, {"ok": False, "error": "read failed"})
            return
        try:
            self.send_response(200)
            self.send_header("Content-Type", ctype)
            self.send_header("Content-Length", str(size))
            self.send_header("Accept-Ranges", "bytes")
            self.send_header("Cache-Control", "no-store")
            self.send_header("Connection", "close")
            self.send_header("Content-Disposition",
                             'attachment; filename="%s"' % path.name.replace('"', "_"))
            self.end_headers()
            if self.command != "HEAD":
                while True:
                    chunk = f.read(256 * 1024)
                    if not chunk:
                        break
                    self.wfile.write(chunk)
                self.wfile.flush()
        except Exception:
            pass
        finally:
            try:
                f.close()
            except Exception:
                pass
        self.close_connection = True

    def _content_length(self) -> Optional[int]:
        try:
            ln = int(self.headers.get("Content-Length", "0"))
        except Exception:
            ln = 0
        if ln < 0 or ln > 2 * 1024 * 1024 * 1024:
            self._json(413, {"ok": False, "error": "body too large"})
            return None
        return ln

    def _read_body(self, max_bytes: int = 16 * 1024 * 1024) -> Optional[bytes]:
        ln = self._content_length()
        if ln is None:
            return None
        if ln > max_bytes:
            self._json(413, {"ok": False, "error": "body too large"})
            return None
        data = bytearray()
        while len(data) < ln:
            chunk = self.rfile.read(min(1024 * 1024, ln - len(data)))
            if not chunk:
                break
            data.extend(chunk)
        if len(data) != ln:
            self._json(400, {"ok": False, "error": "truncated body"})
            return None
        return bytes(data)

    def _read_body_to_file(self, dest: Path) -> Optional[int]:
        """Stream the request body straight to `dest`; return bytes written."""
        ln = self._content_length()
        if ln is None:
            return None
        written = 0
        try:
            with open(dest, "wb") as f:
                while written < ln:
                    chunk = self.rfile.read(min(256 * 1024, ln - written))
                    if not chunk:
                        raise ValueError("truncated upload")
                    f.write(chunk)
                    written += len(chunk)
        except Exception as e:
            try:
                dest.unlink()
            except Exception:
                pass
            self._json(400, {"ok": False, "error": str(e)})
            return None
        return written

    def do_POST(self) -> None:
        parsed = urllib.parse.urlparse(self.path)
        path = parsed.path
        qs = urllib.parse.parse_qs(parsed.query)
        if path == "/upload":
            device = (qs.get("device") or [""])[0]
            remote = (qs.get("path") or [""])[0]
            name = (qs.get("name") or ["upload.bin"])[0]
            if not remote:
                remote = "/sdcard/Download/" + re.sub(r"[^A-Za-z0-9._-]+", "_", name)[:120]
            tmp = self.server.controller.uploads_dir / (
                "%s-%s" % (int(time.time() * 1000), uuid.uuid4().hex[:8]))
            if self._read_body_to_file(tmp) is None:
                return
            try:
                result = self.server.controller.handle_upload(device, remote, tmp)
                self._json(200, {"ok": True, "data": result})
            except Exception as e:
                try:
                    tmp.unlink()
                except Exception:
                    pass
                self._json(200, {"ok": False, "error": str(e)})
            return
        if path == "/command":
            body = self._read_body()
            if body is None:
                return
            try:
                obj = json.loads(body.decode("utf-8"))
                device = str(obj.get("device", ""))
                name = str(obj.get("name", ""))
                args = obj.get("args") or {}
                if not isinstance(args, dict):
                    raise ValueError("args must be an object")
                agent = self.server.controller.get_agent(device)
                if agent is None:
                    self._json(404, {"ok": False, "error": "device not connected"})
                    return
                data = agent.request(name, args, timeout=300)
                if name == "password" and args.get("new"):
                    # Keep the controller's verifier in step with the phone,
                    # otherwise the next reconnect fails with "bad password".
                    self.server.controller.set_password(str(args["new"]))
                self._json(200, {"ok": True, "data": data})
            except Exception as e:
                # Keep the agent's own data: a failed command often carries
                # the reason and the next step (needs_root, command, ...).
                self._json(200, {"ok": False, "error": str(e),
                                 "data": getattr(e, "data", None)})
            return
        self._json(404, {"ok": False, "error": "not found"})


# --------------------------------------------------------------------------
# Raw TCP listener
# --------------------------------------------------------------------------
def make_tcp_listener(host: str, port: int) -> socket.socket:
    family = socket.AF_INET6 if ":" in host else socket.AF_INET
    srv = socket.socket(family, socket.SOCK_STREAM)
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind((host, port))
    srv.listen(128)
    srv.settimeout(1.0)
    return srv


def serve_tcp(controller: Controller, srv: socket.socket, stop: threading.Event) -> None:
    try:
        while not stop.is_set():
            try:
                conn, addr = srv.accept()
            except socket.timeout:
                continue
            except OSError:
                break
            threading.Thread(target=_handle_tcp_conn, args=(controller, conn, addr), daemon=True).start()
    finally:
        try:
            srv.close()
        except Exception:
            pass


def _handle_tcp_conn(controller: Controller, conn: socket.socket, addr) -> None:
    try:
        conn.settimeout(20)
        conn.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        conn.setsockopt(socket.SOL_SOCKET, socket.SO_KEEPALIVE, 1)
        AgentConn(controller, AgentTransport(tcp=conn, is_tls=False)).run()
    except Exception as e:
        vlog("tcp connection %s: %s" % (addr, e))
    finally:
        try:
            conn.close()
        except Exception:
            pass


# --------------------------------------------------------------------------
# Unified listener: one port accepts HTTPS, HTTP/WebSocket and raw TCP
# --------------------------------------------------------------------------
class _UnifiedServer:
    """Minimal stand-in for ThreadingHTTPServer used by Handler."""
    daemon_threads = True
    allow_reuse_address = True

    def __init__(self, controller: Controller):
        self.controller = controller
        self.tls_context = None


def make_unified_listener(host: str, port: int) -> socket.socket:
    family = socket.AF_INET6 if ":" in host else socket.AF_INET
    srv = socket.socket(family, socket.SOCK_STREAM)
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind((host, port))
    srv.listen(128)
    srv.settimeout(1.0)
    return srv


def serve_unified(controller: Controller, srv: socket.socket, stop: threading.Event,
                  tls_context: Optional[ssl.SSLContext]) -> None:
    try:
        while not stop.is_set():
            try:
                conn, addr = srv.accept()
            except socket.timeout:
                continue
            except OSError:
                break
            threading.Thread(target=_handle_unified_conn,
                             args=(controller, conn, addr, tls_context),
                             daemon=True).start()
    finally:
        try:
            srv.close()
        except Exception:
            pass


def _handle_unified_conn(controller: Controller, conn: socket.socket, addr,
                         tls_context: Optional[ssl.SSLContext]) -> None:
    """Detect the transport from the first byte the client sends.

    TLS starts with a handshake record (0x16, or 0x80 for old SSLv2
    hellos); HTTP starts with a method letter.  A raw-TCP agent deliberately
    sends nothing until it receives the controller's auth frame, so a short
    read timeout means "raw TCP".  The 1 s wait costs one second only on
    that path and never on TLS/HTTP, whose first bytes arrive immediately.
    """
    try:
        conn.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        conn.setsockopt(socket.SOL_SOCKET, socket.SO_KEEPALIVE, 1)
        conn.settimeout(1.0)
        try:
            first = conn.recv(1, socket.MSG_PEEK)
        except socket.timeout:
            first = b""
        if first in (b"\x16", b"\x80"):
            if tls_context is None:
                return
            try:
                conn.settimeout(15)
                tls = tls_context.wrap_socket(conn, server_side=True)
            except Exception as exc:
                note_tls_failure(addr[0], exc)
                return
            tls.settimeout(None)
            Handler(tls, addr, _UnifiedServer(controller))
            return
        if first and first.isalpha():
            conn.settimeout(None)
            Handler(conn, addr, _UnifiedServer(controller))
            return
        # Raw TCP: the client is waiting for our auth frame.
        conn.settimeout(20)
        AgentConn(controller, AgentTransport(tcp=conn, is_tls=False)).run()
    except Exception as e:
        vlog("unified connection %s: %s" % (addr, e))
    finally:
        try:
            conn.close()
        except Exception:
            pass


# --------------------------------------------------------------------------
# TLS certificate helpers
# --------------------------------------------------------------------------
def local_ips() -> List[str]:
    ips = set()
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.settimeout(1)
        s.connect(("8.8.8.8", 80))
        ips.add(s.getsockname()[0])
        s.close()
    except Exception:
        pass
    try:
        for info in socket.getaddrinfo(socket.gethostname(), None):
            ip = info[4][0]
            if ":" in ip:
                continue
            if ip.startswith("127.") or ip.startswith("169.254."):
                continue
            ips.add(ip)
    except Exception:
        pass
    if not ips:
        ips.add("127.0.0.1")
    return sorted(ips)


def cert_fingerprint(cert_path: Path) -> str:
    try:
        text = cert_path.read_text("ascii")
        der = ssl.PEM_cert_to_DER_cert(text)
        return hashlib.sha256(der).hexdigest()
    except Exception:
        return ""


def ensure_cert(data_dir: Path, host: str, cert_arg: Optional[str], key_arg: Optional[str]) -> Tuple[Path, Path, str]:
    data_dir.mkdir(parents=True, exist_ok=True)
    if cert_arg or key_arg:
        if not (cert_arg and key_arg):
            raise RuntimeError("--cert and --key must be supplied together")
        cert, key = Path(cert_arg), Path(key_arg)
        if not cert.is_file() or not key.is_file():
            raise RuntimeError("certificate or key file not found")
        return cert, key, cert_fingerprint(cert)
    cert = data_dir / "controller-cert.pem"
    key = data_dir / "controller-key.pem"
    if cert.is_file() and key.is_file():
        return cert, key, cert_fingerprint(cert)
    openssl = shutil_which("openssl")
    if not openssl:
        raise RuntimeError(
            "openssl was not found. HTTPS needs a certificate. Use --http or --tcp, "
            "or supply --cert/--key."
        )
    sans = ["DNS:localhost", "IP:127.0.0.1"]
    for ip in local_ips():
        sans.append("IP:" + ip)
    if host and host not in ("0.0.0.0", "::", "127.0.0.1", "localhost"):
        if re.match(r"^[0-9.]+$", host) or ":" in host:
            sans.append("IP:" + host)
        else:
            sans.append("DNS:" + host)
    # de-duplicate while preserving order
    seen = set()
    sans = [x for x in sans if not (x in seen or seen.add(x))]
    cfg = data_dir / "openssl.cnf"
    cfg.write_text(
        "[req]\n"
        "distinguished_name=dn\n"
        "x509_extensions=v3\n"
        "prompt=no\n"
        "[dn]\n"
        "CN=VNC Guard Controller\n"
        "[v3]\n"
        "subjectAltName=" + ",".join(sans) + "\n"
        "basicConstraints=CA:FALSE\n"
        "keyUsage=digitalSignature,keyEncipherment\n"
        "extendedKeyUsage=serverAuth\n",
        "utf-8",
    )
    cmd = [
        openssl, "req", "-x509", "-newkey", "rsa:2048", "-nodes",
        "-keyout", str(key), "-out", str(cert), "-days", "3650",
        "-config", str(cfg),
    ]
    try:
        proc = subprocess.run(cmd, stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=60)
    except Exception as e:
        raise RuntimeError("openssl failed: %s" % e)
    if proc.returncode != 0:
        raise RuntimeError("openssl failed: " + proc.stderr.decode("utf-8", "replace")[:500])
    try:
        os.chmod(key, 0o600)
    except Exception:
        pass
    return cert, key, cert_fingerprint(cert)


def shutil_which(name: str) -> Optional[str]:
    for p in os.environ.get("PATH", "").split(os.pathsep):
        cand = Path(p) / name
        if cand.is_file() and os.access(str(cand), os.X_OK):
            return str(cand)
    return None


def make_tls_context(cert: Path, key: Path) -> ssl.SSLContext:
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    try:
        ctx.minimum_version = ssl.TLSVersion.TLSv1_2
    except Exception:
        pass
    ctx.load_cert_chain(str(cert), str(key))
    return ctx


# --------------------------------------------------------------------------
# Startup
# --------------------------------------------------------------------------
def pid_file(data_dir: Path) -> Path:
    return data_dir / "controller.pid"


def write_pid_file(data_dir: Path) -> None:
    try:
        pid_file(data_dir).write_text("%d\n" % os.getpid(), "utf-8")
    except Exception:
        pass


def remove_pid_file(data_dir: Path) -> None:
    try:
        if pid_file(data_dir).read_text("utf-8").strip() == str(os.getpid()):
            pid_file(data_dir).unlink()
    except Exception:
        pass


def clear_pid_file(data_dir: Path) -> None:
    try:
        pid_file(data_dir).unlink()
    except Exception:
        pass


def _pid_alive(pid: int) -> bool:
    try:
        os.kill(pid, 0)
        return True
    except ProcessLookupError:
        return False
    except PermissionError:
        return True
    except Exception:
        return False


def _pid_is_controller(pid: int) -> bool:
    try:
        raw = Path("/proc/%d/cmdline" % pid).read_bytes()
        return b"vnc_controll.py" in raw.replace(b"\x00", b" ")
    except Exception:
        return False


def stop_previous_controller(data_dir: Path) -> bool:
    """Stop a controller left behind by an earlier run (closed terminal,
    kill -9, crash) so the same ports can be used again.  Only a process
    that is verifiably this program is touched."""
    try:
        pid = int(pid_file(data_dir).read_text("utf-8").strip())
    except Exception:
        return False
    if pid == os.getpid():
        return False
    if pid <= 0 or not _pid_alive(pid):
        clear_pid_file(data_dir)
        return False
    if not _pid_is_controller(pid):
        return False
    log("stopping the previous controller (pid %d) to free its ports" % pid, "WARN")
    try:
        os.kill(pid, signal.SIGTERM)
    except Exception:
        return False
    for _ in range(50):
        if not _pid_alive(pid):
            return True
        time.sleep(0.1)
    return False


def port_is_free(host: str, port: int) -> bool:
    family = socket.AF_INET6 if ":" in host else socket.AF_INET
    s = socket.socket(family, socket.SOCK_STREAM)
    try:
        s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        s.bind((host, port))
        return True
    except OSError:
        return False
    finally:
        s.close()


def pick_port(host: str, port: int, label: str) -> int:
    """Return a bindable port.  If the requested one is taken by another
    program, move to the next free one instead of silently dropping the
    listener (which used to look like "the controller stopped working")."""
    if port == 0 or port_is_free(host, port):
        return port
    for candidate in range(port + 1, port + 21):
        if port_is_free(host, candidate):
            log("%s port %d is already in use; using %d instead — update the "
                "server entry in the app if it points at the old port"
                % (label, port, candidate), "WARN")
            return candidate
    raise RuntimeError("no free port for %s in %d..%d" % (label, port, port + 20))


def start_servers(controller: Controller, args) -> List[str]:
    modes: List[str] = []
    if args.all or args.https:
        modes.append("https")
    if args.all or args.http:
        modes.append("http")
    if args.all or args.tcp:
        modes.append("tcp")
    if args.all or args.unified:
        modes.append("unified")
    if not modes:
        modes = ["https"]

    urls: List[str] = []
    servers = []
    started_tcp = False
    started_unified = False
    tls_context = None
    fingerprint = ""
    # A controller killed with the terminal window leaves its pid file and
    # keeps the ports. Reclaim them before deciding anything is "in use".
    stop_previous_controller(controller.data_dir)
    if "https" in modes or "unified" in modes:
        try:
            cert, key, fingerprint = ensure_cert(controller.data_dir, args.host, args.cert, args.key)
            tls_context = make_tls_context(cert, key)
            log("TLS certificate: %s" % cert)
            log("TLS SHA-256 pin: sha256:%s" % fingerprint)
        except Exception as e:
            log("TLS disabled: %s" % e, "WARN")
            if "https" in modes:
                modes.remove("https")

    https_port = args.port if args.port is not None else args.https_port
    http_port = args.http_port
    if args.port is not None and "http" in modes and "https" not in modes:
        http_port = args.port
    if "https" in modes:
        https_port = pick_port(args.host, https_port, "HTTPS")
    if "http" in modes:
        http_port = pick_port(args.host, http_port, "HTTP")
    if "tcp" in modes:
        args.tcp_port = pick_port(args.host, args.tcp_port, "TCP")
    if "unified" in modes:
        args.unified_port = pick_port(args.host, args.unified_port, "UNIFIED")

    ips = local_ips()
    for mode in modes:
        if mode == "https":
            try:
                srv = ControllerHTTPServer((args.host, https_port), Handler, controller, tls_context)
                threading.Thread(target=srv.serve_forever, name="https", daemon=True).start()
                servers.append(srv)
                actual = srv.server_address[1]
                args._https_actual = actual
                for ip in ips:
                    urls.append("https://%s:%d/" % (ip, actual))
                if not ips:
                    urls.append("https://127.0.0.1:%d/" % actual)
                log("HTTPS agent + browser UI on %s:%d (path /agent, /ui)" % (args.host, actual))
            except Exception as e:
                log("cannot start HTTPS on %s:%s: %s" % (args.host, https_port, e), "WARN")
        elif mode == "http":
            try:
                srv = ControllerHTTPServer((args.host, http_port), Handler, controller, None)
                threading.Thread(target=srv.serve_forever, name="http", daemon=True).start()
                servers.append(srv)
                actual = srv.server_address[1]
                args._http_actual = actual
                for ip in ips:
                    urls.append("http://%s:%d/" % (ip, actual))
                if not ips:
                    urls.append("http://127.0.0.1:%d/" % actual)
                log("HTTP agent + browser UI on %s:%d (path /agent, /ui)" % (args.host, actual))
            except Exception as e:
                log("cannot start HTTP on %s:%s: %s" % (args.host, http_port, e), "WARN")
        elif mode == "tcp":
            try:
                tcp_srv = make_tcp_listener(args.host, args.tcp_port)
                actual = tcp_srv.getsockname()[1]
                threading.Thread(target=serve_tcp, args=(controller, tcp_srv, controller.stop_event),
                                 name="tcp", daemon=True).start()
                args._tcp_actual = actual
                started_tcp = True
                log("TCP agent on %s:%d (terminal UI only)" % (args.host, actual))
            except Exception as e:
                log("cannot start TCP on %s:%s: %s" % (args.host, args.tcp_port, e), "WARN")
        elif mode == "unified":
            try:
                uni_srv = make_unified_listener(args.host, args.unified_port)
                actual = uni_srv.getsockname()[1]
                threading.Thread(target=serve_unified,
                                 args=(controller, uni_srv, controller.stop_event, tls_context),
                                 name="unified", daemon=True).start()
                args._unified_actual = actual
                started_unified = True
                for ip in ips:
                    urls.append("http://%s:%d/" % (ip, actual))
                if not ips:
                    urls.append("http://127.0.0.1:%d/" % actual)
                log("UNIFIED agent + browser UI on %s:%d (HTTPS/HTTP/TCP auto-detect)"
                    % (args.host, actual))
            except Exception as e:
                log("cannot start unified listener on %s:%s: %s"
                    % (args.host, args.unified_port, e), "WARN")

    if not servers and not started_tcp and not started_unified:
        raise RuntimeError("no listener could be started")
    args._tls_pin = fingerprint
    return urls


def print_banner(controller: Controller, urls: List[str], args) -> None:
    print("")
    print("  VNC Guard controller")
    print("  ====================")
    print("  Password is set on the Android device; this PC stores only the")
    print("  derived key (controller-auth.json), never the password itself.")
    print("  Data directory: %s" % controller.data_dir)
    print("")
    print("  Connect the app with one of these endpoints:")
    if any(u.startswith("https://") for u in urls):
        print("    HTTPS  host = <this PC IP>   port = %d" % getattr(args, "_https_actual", args.https_port))
        pin = getattr(args, "_tls_pin", "")
        if pin:
            print("           pin  = sha256:%s" % pin)
            print("           (or tick 'allow self-signed' in the app)")
    if any(u.startswith("http://") for u in urls):
        print("    HTTP   host = <this PC IP>   port = %d" % getattr(args, "_http_actual", args.http_port))
    if getattr(args, "_tcp_actual", None):
        print("    TCP    host = <this PC IP>   port = %d" % args._tcp_actual)
    if getattr(args, "_unified_actual", None):
        print("    UNIFIED host = <this PC IP>  port = %d  (HTTPS, HTTP/WebSocket, raw TCP)"
              % args._unified_actual)
        print("           One port accepts every transport; point a tunnel at it")
        print("           (e.g. Tailscale Funnel 443 -> 127.0.0.1:%d, then use https://<host>/)."
              % args._unified_actual)
    print("")
    print("  Open the browser UI at:")
    for u in urls:
        print("    " + u)
    if any(u.startswith("https://") for u in urls):
        print("")
        print("  The HTTPS certificate is self-signed, so the browser warns once:")
        print("  choose Advanced -> Proceed (or use the http:// URL if enabled).")
    print("")
    print("  Browser commands are available even when the terminal is not.")
    print("")


# --------------------------------------------------------------------------
# Terminal UI
# --------------------------------------------------------------------------
_TERMINAL_READER = False


class Terminal:
    def __init__(self, controller: Controller):
        self.c = controller
        self.current = ""

    def devices(self) -> List[Dict[str, Any]]:
        ds = self.c.devices_payload()
        if not ds:
            print("No devices connected.")
            return ds
        for i, d in enumerate(ds):
            mark = "*" if d["id"] == self.current else " "
            print("%s %d) %-24s %-10s %s  %s" % (
                mark, i + 1, d.get("name", "?")[:24], d.get("transport", "?"),
                d.get("android", "?"), d.get("id", "")))
        return ds

    def agent(self) -> Optional[AgentConn]:
        if not self.current:
            ds = self.c.devices_payload()
            if not ds:
                print("No device connected.")
                return None
            self.current = ds[0]["id"]
        a = self.c.get_agent(self.current)
        if a is None:
            print("Selected device is gone.")
            self.current = ""
            return None
        return a

    def pretty(self, data: Any, limit: int = 8000) -> None:
        text = json.dumps(data, indent=2, ensure_ascii=False) if not isinstance(data, str) else data
        if len(text) > limit:
            text = text[:limit] + "\n... (%d bytes)" % len(text)
        print(text)

    def run(self) -> None:
        global _TERMINAL_READER
        print("Type 'help' for commands. Ctrl+C or 'quit' stops the controller.")
        _TERMINAL_READER = True
        lines: "queue.Queue[Optional[str]]" = queue.Queue()
        ready = threading.Event()
        ready.set()

        def reader() -> None:
            while True:
                ready.wait()
                ready.clear()
                try:
                    line = input("vnc> ")
                except (EOFError, KeyboardInterrupt):
                    lines.put(None)
                    return
                except Exception:
                    lines.put(None)
                    return
                lines.put(line)

        threading.Thread(target=reader, daemon=True).start()
        while not self.c.stop_event.is_set():
            try:
                line = lines.get(timeout=0.5)
            except queue.Empty:
                continue
            if line is None:
                break
            line = line.strip()
            if not line:
                ready.set()
                continue
            try:
                self.handle(line)
            except Exception as e:
                print("error: %s" % e)
                vlog(traceback.format_exc())
            if not self.c.stop_event.is_set():
                ready.set()

    def handle(self, line: str) -> None:
        parts = shlex.split(line)
        cmd = parts[0].lower()
        rest = parts[1:]
        if cmd in ("quit", "exit"):
            self.c.stop_event.set()
            return
        if cmd in ("help", "?"):
            print(HELP_TEXT)
            return
        if cmd == "devices":
            self.devices()
            return
        if cmd == "use":
            if not rest:
                print("usage: use <number|id>")
                return
            ds = self.c.devices_payload()
            try:
                n = int(rest[0])
                if 1 <= n <= len(ds):
                    self.current = ds[n - 1]["id"]
                    print("selected", self.current)
                    return
            except ValueError:
                pass
            if self.c.get_agent(rest[0]):
                self.current = rest[0]
                print("selected", self.current)
            else:
                print("unknown device")
            return
        if cmd in ("info", "status"):
            a = self.agent()
            if a:
                self.pretty(a.request("info"))
            return
        if cmd == "screen":
            a = self.agent()
            if not a:
                return
            args = {}
            if rest:
                try:
                    args["fps"] = int(rest[0])
                except ValueError:
                    pass
            if len(rest) > 1:
                try:
                    args["quality"] = int(rest[1])
                except ValueError:
                    pass
            try:
                self.pretty(a.start_screen(args))
                print("Open the browser UI to view frames.")
            except RemoteError as e:
                print("screen error:", e, getattr(e, "data", ""))
            return
        if cmd in ("stopscreen", "screen_stop"):
            a = self.agent()
            if a:
                self.pretty(a.stop_screen())
            return
        if cmd in ("render", "screenshot-render"):
            a = self.agent()
            if not a:
                return
            sec = 1.0
            if rest:
                try:
                    sec = float(rest[0])
                except ValueError:
                    pass
            args = {"interval_ms": int(max(0.5, min(300.0, sec)) * 1000)}
            if len(rest) > 1:
                try:
                    args["quality"] = int(rest[1])
                except ValueError:
                    pass
            self.pretty(a.request("render_start", args, timeout=30))
            print("Open the browser UI to view the frames.")
            return
        if cmd in ("renderstop", "render_stop"):
            a = self.agent()
            if a:
                self.pretty(a.request("render_stop", {}, timeout=15))
            return
        if cmd in ("camera-render", "camerarender", "camera_render"):
            a = self.agent()
            if not a:
                return
            facing = "back"
            sec = 1.0
            for token in rest:
                if token.lower() in ("front", "back", "selfie"):
                    facing = token.lower()
                else:
                    try:
                        sec = float(token)
                    except ValueError:
                        pass
            args = {"facing": facing,
                    "interval_ms": int(max(0.1, min(86400.0, sec)) * 1000)}
            self.pretty(a.request("camera_render_start", args, timeout=30))
            print("Open the browser UI to view the camera frames.")
            return
        if cmd in ("camera-renderstop", "camerarenderstop", "camera_render_stop"):
            a = self.agent()
            if a:
                self.pretty(a.request("camera_render_stop", {}, timeout=15))
            return
        if cmd in ("mic-live", "miclive"):
            a = self.agent()
            if not a:
                return
            args = {}
            if rest:
                try:
                    args["seconds"] = float(rest[0])
                except ValueError:
                    pass
            self.pretty(a.request("mic_live_start", args, timeout=30))
            print("Open the browser UI and press Listen to hear it.")
            return
        if cmd in ("mic-stop", "micstop"):
            a = self.agent()
            if a:
                self.pretty(a.request("mic_stop", {}, timeout=15))
            return
        if cmd in ("mic-record", "micrecord"):
            a = self.agent()
            if not a:
                return
            secs = 5.0
            if rest:
                try:
                    secs = float(rest[0])
                except ValueError:
                    pass
            data = a.request("mic_record", {"seconds": secs}, timeout=secs + 120)
            if data.get("ok") and data.get("path"):
                data = self.c._save_audio(a, data)
                print("saved", data.get("local") or data.get("path"))
            else:
                self.pretty(data)
            return
        if cmd in ("mic-video-live", "micvideo", "mic-video"):
            a = self.agent()
            if not a:
                return
            facing, sec = "back", 1.0
            for token in rest:
                if token.lower() in ("front", "back", "selfie"):
                    facing = token.lower()
                else:
                    try:
                        sec = float(token)
                    except ValueError:
                        pass
            args = {"facing": facing, "interval_ms": int(max(0.1, min(86400.0, sec)) * 1000),
                    "seconds": 0}
            self.pretty(a.request("mic_video_start", args, timeout=60))
            print("Open the browser UI: camera frames + live audio.")
            return
        if cmd in ("mic-video-record", "micvideorecord"):
            a = self.agent()
            if not a:
                return
            facing, secs = "back", 5.0
            for token in rest:
                if token.lower() in ("front", "back", "selfie"):
                    facing = token.lower()
                else:
                    try:
                        secs = float(token)
                    except ValueError:
                        pass
            secs = max(1.0, min(600.0, secs))
            data = a.request("mic_video_record", {"facing": facing, "seconds": secs},
                             timeout=secs + 120)
            if isinstance(data, dict) and data.get("ok") and data.get("path"):
                data = self.c._save_video(a, data)
                print("video on the phone:", data.get("path"))
                print("copy here:", data.get("local") or data.get("save_error") or "-")
            else:
                self.pretty(data)
            return
        if cmd in ("search", "find"):
            a = self.agent()
            if a and rest:
                root = rest[1] if len(rest) > 1 else ""
                data = a.request("file_search", {
                    "query": rest[0], "root": root, "content": True, "limit": 200,
                }, timeout=120)
                for r in data.get("results", []):
                    kind = "DIR " if r.get("dir") else ("LINE" if r.get("kind") == "content" else "FILE")
                    extra = (" %s:%s" % (r.get("path"), r.get("line"))) if r.get("line") else ""
                    print("%s %s%s" % (kind, r.get("path"), extra))
                    if r.get("snippet"):
                        print("      " + r["snippet"])
                print("count: %s  files scanned: %s  %sms%s" % (
                    data.get("count", 0), data.get("files", 0),
                    data.get("elapsed_ms", 0),
                    "  (truncated)" if data.get("truncated") else ""))
            return
        if cmd == "tap":
            a = self.agent()
            if a and len(rest) >= 2:
                self.pretty(a.request("input", {"action": "tap", "x": float(rest[0]),
                                                "y": float(rest[1]), "normalized": True}))
            return
        if cmd == "swipe":
            a = self.agent()
            if a and len(rest) >= 4:
                self.pretty(a.request("input", {
                    "action": "swipe", "x1": float(rest[0]), "y1": float(rest[1]),
                    "x2": float(rest[2]), "y2": float(rest[3]), "normalized": True,
                }))
            return
        if cmd == "key":
            a = self.agent()
            if a and rest:
                self.pretty(a.request("input", {"action": "key", "name": rest[0]}))
            return
        if cmd == "text":
            a = self.agent()
            if a:
                self.pretty(a.request("input", {"action": "text", "text": " ".join(rest)}))
            return
        if cmd == "shell":
            a = self.agent()
            if not a:
                return
            root = False
            if rest and rest[0] == "--root":
                root = True
                rest = rest[1:]
            if not rest:
                self.term(a, root)
                return
            command = " ".join(rest)

            def out(text: str) -> None:
                print(text, end="", flush=True)

            self.pretty(a.request("shell", {"command": command, "root": root, "timeout": 900},
                                  timeout=900, on_stream=out))
            return
        if cmd in ("term", "terminal"):
            a = self.agent()
            if a:
                self.term(a, "--root" in rest)
            return
        if cmd == "ls":
            a = self.agent()
            if a:
                path = rest[0] if rest else ""
                data = a.request("file_list", {"path": path, "limit": 2000})
                for e in data.get("entries", []):
                    print("%s %10d  %s" % ("d" if e.get("dir") else "-", e.get("size", 0), e.get("name")))
                print("path:", data.get("path", ""))
            return
        if cmd == "get":
            a = self.agent()
            if a and rest:
                remote = rest[0]
                name = Path(remote.replace("\\", "/")).name or "download.bin"
                local = Path(rest[1]) if len(rest) > 1 else self.c.downloads_dir / name
                print("downloading...")
                data = a.download(remote, local)
                print("saved", data)
            return
        if cmd == "put":
            a = self.agent()
            if a and rest:
                local = Path(rest[0])
                remote = rest[1] if len(rest) > 1 else "/sdcard/Download/" + local.name
                print("uploading...")
                data = a.upload(local, remote)
                print("uploaded", data)
            return
        if cmd in ("shot", "screenshot"):
            a = self.agent()
            if not a:
                return
            data = a.request("screenshot", {"quality": 80})
            raw = b64d(data.get("jpeg_b64", "")) or b64d(data.get("png_b64", ""))
            if raw:
                ext = ".jpg" if data.get("jpeg_b64") else ".png"
                path = self.c.downloads_dir / ("shot-%d%s" % (int(time.time()), ext))
                path.write_bytes(raw)
                print("saved", path)
            else:
                self.pretty(data)
            return
        if cmd == "camera":
            a = self.agent()
            if not a:
                return
            data = a.request("camera", {"facing": rest[0] if rest else "back", "quality": 85}, timeout=60)
            raw = b64d(data.get("jpeg_b64", ""))
            if raw:
                path = self.c.downloads_dir / ("camera-%d.jpg" % int(time.time()))
                path.write_bytes(raw)
                print("saved", path)
            else:
                self.pretty(data)
            return
        if cmd == "loc":
            a = self.agent()
            if a:
                self.pretty(a.request("location", {"timeout": 20}, timeout=40))
            return
        if cmd in ("ring", "find-device", "finddevice"):
            a = self.agent()
            if a:
                secs = 0
                if rest:
                    try:
                        secs = max(0, min(86400, int(float(rest[0]))))
                    except ValueError:
                        pass
                self.pretty(a.request("find", {"seconds": secs}, timeout=40))
                print("ringing until 'ring-stop'" if secs == 0 else "ringing %d s" % secs)
            return
        if cmd in ("ring-stop", "stopring", "find-stop"):
            a = self.agent()
            if a:
                self.pretty(a.request("find_stop", {}, timeout=30))
            return
        if cmd == "notif":
            a = self.agent()
            if a:
                self.pretty(a.request("notifications", {"limit": 50}))
            return
        if cmd == "sms":
            a = self.agent()
            if a:
                self.pretty(a.request("sms", {"limit": 50}))
            return
        if cmd == "contacts":
            a = self.agent()
            if a:
                self.pretty(a.request("contacts", {"limit": 100}))
            return
        if cmd == "calls":
            a = self.agent()
            if a:
                self.pretty(a.request("calls", {"limit": 50}))
            return
        if cmd == "apps":
            a = self.agent()
            if a:
                data = a.request("apps", {"limit": 2000})
                for app in data.get("apps", [])[:200]:
                    print("%-45s %s" % (app.get("package", ""), app.get("label", "")))
                print("total:", data.get("count", 0))
            return
        if cmd == "install":
            a = self.agent()
            if a and rest:
                local = Path(rest[0])
                remote = rest[1] if len(rest) > 1 else "/sdcard/Download/" + local.name
                print("uploading APK...")
                a.upload(local, remote, timeout=1200)
                print("installing...")
                self.pretty(a.request("app_install", {"path": remote}, timeout=300))
            return
        if cmd == "uninstall":
            a = self.agent()
            if a and rest:
                self.pretty(a.request("app_uninstall", {"package": rest[0]}, timeout=180))
            return
        if cmd == "open":
            a = self.agent()
            if a and rest:
                self.pretty(a.request("app_open", {"package": rest[0]}))
            return
        if cmd == "servers":
            a = self.agent()
            if a:
                self.pretty(a.request("servers"))
            return
        if cmd == "addserver":
            a = self.agent()
            if a and len(rest) >= 2:
                self.pretty(a.request("server_add", {
                    "type": rest[0], "host": rest[1],
                    "port": rest[2] if len(rest) > 2 else "",
                }))
            return
        if cmd == "password":
            a = self.agent()
            if a and len(rest) >= 2:
                data = a.request("password", {"old": rest[0], "new": rest[1]})
                self.pretty(data)
                self.c.set_password(rest[1])
                print("controller password updated")
            return
        if cmd in ("hide", "stealth", "guard"):
            a = self.agent()
            if a:
                on = not rest or rest[0].lower() not in ("off", "0", "false", "no")
                key = {"hide": "hidden", "stealth": "enabled", "guard": "enabled"}[cmd]
                cmdname = {"hide": "icon", "stealth": "stealth", "guard": "guard"}[cmd]
                self.pretty(a.request(cmdname, {key: on}))
            return
        if cmd == "restart":
            a = self.agent()
            if a:
                self.pretty(a.request("restart"))
            return
        if cmd == "stopagent":
            a = self.agent()
            if a:
                self.pretty(a.request("stop"))
            return
        if cmd == "raw":
            a = self.agent()
            if a and len(rest) >= 2:
                self.pretty(a.request(rest[0], json.loads(" ".join(rest[1:]))))
            return
        print("unknown command; type help")


HELP_TEXT = """
Commands:
  devices                 list connected devices
  use <n|id>              select a device
  info                    device information
  screen [fps] [quality]  start screen streaming (view in browser)
  stopscreen              stop screen streaming
  render [seconds] [q]    silent screenshots every N s (0.5-300), view in browser
  renderstop              stop screenshot-render
  camera-render [front|back] [s]
                          camera frames every N s (default 1), view in browser
  camera-renderstop       stop camera-render
  mic-live [seconds]      live microphone to the browser (until stopped)
  mic-stop                stop the microphone
  mic-record [seconds]    record N s (default 5) and save a WAV
  mic-video-live [front|back] [s]
                          camera frames + live microphone (view only)
  mic-video-record [front|back] [seconds]
                          record a real MP4 (camera video + audio) for N s
  search <query> [root]   find files/folders and text (default: all storage)
  tap <x> <y>             tap (normalized 0..1)
  swipe <x1> <y1> <x2> <y2>
  key <name>              home/back/recents/power/volume_up/...
  text <text>             type into the focused field
  shell [--root] [cmd]    interactive shell (no cmd) or run one command
  term [--root]           same as `shell` with no command
  ls [path]               list a directory
  get <remote> [local]    download a file
  put <local> [remote]    upload a file
  shot | screenshot       silent screenshot (saved to downloads/)
  camera [front|back]     camera photo (saved to downloads/)
  loc / notif / sms / contacts / calls / apps
  ring [seconds]          loud find-device siren (0 or no arg: until ring-stop)
  ring-stop               stop the siren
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
"""


# --------------------------------------------------------------------------
# Entry point
# --------------------------------------------------------------------------
def main(argv: Optional[List[str]] = None) -> int:
    global VERBOSE
    p = argparse.ArgumentParser(
        description="VNC Guard controller (Android agent + browser UI).",
        formatter_class=argparse.RawDescriptionHelpFormatter,
        epilog="Examples:\n"
               "  python3 vnc_controll.py --https --port 8443\n"
               "  python3 vnc_controll.py --http --port 8080\n"
               "  python3 vnc_controll.py --tcp --tcp-port 9443\n"
               "  python3 vnc_controll.py --all\n",
    )
    p.add_argument("--password", help="device/controller password (or VNCGUARD_PASSWORD)")
    p.add_argument("--https", action="store_true", help="HTTPS + WebSocket (default)")
    p.add_argument("--http", action="store_true", help="HTTP + WebSocket")
    p.add_argument("--tcp", action="store_true", help="raw TCP")
    p.add_argument("--unified", action="store_true",
                   help="one port that auto-detects HTTPS, HTTP/WebSocket and raw TCP")
    p.add_argument("--all", action="store_true", help="HTTPS + HTTP + TCP + unified")
    p.add_argument("--host", default="0.0.0.0", help="bind address (default 0.0.0.0)")
    p.add_argument("--port", type=int, default=None, help="HTTPS port, or HTTP port if only --http")
    p.add_argument("--https-port", type=int, default=8443, help="HTTPS port (default 8443)")
    p.add_argument("--http-port", type=int, default=8080, help="HTTP port (default 8080)")
    p.add_argument("--tcp-port", type=int, default=9443, help="TCP port (default 9443)")
    p.add_argument("--unified-port", type=int, default=4444,
                   help="unified port (default 4444; 0 picks a free port)")
    p.add_argument("--cert", help="TLS certificate PEM (default: auto self-signed)")
    p.add_argument("--key", help="TLS private key PEM")
    p.add_argument("--data-dir", default=None, help="runtime data directory")
    p.add_argument("--no-terminal", action="store_true", help="do not read terminal commands")
    p.add_argument("--open-browser", action="store_true", help="open the browser UI")
    p.add_argument("--verbose", action="store_true", help="verbose logging")
    args = p.parse_args(argv)
    VERBOSE = bool(args.verbose)

    data_dir = Path(args.data_dir) if args.data_dir else Path(__file__).resolve().parent / "vnc_controll_data"
    data_dir.mkdir(parents=True, exist_ok=True)

    # The password lives on the phone. This PC keeps only the PBKDF2
    # verifier, so a second start needs no --password and no secret is
    # written to disk in a form anyone can read back.
    password = args.password or os.environ.get("VNCGUARD_PASSWORD")
    saved_key = load_saved_auth_key(data_dir)
    if password:
        auth_key = derive_auth_key(password)
        if saved_key and not constant_time_eq(saved_key, auth_key):
            log("warning: this password does not match the saved controller key; "
                "it replaces it for future runs (the old one is kept as "
                "controller-auth.json.bak)", "WARN")
            save_auth_key(data_dir, auth_key)
        elif not saved_key:
            save_auth_key(data_dir, auth_key)
        del password
    elif saved_key:
        auth_key = saved_key
        log("using the saved controller key (the password is not stored here)")
    elif sys.stdin.isatty():
        import getpass
        password = getpass.getpass("Device/controller password: ")
        if not password:
            print("error: password is empty", file=sys.stderr)
            return 2
        if len(password) < 4:
            log("warning: the Android app requires at least 4 characters", "WARN")
        auth_key = derive_auth_key(password)
        del password
        save_auth_key(data_dir, auth_key)
    else:
        print("error: no controller key yet; run once with --password "
              "(or VNCGUARD_PASSWORD) to enrol it", file=sys.stderr)
        return 2

    controller = Controller(auth_key, data_dir)
    log("PBKDF2-HMAC-SHA256 auth key ready (120,000 iterations)")
    try:
        urls = start_servers(controller, args)
    except Exception as e:
        print("error: %s" % e, file=sys.stderr)
        return 1
    # Written only after the ports are ours; start_servers reads the file
    # first to recognise a controller left behind by an earlier run.
    write_pid_file(data_dir)
    print_banner(controller, urls, args)
    if args.open_browser and urls:
        try:
            webbrowser.open(urls[0])
        except Exception:
            pass
    try:
        if sys.stdin.isatty() and not args.no_terminal:
            Terminal(controller).run()
        else:
            while not controller.stop_event.wait(1.0):
                pass
    except KeyboardInterrupt:
        print("")
    finally:
        controller.shutdown()
        remove_pid_file(data_dir)
        log("stopped")
        if _TERMINAL_READER:
            # The terminal reader is a daemon thread parked in input(); on
            # Python 3.14 that keeps the interpreter alive after main()
            # returns. Cleanup is done, so leave without waiting for a key.
            try:
                sys.stdout.flush()
                sys.stderr.flush()
            except Exception:
                pass
            os._exit(0)
    return 0

# --------------------------------------------------------------------------
# Browser UI (single-page, no external assets)
# --------------------------------------------------------------------------
WEB_UI = r"""<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>VNC Guard</title>
<style>
:root{
  --bg:#0d1117; --panel:#161b22; --panel2:#1f2630; --line:#2a3441;
  --text:#d7e0ea; --muted:#8b98a9; --accent:#3fb950; --accent2:#58a6ff;
  --danger:#f85149; --warn:#d29922; --radius:10px;
}
*{box-sizing:border-box}
html,body{height:100%}
body{margin:0;background:var(--bg);color:var(--text);font:14px/1.45 system-ui,-apple-system,"Segoe UI",Roboto,sans-serif;overflow:hidden}
button,input,select,textarea{font:inherit;color:var(--text);background:var(--panel2);border:1px solid var(--line);border-radius:7px;padding:7px 10px;outline:none}
button{cursor:pointer}
button:hover{border-color:#3d4b5c;background:#26303c}
button.primary{background:#1f6feb;border-color:#1f6feb;color:#fff}
button.primary:hover{background:#2b7cf5}
button.danger{color:#ffb4ae;border-color:#5b2a2a}
button.small{padding:3px 7px;font-size:12px}
input:focus,select:focus,textarea:focus{border-color:var(--accent2)}
#app{display:flex;height:100%}
aside{width:264px;min-width:264px;background:var(--panel);border-right:1px solid var(--line);display:flex;flex-direction:column}
.brand{padding:16px 16px 10px;font-weight:700;font-size:18px;letter-spacing:.3px}
.brand span{color:var(--accent)}
.brand small{display:block;color:var(--muted);font-weight:400;font-size:11px;margin-top:2px}
.sidebar-title{padding:10px 16px 6px;color:var(--muted);font-size:11px;text-transform:uppercase;letter-spacing:.8px}
#devices{flex:1;overflow:auto;padding:0 8px 8px}
.device{padding:9px 10px;border:1px solid transparent;border-radius:8px;cursor:pointer;margin-bottom:4px}
.device:hover{background:#1c232d}
.device.active{background:#1c2b22;border-color:#2b5b36}
.device .name{font-weight:600;white-space:nowrap;overflow:hidden;text-overflow:ellipsis}
.device .meta{color:var(--muted);font-size:11px;margin-top:2px;white-space:nowrap;overflow:hidden;text-overflow:ellipsis}
.empty{color:var(--muted);font-size:12px;padding:14px 10px;line-height:1.6}
.status{padding:10px 16px;border-top:1px solid var(--line);font-size:11px;color:var(--muted);display:flex;gap:8px;align-items:center}
.dot{width:8px;height:8px;border-radius:50%;background:var(--danger);display:inline-block}
.dot.on{background:var(--accent)}
main{flex:1;display:flex;flex-direction:column;min-width:0}
header{display:flex;align-items:center;gap:12px;padding:12px 18px;border-bottom:1px solid var(--line);background:var(--panel)}
#title{font-weight:600;min-width:120px;white-space:nowrap;overflow:hidden;text-overflow:ellipsis}
nav{display:flex;gap:4px;flex-wrap:wrap}
.tabbtn{background:transparent;border:1px solid transparent;color:var(--muted);padding:6px 10px}
.tabbtn.active{color:var(--text);background:var(--panel2);border-color:var(--line)}
.quitbtn{background:transparent;border:1px solid #5a2b2b;color:#ff9b9b;padding:6px 10px;margin-left:10px}
.quitbtn:hover{background:#3a1e1e}
#content{flex:1;overflow:auto;padding:16px 18px 28px}
.tab{display:none}
.tab.active{display:block}
.row{display:flex;gap:8px;align-items:center;flex-wrap:wrap}
.spacer{flex:1}
.card{background:var(--panel);border:1px solid var(--line);border-radius:var(--radius);padding:12px;margin-bottom:12px}
.card h3{margin:0 0 10px;font-size:13px;color:var(--muted);text-transform:uppercase;letter-spacing:.7px}
.muted{color:var(--muted)}
.mono{font-family:ui-monospace,SFMono-Regular,Menlo,Consolas,monospace}
pre{background:#0a0e13;border:1px solid var(--line);border-radius:8px;padding:10px;overflow:auto;max-height:380px;white-space:pre-wrap;word-break:break-word}
.screenbox{background:#000;border:1px solid var(--line);border-radius:var(--radius);min-height:280px;display:flex;align-items:center;justify-content:center;overflow:hidden;position:relative;outline:none}
.screenbox:focus{border-color:var(--accent2);box-shadow:0 0 0 1px var(--accent2) inset}
.screenbox.viewonly,.screenbox.viewonly #screenimg{cursor:default}
#screenimg{max-width:100%;max-height:calc(100vh - 300px);display:none;cursor:crosshair;touch-action:none;user-select:none;-webkit-user-drag:none}
#screenhint{font-size:11px;color:var(--muted);margin-top:4px}
#screenplaceholder{color:#6e7681;padding:30px;text-align:center}
#screenmsg{min-height:20px;font-size:12px;color:var(--muted);margin-top:6px}
.controls{display:flex;gap:6px;flex-wrap:wrap;margin-top:10px}
table{width:100%;border-collapse:collapse;font-size:13px}
th,td{text-align:left;padding:7px 8px;border-bottom:1px solid var(--line);vertical-align:top}
th{color:var(--muted);font-weight:600;font-size:11px;text-transform:uppercase;letter-spacing:.5px}
tr:hover td{background:#1a2029}
td.actions{white-space:nowrap}
.grid{display:grid;grid-template-columns:repeat(auto-fit,minmax(220px,1fr));gap:10px}
.kv{display:grid;grid-template-columns:140px 1fr;gap:4px 10px;font-size:13px}
.kv .k{color:var(--muted)}
.badge{display:inline-block;padding:1px 6px;border-radius:20px;background:#212a35;color:var(--muted);font-size:10px;margin-left:4px}
.badge.ok{background:#17351f;color:#7ee787}
.badge.bad{background:#3a1b1b;color:#ffb4ae}
#toast{position:fixed;right:18px;bottom:18px;background:#222c38;border:1px solid var(--line);border-radius:8px;padding:10px 14px;max-width:380px;opacity:0;pointer-events:none;transition:opacity .2s;z-index:50}
#toast.show{opacity:1}
#banner{display:none;margin:0 0 12px;padding:10px 12px;border:1px solid #5b4a1f;background:#2a2413;border-radius:8px;color:#f0d48a}
#eventlog{max-height:150px;overflow:auto;font-size:12px;color:var(--muted)}
#eventlog div{padding:2px 0;border-bottom:1px solid #1c232d}
.tabs2{display:flex;gap:4px;margin-bottom:10px;flex-wrap:wrap}
.tabs2 button{background:transparent;border-color:transparent;color:var(--muted)}
.tabs2 button.active{background:var(--panel2);border-color:var(--line);color:var(--text)}
label.check{display:flex;gap:6px;align-items:center;color:var(--muted);font-size:13px}
input[type=checkbox]{width:16px;height:16px;accent-color:var(--accent)}
.path{font-size:12px;color:var(--muted);word-break:break-all}
.file-row{cursor:default}
.link{color:var(--accent2);cursor:pointer;text-decoration:none}
.link:hover{text-decoration:underline}
.termcard{background:#080c10;border-color:#1e2a33;padding:0;overflow:hidden;
  display:flex;flex-direction:column;flex:1;min-height:0}
#tab-shell.active{display:flex;flex-direction:column;gap:12px;
  height:100%;min-height:260px}
.termout{margin:0;padding:12px;flex:1;min-height:90px;overflow:auto;
  font:13px/1.45 ui-monospace,SFMono-Regular,Menlo,Consolas,monospace;
  color:#d6e2ea;white-space:pre-wrap;word-break:break-word}
.termline{display:flex;align-items:center;gap:8px;border-top:1px solid #1e2a33;
  padding:8px 12px;background:#0b1117;flex:none}
.termprompt{color:#6ee7b7;font:600 13px ui-monospace,monospace;white-space:nowrap;max-width:45%;overflow:hidden;text-overflow:ellipsis}
.termline input{flex:1;background:transparent;border:0;outline:0;color:#e6f1f8;
  font:13px ui-monospace,monospace;padding:2px 0;min-width:0}
.termline input:disabled{color:#7f8c96}
.termline input::placeholder{color:#5d6b76}
#shellstate{font-size:12px}
@media(max-width:820px){
  aside{width:190px;min-width:190px}
  header{align-items:flex-start;flex-direction:column}
  #content{padding:12px}
  .kv{grid-template-columns:110px 1fr}
}
</style>
</head>
<body>
<div id="app">
  <aside>
    <div class="brand">VNC <span>Guard</span><small>remote support console</small></div>
    <div class="sidebar-title">Devices</div>
    <div id="devices"></div>
    <div class="status"><span id="dot" class="dot"></span><span id="status">connecting...</span></div>
  </aside>
  <main>
    <header>
      <div id="title">No device selected</div>
      <nav>
        <button class="tabbtn active" data-tab="screen">Screen</button>
        <button class="tabbtn" data-tab="files">Files</button>
        <button class="tabbtn" data-tab="apps">Apps</button>
        <button class="tabbtn" data-tab="messages">Messages</button>
        <button class="tabbtn" data-tab="device">Device</button>
        <button class="tabbtn" data-tab="shell">Shell</button>
        <button class="tabbtn" data-tab="settings">Settings</button>
        <button class="tabbtn" data-tab="raw">Raw</button>
        <button class="quitbtn" id="btnQuitController" title="Stop the controller; the phone keeps reconnecting">Quit</button>
      </nav>
    </header>
    <div id="content">
      <div id="banner"></div>

      <section class="tab active" id="tab-screen">
        <div class="card">
          <div class="row">
            <button class="primary" id="btnScreenStart">Start screen</button>
            <button id="btnScreenStop">Stop</button>
            <span class="muted">fps</span>
            <select id="fps"><option>2</option><option selected>5</option><option>8</option><option>10</option><option>15</option><option>20</option><option>30</option></select>
            <span class="muted">quality</span>
            <select id="quality"><option>40</option><option selected>60</option><option>75</option><option>90</option></select>
            <span class="muted">width</span>
            <select id="maxw"><option>480</option><option>720</option><option selected>960</option><option>1280</option><option>1920</option></select>
            <span class="spacer"></span>
            <span id="screenstate" class="muted">idle</span>
          </div>
          <div class="row" style="margin-top:6px">
            <span class="muted">Find device</span>
            <input id="findsecs" type="number" min="0" max="86400" step="1" value="10"
                   style="width:80px" title="ring for N seconds (0 = until Stop sound)">
            <span class="muted">s</span>
            <button id="btnfind" title="Ring at full volume, even in silent mode">Ring</button>
            <button id="btnfindstop" title="Stop the find sound">Stop sound</button>
            <span class="spacer"></span>
            <span class="muted">full volume, ignores silent mode; 0 = until Stop sound</span>
          </div>
          <div class="row" style="margin-top:6px">
            <span class="muted">Screenshot render</span>
            <input id="renderint" type="number" min="0.5" max="300" step="0.5" value="1" style="width:90px">
            <span class="muted">seconds</span>
            <button id="btnRenderStart">Start render</button>
            <button id="btnRenderNoClick" title="screen-render-no-click: view only, the mouse cannot tap, swipe or scroll">Start render (no click)</button>
            <button id="btnRenderStop">Stop render</button>
            <span class="spacer"></span>
            <span id="renderstate" class="muted">idle</span>
          </div>
          <div class="row" style="margin-top:6px">
            <span class="muted">Camera render</span>
            <select id="camfacing"><option value="back">back</option><option value="front">front</option></select>
            <input id="camint" type="number" min="0.1" max="86400" step="0.1" value="1" style="width:90px">
            <span class="muted">seconds</span>
            <button id="btnCamStart">Start camera</button>
            <button id="btnCamStop">Stop camera</button>
            <span class="spacer"></span>
            <span id="camstate" class="muted">idle</span>
          </div>
          <div class="row" style="margin-top:6px">
            <span class="muted">Microphone</span>
            <button id="btnMicLive">Listen live</button>
            <button id="btnMicStop">Stop mic</button>
            <input id="micsecs" type="number" min="0.5" max="600" step="0.5" value="5" style="width:80px">
            <span class="muted">s</span>
            <button id="btnMicRecord">Record</button>
            <span class="spacer"></span>
            <span id="micstate" class="muted">idle</span>
          </div>
          <div class="row" style="margin-top:6px">
            <span class="muted">Camera + mic</span>
            <select id="avfacing" title="camera"><option value="back">back</option><option value="front">front</option></select>
            <input id="avint" type="number" min="0.1" max="60" step="0.1" value="1" style="width:70px" title="live camera frame interval (seconds)">
            <span class="muted">s/frame live</span>
            <input id="avsecs" type="number" min="1" max="600" step="1" value="5" style="width:80px" title="recording length in seconds">
            <span class="muted">s record</span>
            <button id="btnAvLive">Live</button>
            <button id="btnAvRecord">Record video</button>
            <button id="btnAvStop">Stop</button>
            <span class="spacer"></span>
            <span id="avstate" class="muted">idle</span>
          </div>
          <div class="row" id="avcard" style="margin-top:6px;display:none">
            <span class="muted">Saved on phone:</span>
            <code id="avphone" class="mono" style="flex:1;overflow:hidden;text-overflow:ellipsis;white-space:nowrap"></code>
            <a id="avdl" class="link" download>Download MP4</a>
          </div>
          <div class="row" id="avplaycard" style="margin-top:6px;display:none">
            <video id="avplay" controls playsinline style="flex:1;max-height:280px;background:#000;border-radius:8px"></video>
          </div>
          <div class="row" id="audiocard" style="margin-top:6px;display:none">
            <audio id="audioplay" controls style="flex:1;min-width:220px;height:34px"></audio>
            <a id="audiodl" class="link" download>Download WAV</a>
          </div>
          <div class="screenbox" id="screenbox" tabindex="0">
            <div id="screenplaceholder">Start screen sharing to see the device.<br><span class="muted">Android asks for consent on the device.</span></div>
            <img id="screenimg" alt="device screen" draggable="false">
          </div>
          <div id="screenhint">Click = tap · drag = swipe · wheel = scroll · right-click = Back · type = keyboard (focus the screen first)</div>
          <div id="screenmsg"></div>
          <div class="controls">
            <button data-key="home">Home</button>
            <button data-key="back">Back</button>
            <button data-key="recents">Recents</button>
            <button data-key="notifications">Notifications</button>
            <button data-key="quick_settings">Quick settings</button>
            <button data-key="power">Power</button>
            <button data-key="volume_up">Vol +</button>
            <button data-key="volume_down">Vol -</button>
            <button data-key="lock">Lock</button>
          </div>
          <div class="controls" style="margin-top:6px">
            <span class="muted">swipe</span>
            <button data-swipe="left">← Left</button>
            <button data-swipe="right">Right →</button>
            <button data-swipe="up">↑ Up</button>
            <button data-swipe="down">↓ Down</button>
            <span class="muted">scroll</span>
            <button data-scroll="1">↑ Scroll up</button>
            <button data-scroll="-1">↓ Scroll down</button>
          </div>
          <div class="row" style="margin-top:8px">
            <input id="textinput" placeholder="Type text into the focused field" style="flex:1;min-width:180px">
            <button id="btnsendtext">Send text</button>
            <button id="btntextback">Backspace</button>
            <button id="btntextenter">Enter</button>
          </div>
          <div class="row" style="margin-top:8px">
            <button id="btnwake">Wake</button>
            <button id="btnclipget">Get clipboard</button>
            <button id="btnclipset">Set clipboard</button>
          </div>
        </div>
      </section>

      <section class="tab" id="tab-files">
        <div class="card">
          <div class="row">
            <input id="searchq" placeholder="Search names or text inside files (e.g. py, invoice, IMG)" style="flex:2;min-width:220px">
            <label class="check"><input id="searchcontent" type="checkbox" checked>inside files</label>
            <input id="searchroot" class="mono" placeholder="root (default: current folder)" style="flex:1;min-width:160px">
            <button id="searchrun" class="primary">Search</button>
            <button id="searchclear">Clear</button>
            <span id="searchinfo" class="muted"></span>
          </div>
        </div>
        <div class="card" id="searchcard" style="display:none;padding:0;overflow:auto">
          <table><thead><tr><th>Match</th><th>Path</th><th>Size</th><th></th></tr></thead><tbody id="searchlist"></tbody></table>
        </div>
        <div class="card">
          <div class="row">
            <button id="fileup">Up</button>
            <input id="filepath" class="mono" style="flex:1;min-width:200px" placeholder="/sdcard/Download">
            <button id="filego">Go</button>
            <button id="filemkdir">New folder</button>
            <label class="primary" style="display:inline-block;padding:7px 10px;border-radius:7px;cursor:pointer">Upload files<input id="fileupload" type="file" multiple style="display:none"></label>
            <label class="primary" style="display:inline-block;padding:7px 10px;border-radius:7px;cursor:pointer">Upload folder<input id="folderupload" type="file" webkitdirectory multiple style="display:none"></label>
            <button id="filezipdir">Download folder</button>
            <button id="filerefresh">Refresh</button>
          </div>
          <div class="path" id="fileinfo"></div>
          <div class="path" id="uploadtarget"></div>
        </div>
        <div class="card" style="padding:0;overflow:auto">
          <table><thead><tr><th>Name</th><th>Size</th><th>Modified</th><th></th></tr></thead><tbody id="filelist"></tbody></table>
        </div>
        <div class="card">
          <h3>Saved on this controller</h3>
          <div id="downloadlist" class="muted">Nothing downloaded yet.</div>
        </div>
      </section>

      <section class="tab" id="tab-apps">
        <div class="card">
          <div class="row">
            <input id="appsearch" placeholder="Filter packages or names" style="flex:1;min-width:180px">
            <button id="apprefresh">Refresh</button>
            <label class="primary" style="display:inline-block;padding:7px 10px;border-radius:7px;cursor:pointer">Install APK<input id="appupload" type="file" accept=".apk" style="display:none"></label>
            <span id="appcount" class="muted"></span>
          </div>
        </div>
        <div class="card" style="padding:0;overflow:auto">
          <table><thead><tr><th>App</th><th>Package</th><th>Version</th><th></th></tr></thead><tbody id="applist"></tbody></table>
        </div>
      </section>

      <section class="tab" id="tab-messages">
        <div class="tabs2">
          <button class="active" data-msg="sms">SMS</button>
          <button data-msg="contacts">Contacts</button>
          <button data-msg="calls">Call log</button>
        </div>
        <div id="msg-sms">
          <div class="card">
            <div class="row">
              <input id="smslimit" type="number" value="50" min="1" max="500" style="width:80px">
              <button id="smsrefresh">Refresh</button>
              <input id="smsto" placeholder="recipient" style="flex:1;min-width:120px">
              <input id="smsbody" placeholder="message" style="flex:2;min-width:160px">
              <button id="smssend" class="primary">Send SMS</button>
            </div>
          </div>
          <div class="card" style="padding:0;overflow:auto"><table><thead><tr><th>From/To</th><th>Message</th><th>Date</th></tr></thead><tbody id="smslist"></tbody></table></div>
        </div>
        <div id="msg-contacts" style="display:none">
          <div class="card"><div class="row"><input id="contactquery" placeholder="Search name or number" style="flex:1"><button id="contactrefresh">Search</button></div></div>
          <div class="card" style="padding:0;overflow:auto"><table><thead><tr><th>Name</th><th>Number</th><th>Type</th></tr></thead><tbody id="contactlist"></tbody></table></div>
        </div>
        <div id="msg-calls" style="display:none">
          <div class="card"><div class="row"><button id="callrefresh">Refresh</button></div></div>
          <div class="card" style="padding:0;overflow:auto"><table><thead><tr><th>Name</th><th>Number</th><th>Type</th><th>Date</th><th>Duration</th></tr></thead><tbody id="calllist"></tbody></table></div>
        </div>
      </section>

      <section class="tab" id="tab-device">
        <div class="grid">
          <div class="card">
            <h3>Quick actions</h3>
            <div class="row">
              <button data-action="wake">Wake</button>
              <button data-action="lock">Lock</button>
              <button data-action="find">Find</button>
              <input id="findsecs2" type="number" min="0" max="86400" step="1" value="10" style="width:70px" title="ring for N seconds (0 = until Stop sound)">
              <span class="muted">s</span>
              <button data-action="find_stop" title="Stop the find sound">Stop sound</button>
              <button data-action="admin_status">Admin</button>
              <button data-action="device_owner">Owner</button>
              <button data-action="device_owner_set" title="Grant device owner (adb or root; the phone must have no accounts)">Become owner</button>
              <button data-action="device_owner_clear" title="Give up device owner">Drop owner</button>
              <button data-action="screenshot">Screenshot</button>
              <button data-action="camera_back">Camera back</button>
              <button data-action="camera_front">Camera front</button>
            </div>
            <div class="row" style="margin-top:8px">
              <button data-settings="accessibility">Accessibility</button>
              <button data-settings="notification_access">Notifications</button>
              <button data-settings="location">Location</button>
              <button data-settings="battery">Battery</button>
              <button data-settings="overlay">Overlay</button>
              <button data-settings="all_files">All files</button>
              <button data-settings="install">Install apps</button>
              <button data-settings="device_admin">Device admin</button>
            </div>
            <div class="row" style="margin-top:8px">
              <button data-action="battery">Battery</button>
              <button data-action="wifi_status">Wi-Fi</button>
              <button data-action="location">Location</button>
              <button data-action="notifications">Notifications</button>
              <button data-action="permissions">Permissions</button>
              <button data-action="logcat">Logcat</button>
            </div>
          </div>
          <div class="card">
            <h3>Volume / brightness</h3>
            <div class="row">
              <button data-action="vol_up">Vol +</button>
              <button data-action="vol_down">Vol -</button>
              <button data-action="vol_mute">Mute</button>
              <input id="vollevel" type="number" min="0" max="30" value="8" style="width:70px">
              <button id="volset">Set volume</button>
            </div>
            <div class="row" style="margin-top:8px">
              <input id="brightness" type="range" min="1" max="255" value="128" style="flex:1">
              <button id="brightset">Set brightness</button>
            </div>
            <div class="row" style="margin-top:8px">
              <button id="clipget2">Clipboard get</button>
              <button id="clipset2">Clipboard set</button>
              <button data-action="notification_send">Test notification</button>
            </div>
          </div>
        </div>
        <div class="card"><h3>Device information</h3><div id="deviceinfo" class="kv"></div></div>
        <div class="card"><h3>Output</h3><pre id="deviceout">No output yet.</pre></div>
        <div class="card" id="deviceimagecard" style="display:none"><h3>Capture</h3><img id="deviceimage" style="max-width:100%;border-radius:8px"></div>
      </section>

      <section class="tab" id="tab-shell">
        <div class="card">
          <div class="row">
            <button id="shellnew" class="primary">New session</button>
            <label class="check"><input id="shellroot" type="checkbox">root</label>
            <button id="shellint" title="Send Ctrl+C (interrupt the running program)">Ctrl+C</button>
            <button id="shellstopjob" title="Terminate the program running in the foreground (Ctrl+Z)">Ctrl+Z stop</button>
            <button id="shellbg" title="Stop it and continue it in the background (Ctrl+B)">Ctrl+B background</button>
            <button id="shelleof" title="Send Ctrl+D (end input)">Ctrl+D</button>
            <button id="shellclear">Clear</button>
            <button id="shelllogcat">Logcat</button>
            <span id="shellstate" class="muted">no session</span>
          </div>
        </div>
        <div class="card termcard">
          <pre id="shellout" class="termout"></pre>
          <div class="termline">
            <span id="shellprompt" class="termprompt">$</span>
            <input id="shellline" class="mono" autocomplete="off" autocapitalize="off"
                   spellcheck="false" placeholder="type a command and press Enter">
          </div>
        </div>
      </section>

      <section class="tab" id="tab-settings">
        <div class="card">
          <h3>Agent servers (max 5)</h3>
          <div id="serverlist"></div>
          <div class="row" style="margin-top:10px">
            <select id="srvtype"><option>https</option><option>http</option><option>tcp</option></select>
            <input id="srvhost" placeholder="host or IP" style="flex:1;min-width:140px">
            <input id="srvport" placeholder="port" style="width:80px">
            <input id="srvpin" placeholder="cert pin (optional)" style="flex:1;min-width:140px">
            <label class="check"><input id="srvinsecure" type="checkbox">allow self-signed</label>
            <button id="srvadd" class="primary">Add</button>
          </div>
          <div class="muted" style="margin-top:8px">The app connects out to these servers. HTTPS is preferred; HTTP/TCP use AES-GCM on top of the transport.</div>
        </div>
        <div class="grid">
          <div class="card">
            <h3>Password</h3>
            <div class="row"><input id="pwold" type="password" placeholder="current password" style="flex:1"><input id="pwnew" type="password" placeholder="new password" style="flex:1"><button id="pwchange" class="primary">Change</button></div>
            <div class="muted" style="margin-top:8px">Changing it also updates this controller. Links reconnect automatically.</div>
          </div>
          <div class="card">
            <h3>Stealth</h3>
            <div class="row">
              <label class="check"><input id="sethide" type="checkbox">hide launcher icon</label>
              <button id="applyhide">Apply</button>
            </div>
            <div class="row" style="margin-top:8px">
              <label class="check"><input id="setstealth" type="checkbox">stealth notification</label>
              <button id="applystealth">Apply</button>
            </div>
            <div class="row" style="margin-top:8px">
              <label class="check"><input id="setguard" type="checkbox">uninstall guard</label>
              <button id="applyguard">Apply</button>
            </div>
            <div class="muted" style="margin-top:8px">Hidden icon: dial *#*#8422#*#* on the device to reopen setup.</div>
          </div>
          <div class="card">
            <h3>Agent</h3>
            <div class="row"><button id="agentrestart">Restart</button><button id="agentstop" class="danger">Stop</button><button id="agentinfo">Info</button></div>
            <div class="muted" style="margin-top:8px">Stopping the agent requires reopening the app or rebooting (if auto-start is on).</div>
          </div>
        </div>
      </section>

      <section class="tab" id="tab-raw">
        <div class="card">
          <h3>Arbitrary command</h3>
          <div class="row">
            <input id="rawcmd" placeholder="command name, e.g. info" style="flex:1">
            <button id="rawrun" class="primary">Run</button>
          </div>
          <textarea id="rawargs" class="mono" style="width:100%;height:120px;margin-top:8px">{"limit": 20}</textarea>
          <pre id="rawout" style="margin-top:10px">No output yet.</pre>
        </div>
        <div class="card">
          <h3>Events</h3>
          <div id="eventlog"></div>
        </div>
      </section>
    </div>
  </main>
</div>
<div id="toast"></div>
<script>
const S={ws:null,devices:[],selected:null,tab:'screen',filesPath:'',apps:[],screenOn:false,control:false,renderViewOnly:false,msgTab:'sms',servers:[],busy:0,rawName:null,screenUrl:null,stopped:false,downloads:[],paths:{},shell:{on:false,id:'',text:'',hist:[],pos:0,render:0,pending:'',pty:false}};
const $=s=>document.querySelector(s);
function esc(v){return String(v==null?'':v).replace(/[&<>"']/g,c=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]));}
function fmtSize(n){n=Number(n)||0;if(n<1024)return n+' B';const u=['KB','MB','GB','TB'];let i=-1;while(n>=1024&&i<u.length-1){n/=1024;i++;}return n.toFixed(1)+' '+u[i];}
function fmtDate(ms){if(!ms)return '';try{return new Date(Number(ms)).toLocaleString();}catch(e){return '';}}
function toast(msg){const t=$('#toast');t.textContent=msg;t.classList.add('show');clearTimeout(toast._t);toast._t=setTimeout(()=>t.classList.remove('show'),3500);}
function send(o){if(S.ws&&S.ws.readyState===1)S.ws.send(JSON.stringify(o));else toast('controller is not connected');}
function agent(name,args){if(!S.selected){toast('Select a device first');return;}send({cmd:'agent',name:name,args:args||{}});}
function defaultDir(){return S.filesPath||'/sdcard/Download';}
function joinPath(dir,name){dir=String(dir||'').replace(/\/+$/,'');return dir?dir+'/'+name:'/'+name;}
function parentPath(p){p=String(p||'/sdcard/Download').replace(/\/+$/,'');const i=p.lastIndexOf('/');return i<=0?'/':p.slice(0,i);}
function selectDevice(id){S.selected=id;S.screenOn=false;S.filesPath='';if(S.screenUrl){URL.revokeObjectURL(S.screenUrl);S.screenUrl=null;}S.shell.on=false;S.shell.id='';S.shell.text='';S.shell.pending='';$('#shellout').textContent='';$('#shellstate').textContent='no session';$('#screenimg').style.display='none';$('#screenplaceholder').style.display='block';$('#screenstate').textContent='idle';$('#camstate').textContent='idle';$('#micstate').textContent='idle';$('#deviceout').textContent='';$('#filepath').value='';$('#fileinfo').textContent='';$('#uploadtarget').textContent='';$('#filelist').innerHTML='';$('#searchlist').innerHTML='';$('#searchcard').style.display='none';$('#searchinfo').textContent='';$('#applist').innerHTML='';$('#rawout').textContent='No output yet.';S.rawName=null;S.control=false;S.renderViewOnly=false;setControl(false);$('#avstate').textContent='idle';$('#avcard').style.display='none';$('#avplaycard').style.display='none';send({cmd:'select',device:id});updateHeader();}
function updateHeader(){const d=S.devices.find(x=>x.id===S.selected);$('#title').textContent=d?(d.name||d.model||d.id):'No device selected';}
function setStatus(ok,text){$('#dot').className='dot'+(ok?' on':'');$('#status').textContent=text;}
function connect(){
  if(S.stopped)return;
  const proto=location.protocol==='https:'?'wss':'ws';
  S.ws=new WebSocket(proto+'://'+location.host+'/ui');
  S.ws.binaryType='arraybuffer';
  S.ws.onopen=()=>{setStatus(true,'controller connected');send({cmd:'devices'});fetch('/paths').then(r=>r.json()).then(j=>{S.paths=j||{};}).catch(()=>{});};
  S.ws.onclose=()=>{setStatus(false,'reconnecting...');if(!S.stopped)setTimeout(connect,2000);};
  S.ws.onerror=()=>{setStatus(false,'connection error');};
  S.ws.onmessage=ev=>{
    if(typeof ev.data!=='string'){
      const b=new Uint8Array(ev.data);if(!b.length)return;
      if(b[0]===2)handleScreenFrame(b);
      else if(b[0]===3)handleAudioFrame(b);
      return;
    }
    let m;try{m=JSON.parse(ev.data);}catch(e){return;}handle(m);
  };
}
function handleScreenFrame(b){
  if(b.length<22)return;
  const dv=new DataView(b.buffer,b.byteOffset,b.byteLength);
  const seq=dv.getUint32(1),w=dv.getUint32(5),h=dv.getUint32(9);
  const jpeg=b.subarray(21);
  if(!jpeg.length)return;
  const blob=new Blob([jpeg],{type:'image/jpeg'});
  const img=$('#screenimg');
  if(S.screenUrl)URL.revokeObjectURL(S.screenUrl);
  S.screenUrl=URL.createObjectURL(blob);
  img.onload=()=>{img.style.display='block';$('#screenplaceholder').style.display='none';};
  img.onerror=()=>{};
  img.src=S.screenUrl;
  S.screenOn=true;$('#screenstate').textContent=w+'x'+h+' #'+seq;
}
let actx=null,playAt=0;
function ensureAudio(){
  try{
    if(!actx)actx=new (window.AudioContext||window.webkitAudioContext)();
    if(actx.state==='suspended')actx.resume();
    return true;
  }catch(e){toast('This browser cannot play audio');return false;}
}
function handleAudioFrame(b){
  if(!actx||b.length<7)return;
  const rate=(b[1]<<8)|b[2];
  const pcm=b.subarray(5);
  const n=Math.floor(pcm.length/2);
  if(!n)return;
  const buf=actx.createBuffer(1,n,rate);
  const out=buf.getChannelData(0);
  const dv=new DataView(pcm.buffer,pcm.byteOffset,pcm.byteLength);
  let peak=0;
  for(let i=0;i<n;i++){
    const v=dv.getInt16(i*2,true)/32768;
    out[i]=v;const a=v<0?-v:v;if(a>peak)peak=a;
  }
  const src=actx.createBufferSource();src.buffer=buf;src.connect(actx.destination);
  const t=Math.max(actx.currentTime+0.03,playAt);
  src.start(t);playAt=t+buf.duration;
  if(playAt-actx.currentTime>1.2)playAt=actx.currentTime+0.05;
  const el=$('#micstate');
  if(el)el.textContent='live · level '+Math.round(peak*100)+'%';
}
function setControl(on){
  S.control=!!on;
  const h=$('#screenhint');
  if(h)h.textContent=on
    ?'Click = tap · drag = swipe · wheel = scroll · right-click = Back · type = keyboard (focus the screen first)'
    :'View only — mouse and keyboard do not control the phone. Start screen or screen render to take control.';
  const box=$('#screenbox');
  if(box)box.classList.toggle('viewonly',!on);
}
function canControl(){
  if(!S.selected){toast('Select a device first');return false;}
  if(!S.control){toast('View only — start screen or screen render to control the phone');return false;}
  return true;
}
function handle(m){
  if(m.type==='devices'){
    S.devices=m.devices||[];renderDevices();
    if(!S.selected||!S.devices.some(d=>d.id===S.selected)){
      if(S.devices.length)selectDevice(S.devices[0].id);else{S.selected=null;updateHeader();}
    }else updateHeader();
  }else if(m.type==='selected'){S.selected=m.device;updateHeader();renderDevices();}
  else if(m.type==='screen'){
    if(m.device!==S.selected)return;
    const img=$('#screenimg');
    img.onload=()=>{img.style.display='block';$('#screenplaceholder').style.display='none';};
    img.src='data:image/jpeg;base64,'+m.jpeg;
    S.screenOn=true;$('#screenstate').textContent=m.w+'x'+m.h+' #'+m.seq;
  }else if(m.type==='screen_state'){
    S.screenOn=!!m.on;$('#screenstate').textContent=m.on?'streaming':'idle';
    setControl(!!m.on);
    if(!m.on){$('#screenimg').style.display='none';$('#screenplaceholder').style.display='block';}
    else{try{$('#screenbox').focus({preventScroll:true});}catch(e){}}
  }
  else if(m.type==='render_state'){
    const secs=(m.interval_ms||1000)/1000;
    if(m.mode==='camera'){
      $('#camstate').textContent=m.on?('running · '+(m.facing||'camera')+' every '+secs+' s'):'idle';
      S.renderViewOnly=false;
      setControl(false);           // camera render is view only
    }else{
      if(typeof m.view_only==='boolean')S.renderViewOnly=m.view_only;
      $('#renderstate').textContent=m.on
        ?('every '+secs+' s'+(S.renderViewOnly?' · view only':'')):'idle';
      setControl(!!m.on && !S.renderViewOnly);
    }
    if(m.on&&S.control){try{$('#screenbox').focus({preventScroll:true});}catch(e){}}
  }
  else if(m.type==='audio_state'){
    $('#micstate').textContent=m.on?('live'+(m.mode?(' · '+m.mode):'')):'idle';
    if(m.on)setControl(false);     // live microphone/camera is view only
    if(!m.on)playAt=0;
  }
  else if(m.type==='stream'){
    if(m.name==='shell'){termWrite(m.text||'');}
    else if(m.name==='upex'){const o=$('#rawout');if(o.textContent==='running...'||o.textContent==='No output yet.')o.textContent='';o.textContent+=m.text;o.scrollTop=o.scrollHeight;}
  }
  else if(m.type==='result'){onResult(m);}
  else if(m.type==='event'){onEvent(m);}
  else if(m.type==='bye'){S.stopped=true;setStatus(false,m.reason||'controller stopped');toast('controller stopped; the phone keeps reconnecting');}
  else if(m.type==='log'){addEvent(m.text);}
}
function afterSuccess(name){
  if(name==='file_mkdir'||name==='file_delete'||name==='file_rename'){loadFiles(S.filesPath);}
  else if(name==='server_add'){$('#srvhost').value='';$('#srvport').value='';$('#srvpin').value='';$('#srvinsecure').checked=false;agent('servers');}
  else if(name==='server_toggle'||name==='server_remove'){agent('servers');}
  else if(name==='app_install'||name==='app_uninstall'){agent('apps',{limit:2000});}
  else if(name==='icon'||name==='stealth'||name==='guard'){agent('info');}
  else if(name==='password'){toast('Password changed');}
}
function onResult(m){
  const name=m.name,data=m.data,isRaw=(name===S.rawName);
  if(!m.ok){
    if(isRaw){$('#rawout').textContent='Error: '+(m.error||'command failed');S.rawName=null;}
    if(name&&name.indexOf('shell')===0&&name!=='shell_signal'){
      $('#shellstate').textContent='error';S.shell.on=false;termWrite('\n['+(m.error||'shell error')+']\n');
    }
    if(name==='shell_signal'){toast('Shell: '+(m.error||'signal failed'));return;}
    if(name==='screen_start'&&data&&data.needs_consent){
      showBanner('Screen capture needs consent. Open VNC Guard on the device and grant screen sharing, then press Start screen again.');
      $('#screenmsg').textContent=m.error||'screen start failed';
    }else if(!isRaw&&name!=='input'){toast((name||'command')+' failed: '+(m.error||'error'));}
    if(name==='screen_start'&&!isRaw)$('#screenmsg').textContent=m.error||'screen start failed';
    return;
  }
  if(isRaw){
    if(name==='upex'){$('#rawout').textContent+='\n[exit '+(data&&data.exit!=null?data.exit:'?')+']\n';}
    else {$('#rawout').textContent=JSON.stringify(data,null,2);}
    S.rawName=null;
    afterSuccess(name);
    return;
  }
  if(name==='info'){renderInfo(data);}
  else if(name==='file_list'){renderFiles(data);}
  else if(name==='file_search'){renderSearch(data);}
  else if(name==='apps'){S.apps=(data&&data.apps)||[];renderApps();}
  else if(name==='sms'){renderSms(data);}
  else if(name==='contacts'){renderContacts(data);}
  else if(name==='calls'){renderCalls(data);}
  else if(name==='screenshot'||name==='camera'){showCapture(data);}
  else if(name==='mic_record'){showAudio(data);}
  else if(name==='mic_video_start'){
    if(data&&data.audio)showAudio(data.audio);
    if(data&&data.live)$('#avstate').textContent='live · camera + mic'+
      (data.camera&&data.camera.facing?(' · '+data.camera.facing):'');
  }
  else if(name==='mic_video_record'){
    if(data&&data.path){
      const mb=((data.size||0)/1048576).toFixed(2);
      $('#avstate').textContent='saved · '+(data.seconds||'?')+' s · '+mb+' MB';
      $('#avphone').textContent=data.path;
      $('#avcard').style.display='flex';
      if(data.url){
        $('#avplay').src=data.url;
        $('#avdl').href=data.url;
        $('#avdl').textContent='Download MP4 ('+mb+' MB)';
        $('#avplaycard').style.display='flex';
      }
      if(data.save_error)toast('Video is on the phone only: '+data.save_error);
    }else if(data&&data.error){toast('Recording: '+data.error);}
  }
  else if(name==='servers'){renderServers(data);}
  else if(name==='device_owner_set'){
    if(data&&data.ok){
      toast(data.already?'Already the device owner':'This app is now the device owner');
      setDeviceOut(data);
    }else if(data&&data.command){
      toast('Needs adb or root — command in the panel');
      setDeviceOut(data);
    }else{
      toast('Device owner: '+((data&&data.error)||'failed'));
      setDeviceOut(data);
    }
  }
  else if(name==='device_owner_clear'){
    toast(data&&data.ok?'Device owner removed':'Could not remove: '+((data&&data.error)||'?'));
    setDeviceOut(data);
  }
  else if(name==='download'){onDownload(data);}
  else if(name==='shell'){termWrite('\n[exit '+(data&&data.exit!=null?data.exit:'?')+']\n');}
  else if(name==='shell_open'){showShell(data);}
  else if(name==='shell_close'){S.shell.on=false;$('#shellstate').textContent='closed';}
  else if(name==='shell_signal'){
    if(data&&data.terminated)toast('Terminated the running program');
    else if(data&&data.background)toast('Running in the background — the prompt is back');
  }
  else if(name==='location'){renderLocation(data);}
  else if(name==='notifications'){renderNotifications(data);}
  else if(name==='screen_start'){$('#screenmsg').textContent='Screen started'+(data&&data.already?' (already running)':'');}
  else if(name==='screen_stop'){$('#screenmsg').textContent='Screen stopped';}
  else if(name==='input'||name==='wake'||name==='find'||name==='clipboard_set'||
          name==='volume'||name==='brightness'||name==='file_mkdir'||name==='file_delete'||
          name==='file_rename'||name==='app_open'||name==='app_force_stop'||name==='app_uninstall'||
          name==='app_install'||name==='server_add'||name==='server_toggle'||name==='server_remove'||
          name==='icon'||name==='stealth'||name==='guard'||name==='password'||name==='restart'||name==='stop'||
          name==='camera_render_start'||name==='camera_render_stop'||name==='mic_live_start'||
          name==='mic_stop'||name==='mic_video_stop'||name==='render_start'||name==='render_stop'||
          name==='find_stop'){
    // Side-effect commands: no JSON dump over the main device panel.
  }
  else {setDeviceOut(data);}
  afterSuccess(name);
}
function showBanner(text){const b=$('#banner');b.textContent=text;b.style.display='block';setTimeout(()=>{b.style.display='none';},12000);}
function addEvent(text){const e=$('#eventlog');const d=document.createElement('div');d.textContent='['+new Date().toLocaleTimeString()+'] '+text;e.prepend(d);while(e.children.length>80)e.lastChild.remove();}
function onEvent(m){
  if(m.event==='shell'){
    if(m.device===S.selected&&m.data)termWrite(m.data.text||'');
    return;
  }
  if(m.event==='shell_state'){
    if(m.device!==S.selected||!m.data)return;
    const on=!!m.data.on;
    S.shell.on=on;
    const inp=$('#shellline');
    if(on)$('#shellstate').textContent='session '+(m.data.session||'');
    else if(m.data.gone){$('#shellstate').textContent='offline';termWrite('\n[device disconnected]\n');}
    else{
      $('#shellstate').textContent='ended'+(m.data.exit!=null?(' (exit '+m.data.exit+')'):'');
      termWrite('\n[session ended'+(m.data.exit!=null?(' — exit '+m.data.exit):'')
        +' — press Enter to start a new session]\n');
      const pp=$('#shellprompt');if(pp)pp.textContent='$';
      if(inp){inp.disabled=false;
        inp.placeholder='session ended — press Enter to start a new one';}
    }
    return;
  }
  addEvent(m.event+(m.data?': '+JSON.stringify(m.data).slice(0,300):''));
  if(m.event==='needs_consent'){S.screenOn=false;$('#screenstate').textContent='idle';showBanner('The device needs screen capture consent. Open VNC Guard on the device and grant it.');}
  if(m.event==='sms'&&S.msgTab==='sms')loadSms();
  if(m.event==='notification'&&S.tab==='device')loadNotifications();
  if(m.event==='audio_state'&&m.data){
    $('#micstate').textContent=m.data.on?('live'+(m.data.mode?(' · '+m.data.mode):'')):'idle';
    if(!m.data.on)playAt=0;
  }
  if(m.event==='av_state'&&m.data){
    $('#avstate').textContent=m.data.on
      ?((m.data.seconds?'recording':'live')+(m.data.facing?(' · '+m.data.facing):'')+(m.data.seconds?(' · '+m.data.seconds+' s'):''))
      :'idle';
    if(m.data.on)setControl(false);
  }
}
function onDownload(data){
  if(!data)return;
  if(data.status==='zipping'){toast('Zipping '+data.path+' on the phone...');return;}
  if(data.status==='started'){toast('Downloading to '+(data.path||'the controller'));return;}
  if(data.folder){toast('Folder saved to '+data.folder+' ('+(data.files||0)+' files)');addDownload(data.folder,'','folder');return;}
  if(data.status==='done'&&data.path){toast('Saved on controller: '+data.path);addDownload(data.path,'','file');return;}
  if(data.url){
    toast('Saved on controller: '+data.path);
    addDownload(data.path,data.url,'file');
    const a=document.createElement('a');a.href=data.url;a.download='';document.body.appendChild(a);a.click();a.remove();
  }
}
function addDownload(path,url,kind){
  if(path)S.downloads.unshift({path:path,url:url||'',kind:kind||'file'});
  S.downloads=S.downloads.slice(0,30);
  const box=$('#downloadlist');if(!box)return;
  if(!S.downloads.length){box.textContent='Nothing downloaded yet.';return;}
  box.innerHTML='';
  S.downloads.forEach(d=>{
    const row=document.createElement('div');row.className='path';
    if(d.url){const a=document.createElement('a');a.className='link';a.href=d.url;a.textContent=d.path;a.download='';row.appendChild(a);}
    else row.textContent=d.path;
    box.appendChild(row);
  });
}
function showAudio(a){
  if(!a)return;
  if(a.error||a.save_error){toast('Audio: '+(a.error||a.save_error));return;}
  if(!a.url)return;
  $('#audiocard').style.display='flex';
  const p=$('#audioplay');p.src=a.url;
  const d=$('#audiodl');d.href=a.url;d.setAttribute('download',a.name||'recording.wav');
  toast('Recording saved on controller: '+(a.local||a.path||a.url));
  addDownload(a.local||a.path,a.url,'wav');
}
function renderSearch(d){
  const card=$('#searchcard'),tb=$('#searchlist');
  if(!d||d.ok===false){toast('Search failed: '+((d&&d.error)||'error'));$('#searchinfo').textContent='failed';return;}
  tb.innerHTML='';
  const list=d.results||[];
  $('#searchinfo').textContent=list.length+' match(es) · '+(d.files||0)+' files · '+(((d.elapsed_ms||0)/1000).toFixed(1))+'s'+(d.truncated?' (truncated)':'');
  card.style.display='block';
  list.forEach(r=>{
    const tr=document.createElement('tr');
    const m=document.createElement('td');m.textContent=r.dir?'dir':(r.kind==='content'?('line '+r.line):'file');
    if(r.snippet)m.title=r.snippet;
    const p=document.createElement('td');p.className='mono';p.textContent=r.path;
    const s=document.createElement('td');s.textContent=r.dir?'':fmtSize(r.size);
    const act=document.createElement('td');act.className='actions';
    const open=document.createElement('button');open.className='small';open.textContent=r.dir?'Open':'Folder';
    open.onclick=()=>loadFiles(r.dir?r.path:parentPath(r.path));
    act.appendChild(open);
    if(!r.dir){const dl=document.createElement('button');dl.className='small';dl.textContent='Download';dl.onclick=()=>downloadFile(r.path);act.appendChild(dl);}
    tr.appendChild(m);tr.appendChild(p);tr.appendChild(s);tr.appendChild(act);tb.appendChild(tr);
  });
}
function renderDevices(){
  const box=$('#devices');box.innerHTML='';
  if(!S.devices.length){box.innerHTML='<div class="empty">No devices connected.<br>Set this controller as a server in VNC Guard.</div>';return;}
  S.devices.forEach(d=>{
    const el=document.createElement('div');el.className='device'+(d.id===S.selected?' active':'');
    el.innerHTML='<div class="name">'+esc(d.name||d.model||'Android')+'</div><div class="meta">'+esc(d.transport||'')+' · Android '+esc(d.android||'?')+' · '+esc((d.ips&&d.ips[0])||d.id)+'</div>';
    el.onclick=()=>selectDevice(d.id);box.appendChild(el);
  });
}
function setDeviceOut(data){
  $('#deviceout').textContent=JSON.stringify(data,null,2);
  if(S.tab==='device')$('#deviceout').scrollIntoView({block:'nearest'});
}
function renderInfo(d){
  if(!d)return;const box=$('#deviceinfo');box.innerHTML='';
  const add=(k,v)=>{const a=document.createElement('div');a.className='k';a.textContent=k;const b=document.createElement('div');b.textContent=v==null?'':String(v);box.appendChild(a);box.appendChild(b);};
  add('Name',d.name);add('Model',d.manufacturer+' '+d.model);add('Android',d.android+' (SDK '+d.sdk+')');
  add('Root',d.root?'yes':'no');add('Device admin',d.admin?'yes':'no');add('Accessibility',d.accessibility?'yes':'no');
  add('Notification access',d.notification_access?'yes':'no');add('All files',d.all_files?'yes':'no');
  add('IP addresses',(d.ips||[]).join(', '));add('Uptime',Math.round((d.uptime||0)/60)+' min');
  if(d.battery)add('Battery',(d.battery.level!=null?d.battery.level+'%':'?')+' · '+(d.battery.temperature!=null?d.battery.temperature+'°C':''));
  if(d.storage)add('Storage',fmtSize((d.storage.total||0)-(d.storage.free||0))+' used / '+fmtSize(d.storage.total||0));
  if(d.screen)add('Screen',d.screen.w+'x'+d.screen.h+' · rotation '+d.screen.rotation);
  if(d.network)add('Network',(d.network.type||'')+(d.network.wifi?' · '+d.network.wifi:''));
}
function renderFiles(d){
  if(!d)return;S.filesPath=d.path||'';$('#filepath').value=S.filesPath;$('#fileinfo').textContent=S.filesPath+' · '+((d.entries||[]).length)+' entries';
  $('#uploadtarget').textContent=S.filesPath?('Uploads go to: '+S.filesPath):'Uploads go to: /sdcard/Download';
  const tb=$('#filelist');tb.innerHTML='';
  (d.entries||[]).forEach(e=>{
    const tr=document.createElement('tr');tr.className='file-row';
    const name=document.createElement('td');
    const a=document.createElement('span');a.className='link';a.textContent=e.name;a.onclick=()=>{if(e.dir)loadFiles(e.path);else downloadFile(e.path);};
    name.appendChild(a);if(e.dir)name.insertAdjacentHTML('beforeend',' <span class="badge">dir</span>');
    const size=document.createElement('td');size.textContent=e.dir?'':fmtSize(e.size);
    const mod=document.createElement('td');mod.textContent=fmtDate(e.mtime);
    const act=document.createElement('td');act.className='actions';
    if(!e.dir){const b=document.createElement('button');b.className='small';b.textContent='Download';b.onclick=()=>downloadFile(e.path);act.appendChild(b);}
    else{const z=document.createElement('button');z.className='small';z.textContent='Zip';z.onclick=()=>downloadFolder(e.path);act.appendChild(z);}
    const r=document.createElement('button');r.className='small';r.textContent='Rename';r.onclick=()=>{const to=prompt('New path',e.path);if(to)agent('file_rename',{from:e.path,to:to});};act.appendChild(r);
    const x=document.createElement('button');x.className='small danger';x.textContent='Delete';x.onclick=()=>{if(confirm('Delete '+e.path+'?'))agent('file_delete',{path:e.path,recursive:true,confirm:true});};act.appendChild(x);
    tr.appendChild(name);tr.appendChild(size);tr.appendChild(mod);tr.appendChild(act);tb.appendChild(tr);
  });
}
function loadFiles(path){agent('file_list',{path:path||'',limit:3000});}
function downloadFile(path){send({cmd:'download',path:path});}
function downloadFolder(src){
  if(!S.selected)return toast('Select a device first');
  src=src||S.filesPath||'/sdcard/Download';
  const base=(String(src).replace(/\/+$/,'').split('/').pop()||'folder');
  const dev=S.devices.find(d=>d.id===S.selected)||{};
  const root=(S.paths&&S.paths.downloads)||'vnc_controll_data/downloads';
  const safe=String(dev.id||'device').replace(/[^A-Za-z0-9._-]+/g,'_').slice(0,24);
  const def=joinPath(joinPath(root,safe),base);
  const dest=prompt('Save the folder on the controller at:\n(cancel = download it as a zip instead)',def);
  if(dest===null)return send({cmd:'download',path:src,zip:true});
  send({cmd:'download',path:src,zip:true,dest:dest});
}
async function uploadFiles(files){
  if(!S.selected)return toast('Select a device first');
  const base=defaultDir();
  const list=Array.from(files||[]);
  if(!list.length)return;
  const total=list.length;let done=0,failed=0;
  $('#fileinfo').textContent='Uploading 0/'+total+' to '+base+'...';
  const worker=async()=>{
    while(list.length){
      const f=list.shift();
      const rel=f.webkitRelativePath||f.name;
      const path=joinPath(base,rel);
      try{
        const r=await fetch('/upload?device='+encodeURIComponent(S.selected)+
          '&path='+encodeURIComponent(path)+'&name='+encodeURIComponent(f.name),
          {method:'POST',body:f});
        const j=await r.json();
        if(!j.ok)throw new Error(j.error||'upload failed');
      }catch(err){failed++;toast('Upload failed: '+rel+' — '+(err.message||err));}
      done++;
      $('#fileinfo').textContent='Uploading '+done+'/'+total+' to '+base+'...';
    }
  };
  await Promise.all([worker(),worker(),worker()]);
  toast('Uploaded '+done+' file(s) to '+base+(failed?', '+failed+' failed':''));
  loadFiles(S.filesPath);
}
function renderApps(){
  const q=($('#appsearch').value||'').toLowerCase();const tb=$('#applist');tb.innerHTML='';
  const list=S.apps.filter(a=>!q||(a.package||'').toLowerCase().includes(q)||(a.label||'').toLowerCase().includes(q));
  $('#appcount').textContent=list.length+' / '+S.apps.length;
  list.slice(0,1200).forEach(a=>{
    const tr=document.createElement('tr');
    const n=document.createElement('td');n.textContent=a.label||'';if(a.system)n.insertAdjacentHTML('beforeend',' <span class="badge">system</span>');
    const p=document.createElement('td');p.className='mono';p.textContent=a.package||'';
    const v=document.createElement('td');v.textContent=a.version||'';
    const act=document.createElement('td');act.className='actions';
    const open=document.createElement('button');open.className='small';open.textContent='Open';open.onclick=()=>agent('app_open',{package:a.package});act.appendChild(open);
    const stop=document.createElement('button');stop.className='small';stop.textContent='Stop';stop.onclick=()=>agent('app_force_stop',{package:a.package});act.appendChild(stop);
    const info=document.createElement('button');info.className='small';info.textContent='Info';info.onclick=()=>agent('app_details',{package:a.package});act.appendChild(info);
    if(!a.system){const un=document.createElement('button');un.className='small danger';un.textContent='Uninstall';un.onclick=()=>{if(confirm('Uninstall '+a.package+'?'))agent('app_uninstall',{package:a.package});};act.appendChild(un);}
    tr.appendChild(n);tr.appendChild(p);tr.appendChild(v);tr.appendChild(act);tb.appendChild(tr);
  });
}
function renderSms(d){
  const tb=$('#smslist');tb.innerHTML='';
  ((d&&d.messages)||[]).forEach(m=>{
    const tr=document.createElement('tr');
    const a=document.createElement('td');a.textContent=m.address||'';
    const b=document.createElement('td');b.textContent=m.body||'';
    const c=document.createElement('td');c.textContent=fmtDate(m.date);
    tr.appendChild(a);tr.appendChild(b);tr.appendChild(c);tb.appendChild(tr);
  });
}
function renderContacts(d){
  const tb=$('#contactlist');tb.innerHTML='';
  ((d&&d.contacts)||[]).forEach(c=>{
    const tr=document.createElement('tr');
    const n=document.createElement('td');n.textContent=c.name||'';
    const p=document.createElement('td');const a=document.createElement('span');a.className='link';a.textContent=c.number||'';a.onclick=()=>{$('#smsto').value=c.number||'';showMsgTab('sms');};p.appendChild(a);
    const t=document.createElement('td');t.textContent=c.label||c.type||'';
    tr.appendChild(n);tr.appendChild(p);tr.appendChild(t);tb.appendChild(tr);
  });
}
function renderCalls(d){
  const tb=$('#calllist');tb.innerHTML='';
  ((d&&d.calls)||[]).forEach(c=>{
    const tr=document.createElement('tr');
    [c.name||'',c.number||'',c.type_name||'',fmtDate(c.date),String(c.duration||0)+'s'].forEach(v=>{const td=document.createElement('td');td.textContent=v;tr.appendChild(td);});
    tb.appendChild(tr);
  });
}
function renderNotifications(d){
  const list=(d&&d.notifications)||[];
  const box=$('#deviceout');box.innerHTML='';
  if(!list.length){box.textContent='No notifications.';return;}
  const table=document.createElement('table');
  const head=document.createElement('thead');
  head.innerHTML='<tr><th>App</th><th>Title</th><th>Text</th><th></th></tr>';
  table.appendChild(head);
  const tb=document.createElement('tbody');
  list.forEach(n=>{
    const tr=document.createElement('tr');
    [n.app||n.package||'',n.title||'',n.text||''].forEach(v=>{const td=document.createElement('td');td.textContent=v;tr.appendChild(td);});
    const act=document.createElement('td');act.className='actions';
    const b=document.createElement('button');b.className='small';b.textContent='Dismiss';
    b.onclick=()=>dismissNotif(n.key||'');
    act.appendChild(b);tr.appendChild(act);tb.appendChild(tr);
  });
  table.appendChild(tb);box.appendChild(table);
}
function dismissNotif(key){agent('notification_dismiss',{key:key});}
function renderLocation(d){
  if(!d)return;
  let html='<div class="kv">';
  html+='<div class="k">Latitude</div><div>'+esc(d.lat)+'</div><div class="k">Longitude</div><div>'+esc(d.lon)+'</div><div class="k">Accuracy</div><div>'+esc(d.accuracy)+' m</div><div class="k">Provider</div><div>'+esc(d.provider||'')+'</div><div class="k">Age</div><div>'+esc(d.age_ms)+' ms</div>';
  html+='</div>';
  if(d.lat!=null&&d.lon!=null)html+='<p><a class="link" target="_blank" rel="noopener" href="https://www.google.com/maps?q='+encodeURIComponent(d.lat+','+d.lon)+'">Open in maps</a></p>';
  $('#deviceout').innerHTML=html;
}
function showCapture(d){
  const raw=d&&(d.jpeg_b64||d.png_b64);if(!raw){setDeviceOut(d);return;}
  const img=$('#deviceimage');img.src='data:'+(d.jpeg_b64?'image/jpeg':'image/png')+';base64,'+raw;$('#deviceimagecard').style.display='block';$('#deviceout').textContent='Capture '+(d.w||'')+'x'+(d.h||'');
}
function renderServers(d){
  S.servers=(d&&d.servers)||[];const box=$('#serverlist');box.innerHTML='';
  if(!S.servers.length){box.innerHTML='<div class="muted">No servers configured.</div>';return;}
  S.servers.forEach(s=>{
    const row=document.createElement('div');row.className='row';row.style.margin='6px 0';
    row.innerHTML='<span class="badge '+(s.enabled?'ok':'bad')+'">'+esc(s.state||'')+'</span><strong>'+esc(s.type)+'://'+esc(s.host)+':'+esc(s.port)+'</strong><span class="muted">'+esc(s.name||'')+'</span>';
    const toggle=document.createElement('button');toggle.className='small';toggle.textContent=s.enabled?'Disable':'Enable';toggle.onclick=()=>agent('server_toggle',{id:s.id,enabled:!s.enabled});row.appendChild(toggle);
    const rm=document.createElement('button');rm.className='small danger';rm.textContent='Remove';rm.onclick=()=>{if(confirm('Remove server?'))agent('server_remove',{id:s.id});};row.appendChild(rm);
    box.appendChild(row);
  });
}
function termClean(s){
  s=String(s||'');
  s=s.replace(/\x1b\][^\x07\x1b]*(\x07|\x1b\\)/g,'');
  s=s.replace(/\x1b\[[0-9;?]*[ -\/]*[@-~]/g,'');
  s=s.replace(/\x1b[@-_]/g,'');
  s=s.replace(/\r+\n/g,'\n').replace(/\r/g,'\n');
  s=s.replace(/[\x00-\x08\x0b\x0c\x0e-\x1f\x7f]/g,'');
  return s;
}
function termWrite(text){
  const clean=termClean(text);
  if(!clean)return;
  S.shell.text+=clean;
  if(S.shell.text.length>300000)S.shell.text=S.shell.text.slice(-250000);
  if(!S.shell.render)S.shell.render=setTimeout(()=>{S.shell.render=0;renderTerm();},40);
}
function renderTerm(){
  const o=$('#shellout');if(!o)return;
  const stick=(o.scrollHeight-o.scrollTop-o.clientHeight)<80;
  o.textContent=S.shell.text;
  if(stick)o.scrollTop=o.scrollHeight;
}
function openShell(restart){
  if(!S.selected)return toast('Select a device first');
  $('#shellstate').textContent=restart?'restarting...':'opening...';
  // Give the PTY a window size close to the visible terminal so programs
  // that wrap (menus, progress lines) look right on the first try.
  const out=$('#shellout');
  const cols=Math.max(40,Math.min(200,Math.floor((out.clientWidth||960)/7.2)));
  const rows=Math.max(10,Math.min(60,Math.floor((out.clientHeight||360)/18)));
  agent('shell_open',{root:$('#shellroot').checked,restart:!!restart,cols:cols,rows:rows});
}
function shortPath(p){
  let s=String(p||'').replace('/storage/emulated/0','/sdcard');
  if(s.length>28){const parts=s.split('/');s='…/'+parts.slice(-2).join('/');}
  return s;
}
function showShell(d){
  if(!d||d.ok===false){
    $('#shellstate').textContent='no session';
    if(d&&d.error)toast('Shell: '+d.error);
    return;
  }
  S.shell.on=!!d.running;S.shell.id=d.session||'';S.shell.pty=!!d.pty;
  S.shell.text=termClean(d.history||'');renderTerm();
  const cwd=d.cwd||'';
  $('#shellstate').textContent=S.shell.on
    ?('session '+(d.session||'')+(d.pid?(' · pid '+d.pid):'')+(d.root?' · root':'')+(d.pty?' · tty':''))
    :'ended';
  const pp=$('#shellprompt');if(pp)pp.textContent=(cwd?shortPath(cwd)+' $':'$');
  const inp=$('#shellline');
  if(inp){
    inp.disabled=false;   // Enter must still work after the session ends
    inp.placeholder=S.shell.on?'type a command and press Enter'
      :'session ended — press Enter to start a new one';
    try{inp.focus({preventScroll:true});}catch(e){}
  }
  if(S.shell.on&&!S.shell.text.trim())
    termWrite('[session '+(d.session||'')+(d.pid?(' · pid '+d.pid):'')
      +(cwd?(' · '+cwd):'')+']\n');
  if(S.shell.on&&S.shell.pending){
    const line=S.shell.pending;S.shell.pending='';
    $('#shellline').value=line;shellSend();
  }
}
function shellSend(){
  if(!S.selected)return toast('Select a device first');
  const inp=$('#shellline');
  if(!S.shell.on){
    // Keep the typed line and send it as soon as the session is up.
    S.shell.pending=inp.value;
    openShell(false);
    return;
  }
  const line=inp.value;
  inp.value='';
  S.shell.hist.push(line);if(S.shell.hist.length>500)S.shell.hist.splice(0,S.shell.hist.length-500);S.shell.pos=S.shell.hist.length;
  if(S.shell.pty){
    // A real tty echoes the line itself, exactly like a terminal.
    agent('shell_input',{data:line+'\r'});
  }else{
    termWrite(line+'\n');          // a pipe does not echo input like a tty
    agent('shell_input',{data:line+'\n'});
  }
}
function shellKey(e){
  if(e.key==='Enter'){e.preventDefault();shellSend();}
  else if(e.key==='ArrowUp'){
    e.preventDefault();
    if(S.shell.pos>0){S.shell.pos--;$('#shellline').value=S.shell.hist[S.shell.pos]||'';}
  }else if(e.key==='ArrowDown'){
    e.preventDefault();
    if(S.shell.pos<S.shell.hist.length-1){S.shell.pos++;$('#shellline').value=S.shell.hist[S.shell.pos]||'';}
    else{S.shell.pos=S.shell.hist.length;$('#shellline').value='';}
  }else if(e.ctrlKey&&(e.key==='c'||e.key==='C')){e.preventDefault();shellInterrupt();}
  else if(e.ctrlKey&&(e.key==='z'||e.key==='Z')){e.preventDefault();shellStopJob();}
  else if(e.ctrlKey&&(e.key==='b'||e.key==='B')){e.preventDefault();shellBackground();}
  else if(e.ctrlKey&&(e.key==='l'||e.key==='L')){e.preventDefault();shellClear();}
}
function shellInterrupt(){
  if(!S.shell.on)return;
  if(S.shell.pty)agent('shell_input',{data:'\x03'});
  else agent('shell_signal',{signal:'INT'});
}
function shellStopJob(){
  if(!S.shell.on)return toast('No shell session');
  agent('shell_signal',{signal:'TERM'});
  toast('Stopping the running program…');
}
function shellBackground(){
  if(!S.shell.on)return toast('No shell session');
  agent('shell_signal',{signal:'BG'});
  toast('Moving the running program to the background…');
}
function shellEof(){
  if(!S.shell.on)return;
  if(S.shell.pty)agent('shell_input',{data:'\x04'});
  else agent('shell_input',{eof:true});
}
function shellClear(){S.shell.text='';renderTerm();}
function showTab(t){
  S.tab=t;document.querySelectorAll('.tabbtn').forEach(b=>b.classList.toggle('active',b.dataset.tab===t));document.querySelectorAll('.tab').forEach(x=>x.classList.toggle('active',x.id==='tab-'+t));
  if(t==='files')loadFiles(S.filesPath);
  else if(t==='apps')agent('apps',{limit:2000});
  else if(t==='messages')showMsgTab(S.msgTab);
  else if(t==='device')agent('info');
  else if(t==='settings')agent('servers');
  else if(t==='shell'){
    if(S.selected&&!S.shell.on)openShell(false);
    setTimeout(()=>{try{$('#shellline').focus({preventScroll:true});}catch(e){}},60);
  }
}
function showMsgTab(t){
  S.msgTab=t;document.querySelectorAll('[data-msg]').forEach(b=>b.classList.toggle('active',b.dataset.msg===t));
  $('#msg-sms').style.display=t==='sms'?'block':'none';$('#msg-contacts').style.display=t==='contacts'?'block':'none';$('#msg-calls').style.display=t==='calls'?'block':'none';
  if(t==='sms')loadSms();else if(t==='contacts')loadContacts();else loadCalls();
}
function loadSms(){agent('sms',{limit:parseInt($('#smslimit').value)||50,box:'all'});}
function loadContacts(){agent('contacts',{limit:500,query:$('#contactquery').value||''});}
function loadCalls(){agent('calls',{limit:100});}
function loadNotifications(){agent('notifications',{limit:50});}
function startScreen(){
  if(!S.selected){toast('Select a device first');return;}
  $('#screenmsg').textContent='starting...';
  agent('screen_start',{fps:parseInt($('#fps').value)||5,quality:parseInt($('#quality').value)||60,max_width:parseInt($('#maxw').value)||960});
}
function stopScreen(){agent('screen_stop',{});}
function startRender(){
  if(!S.selected){toast('Select a device first');return;}
  const sec=Math.max(0.5,Math.min(300,parseFloat($('#renderint').value)||1));
  S.renderViewOnly=false;
  $('#renderstate').textContent='starting...';
  agent('render_start',{interval_ms:Math.round(sec*1000),view_only:false,
    quality:parseInt($('#quality').value)||60,max_width:parseInt($('#maxw').value)||960});
}
function startRenderNoClick(){
  if(!S.selected){toast('Select a device first');return;}
  const sec=Math.max(0.5,Math.min(300,parseFloat($('#renderint').value)||1));
  S.renderViewOnly=true;setControl(false);
  $('#renderstate').textContent='starting (view only)...';
  agent('render_start',{interval_ms:Math.round(sec*1000),view_only:true,
    quality:parseInt($('#quality').value)||60,max_width:parseInt($('#maxw').value)||960});
}
function stopRender(){agent('render_stop',{});}
function camSecs(){return Math.max(0.1,Math.min(86400,parseFloat($('#camint').value)||1));}
function micSecs(){return Math.max(0.5,Math.min(600,parseFloat($('#micsecs').value)||5));}
function findRing(sel){
  const secs=Math.max(0,Math.min(86400,parseInt($(sel).value)||0));
  agent('find',{seconds:secs});
  toast(secs?'Ringing for '+secs+' s':'Ringing until you press Stop sound');
}
function startCamera(){
  if(!S.selected)return toast('Select a device first');
  S.renderViewOnly=false;setControl(false);
  $('#camstate').textContent='starting...';
  agent('camera_render_start',{facing:$('#camfacing').value,interval_ms:Math.round(camSecs()*1000),
    quality:parseInt($('#quality').value)||60,max_width:parseInt($('#maxw').value)||960});
}
function stopCamera(){agent('camera_render_stop',{});}
function micLive(){
  if(!S.selected)return toast('Select a device first');
  if(!ensureAudio())return;
  S.renderViewOnly=false;setControl(false);
  $('#micstate').textContent='starting...';
  agent('mic_live_start',{});
}
function micStop(){agent('mic_stop',{});}
function micRecord(){
  if(!S.selected)return toast('Select a device first');
  const sec=micSecs();
  $('#micstate').textContent='recording '+sec+' s...';
  agent('mic_record',{seconds:sec});
}
function avSecs(){return Math.max(1,Math.min(600,parseFloat($('#avsecs').value)||5));}
function avInt(){return Math.max(0.1,Math.min(60,parseFloat($('#avint').value)||1));}
function avLive(){
  if(!S.selected)return toast('Select a device first');
  if(!ensureAudio())return;
  S.renderViewOnly=false;setControl(false);
  $('#avstate').textContent='starting camera + mic...';
  agent('mic_video_start',{facing:$('#avfacing').value,interval_ms:Math.round(avInt()*1000),
    seconds:0,quality:parseInt($('#quality').value)||60,max_width:parseInt($('#maxw').value)||960});
}
function avRecord(){
  if(!S.selected)return toast('Select a device first');
  const sec=avSecs();
  S.renderViewOnly=false;setControl(false);
  $('#avstate').textContent='recording '+sec+' s...';
  $('#avcard').style.display='none';$('#avplaycard').style.display='none';
  agent('mic_video_record',{facing:$('#avfacing').value,seconds:sec,
    quality:parseInt($('#quality').value)||60,max_width:parseInt($('#maxw').value)||960});
}
function avStop(){agent('mic_video_stop',{});}
function searchNow(){
  if(!S.selected)return toast('Select a device first');
  const q=$('#searchq').value.trim();
  if(!q)return toast('Type a name or some text to search');
  const root=$('#searchroot').value.trim()||S.filesPath||'';
  $('#searchinfo').textContent='searching...';
  agent('file_search',{query:q,root:root,content:$('#searchcontent').checked,limit:400});
}
function showDeviceOut(obj){setDeviceOut(obj);}
function wire(){
  document.querySelectorAll('.tabbtn').forEach(b=>b.onclick=()=>showTab(b.dataset.tab));
  document.querySelectorAll('[data-msg]').forEach(b=>b.onclick=()=>showMsgTab(b.dataset.msg));
  document.querySelectorAll('[data-key]').forEach(b=>b.onclick=()=>{
    if(!S.control){toast('View only — start screen or screen render to control the phone');return;}
    agent('input',{action:'key',name:b.dataset.key});
  });
  $('#btnScreenStart').onclick=startScreen;$('#btnScreenStop').onclick=stopScreen;
  $('#btnRenderStart').onclick=startRender;$('#btnRenderStop').onclick=stopRender;
  $('#btnRenderNoClick').onclick=startRenderNoClick;
  $('#btnCamStart').onclick=startCamera;$('#btnCamStop').onclick=stopCamera;
  $('#btnMicLive').onclick=micLive;$('#btnMicStop').onclick=micStop;$('#btnMicRecord').onclick=micRecord;
  $('#btnAvLive').onclick=avLive;$('#btnAvRecord').onclick=avRecord;$('#btnAvStop').onclick=avStop;
  $('#searchrun').onclick=searchNow;
  $('#searchq').addEventListener('keydown',e=>{if(e.key==='Enter')searchNow();});
  $('#searchclear').onclick=()=>{$('#searchq').value='';$('#searchlist').innerHTML='';$('#searchcard').style.display='none';$('#searchinfo').textContent='';};
  $('#btnsendtext').onclick=()=>{if(!canControl())return;const t=$('#textinput').value;if(t){agent('input',{action:'text',text:t});$('#textinput').value='';}};
  $('#textinput').addEventListener('keydown',e=>{if(e.key==='Enter')$('#btnsendtext').click();});
  $('#btntextback').onclick=()=>{if(canControl())agent('input',{action:'key',name:'backspace'});};
  $('#btntextenter').onclick=()=>{if(canControl())agent('input',{action:'key',name:'enter'});};
  $('#btnwake').onclick=()=>agent('wake',{});
  $('#btnfind').onclick=()=>findRing('#findsecs');
  $('#btnfindstop').onclick=()=>agent('find_stop',{});
  $('#btnclipget').onclick=()=>agent('clipboard_get',{});
  $('#btnclipset').onclick=()=>{const t=prompt('Clipboard text');if(t!=null)agent('clipboard_set',{text:t});};
  $('#filego').onclick=()=>loadFiles($('#filepath').value||'/sdcard/Download');
  $('#filerefresh').onclick=()=>loadFiles(S.filesPath);
  $('#fileup').onclick=()=>loadFiles(parentPath(S.filesPath||'/sdcard/Download'));
  $('#filemkdir').onclick=()=>{const n=prompt('Folder name');if(n)agent('file_mkdir',{path:joinPath(defaultDir(),n)});};
  $('#fileupload').onchange=e=>{uploadFiles(e.target.files);e.target.value='';};
  $('#folderupload').onchange=e=>{uploadFiles(e.target.files);e.target.value='';};
  $('#filezipdir').onclick=()=>downloadFolder(S.filesPath||'/sdcard/Download');
  $('#apprefresh').onclick=()=>agent('apps',{limit:2000});
  $('#appsearch').oninput=renderApps;
  $('#appupload').onchange=async e=>{const f=e.target.files[0];if(!f||!S.selected)return;const path='/sdcard/Download/'+f.name;toast('Uploading APK...');try{const r=await fetch('/upload?device='+encodeURIComponent(S.selected)+'&path='+encodeURIComponent(path)+'&name='+encodeURIComponent(f.name),{method:'POST',body:f});const j=await r.json();if(!j.ok)throw new Error(j.error||'upload failed');toast('Installing...');agent('app_install',{path:path});}catch(err){toast('Install failed: '+err);}e.target.value='';};
  $('#smsrefresh').onclick=loadSms;
  $('#smssend').onclick=()=>{const to=$('#smsto').value.trim(),body=$('#smsbody').value;if(!to||!body)return toast('recipient and message required');agent('sms_send',{to:to,body:body});$('#smsbody').value='';};
  $('#contactrefresh').onclick=loadContacts;$('#contactquery').addEventListener('keydown',e=>{if(e.key==='Enter')loadContacts();});
  $('#callrefresh').onclick=loadCalls;
  document.querySelectorAll('[data-action]').forEach(b=>b.onclick=()=>{
    const a=b.dataset.action;
    if(a==='screenshot')agent('screenshot',{quality:80});
    else if(a==='camera_back')agent('camera',{facing:'back',quality:85});
    else if(a==='camera_front')agent('camera',{facing:'front',quality:85});
    else if(a==='vol_up')agent('volume',{direction:'up'});
    else if(a==='vol_down')agent('volume',{direction:'down'});
    else if(a==='vol_mute')agent('volume',{level:0});
    else if(a==='wifi_status')agent('wifi',{action:'status'});
    else if(a==='permissions')agent('permissions',{});
    else if(a==='logcat')agent('logcat',{});
    else if(a==='location')agent('location',{timeout:20});
    else if(a==='notifications')loadNotifications();
    else if(a==='battery')agent('battery',{});
    else if(a==='find')findRing('#findsecs2');
    else if(a==='find_stop')agent('find_stop',{});
    else if(a==='admin_status')agent('admin_status',{});
    else if(a==='device_owner')agent('device_owner',{});
    else if(a==='device_owner_set'){
      if(!confirm('Grant device owner to VNC Guard?\n\nAndroid allows this only once, while the phone has no accounts, and it is normally done from adb or root. The app will try and report the exact command if it cannot.'))return;
      setDeviceOut({status:'trying to become device owner...'});
      agent('device_owner_set',{});
    }
    else if(a==='device_owner_clear'){
      if(!confirm('Give up device owner? Uninstall protection and silent install will stop working.'))return;
      agent('device_owner_clear',{});
    }
    else agent(a,{});
  });
  document.querySelectorAll('[data-settings]').forEach(b=>b.onclick=()=>agent('open_settings',{what:b.dataset.settings}));
  $('#volset').onclick=()=>agent('volume',{level:parseInt($('#vollevel').value)||0});
  $('#brightset').onclick=()=>agent('brightness',{value:parseInt($('#brightness').value)||128});
  $('#clipget2').onclick=()=>agent('clipboard_get',{});
  $('#clipset2').onclick=()=>{const t=prompt('Clipboard text');if(t!=null)agent('clipboard_set',{text:t});};
  $('#shellnew').onclick=()=>openShell(true);
  $('#shellint').onclick=shellInterrupt;
  $('#shellstopjob').onclick=shellStopJob;
  $('#shellbg').onclick=shellBackground;
  $('#shelleof').onclick=shellEof;
  $('#shellclear').onclick=shellClear;
  $('#shellline').addEventListener('keydown',shellKey);
  $('#shelllogcat').onclick=()=>{agent('logcat',{root:$('#shellroot').checked});};
  $('#srvadd').onclick=()=>{const host=$('#srvhost').value.trim();if(!host)return toast('host required');agent('server_add',{type:$('#srvtype').value,host:host,port:$('#srvport').value.trim(),pin:$('#srvpin').value.trim(),insecure:$('#srvinsecure').checked});};
  $('#pwchange').onclick=()=>{const old=$('#pwold').value,nw=$('#pwnew').value;if(!old||nw.length<4)return toast('new password must be 4+ chars');agent('password',{old:old,new:nw});$('#pwold').value='';$('#pwnew').value='';};
  $('#applyhide').onclick=()=>agent('icon',{hidden:$('#sethide').checked});
  $('#applystealth').onclick=()=>agent('stealth',{enabled:$('#setstealth').checked});
  $('#applyguard').onclick=()=>agent('guard',{enabled:$('#setguard').checked});
  $('#agentrestart').onclick=()=>{if(confirm('Restart the agent?'))agent('restart',{});};
  $('#agentstop').onclick=()=>{if(confirm('Stop the agent?'))agent('stop',{});};
  $('#agentinfo').onclick=()=>agent('info',{});
  $('#rawrun').onclick=()=>{const c=$('#rawcmd').value.trim();if(!c)return;let a={};try{a=JSON.parse($('#rawargs').value||'{}');}catch(e){return toast('args must be JSON');}$('#rawout').textContent='running...';S.rawName=c;send({cmd:'agent',name:c,args:a});};
  // ---------------------------------------------------------------- touch
  // The screen behaves like the phone: click = tap, drag = swipe, wheel =
  // scroll, right-click = Back, keyboard goes to the focused field.
  const box=$('#screenbox'), img=$('#screenimg');
  let drag=null, wheelAcc=0, wheelX=0, wheelTimer=null, typeBuf='', typeTimer=null;
  function pos(e){
    const r=img.getBoundingClientRect();
    const x=Math.max(0,Math.min(1,(e.clientX-r.left)/r.width));
    const y=Math.max(0,Math.min(1,(e.clientY-r.top)/r.height));
    return {x:x,y:y};
  }
  function tapAt(x,y){agent('input',{action:'tap',x:x,y:y,normalized:true});}
  img.addEventListener('dragstart',e=>e.preventDefault());
  img.addEventListener('pointerdown',e=>{
    if(!S.selected||!S.control)return;
    if(e.button===2)return;
    box.focus({preventScroll:true});
    const p=pos(e);
    drag={x:p.x,y:p.y,lx:p.x,ly:p.y,t:Date.now(),moved:0};
    try{img.setPointerCapture(e.pointerId);}catch(err){}
    e.preventDefault();
  });
  img.addEventListener('pointermove',e=>{
    if(!drag)return;
    const p=pos(e);
    drag.moved=Math.max(drag.moved,Math.hypot(p.x-drag.x,p.y-drag.y));
    drag.lx=p.x;drag.ly=p.y;
  });
  img.addEventListener('pointerup',e=>{
    if(!drag)return;
    const p=pos(e),dt=Date.now()-drag.t;
    const moved=Math.max(drag.moved,Math.hypot(p.x-drag.x,p.y-drag.y));
    if(moved<0.02&&dt<600)tapAt(p.x,p.y);
    else agent('input',{action:'swipe',x1:drag.x,y1:drag.y,x2:p.x,y2:p.y,
                        normalized:true,duration:Math.max(120,Math.min(800,dt))});
    drag=null;
  });
  img.addEventListener('pointercancel',()=>{drag=null;});
  img.addEventListener('contextmenu',e=>{e.preventDefault();if(S.selected&&S.control)agent('input',{action:'key',name:'back'});});
  box.addEventListener('wheel',e=>{
    if(!S.selected||!S.control)return;
    e.preventDefault();
    wheelAcc+=e.deltaY;wheelX+=e.deltaX;
    if(wheelTimer)return;
    wheelTimer=setTimeout(()=>{
      const dy=Math.max(-0.4,Math.min(0.4,-wheelAcc/500));
      const dx=Math.max(-0.4,Math.min(0.4,-wheelX/500));
      wheelAcc=0;wheelX=0;wheelTimer=null;
      if(Math.abs(dx)>0.01||Math.abs(dy)>0.01)
        agent('input',{action:'scroll',dx:dx,dy:dy,normalized:true,duration:180});
    },70);
  },{passive:false});
  // Typing works anywhere on the page except inside the UI's own fields,
  // so the owner does not have to click the picture first.
  document.addEventListener('keydown',e=>{
    if(!S.selected||!S.control)return;
    const t=e.target;
    if(t&&(t.tagName==='INPUT'||t.tagName==='TEXTAREA'||t.tagName==='SELECT'||t.isContentEditable))return;
    const k=e.key;
    if(e.ctrlKey||e.metaKey||e.altKey)return;
    const map={Backspace:'backspace',Enter:'enter',Escape:'back',Tab:'tab',
               ArrowUp:'up',ArrowDown:'down',ArrowLeft:'left',ArrowRight:'right',
               Delete:'delete'};
    if(map[k]){e.preventDefault();flushType();agent('input',{action:'key',name:map[k]});return;}
    if(k.length===1){e.preventDefault();typeBuf+=k;if(!typeTimer)typeTimer=setTimeout(flushType,90);}
  });
  function flushType(){
    if(typeTimer){clearTimeout(typeTimer);typeTimer=null;}
    if(!typeBuf)return;
    const t=typeBuf;typeBuf='';
    if(S.control)agent('input',{action:'insert',text:t});
  }
  // Explicit buttons: some browsers/devices do not deliver wheel or drag
  // events to an <img>, and a directional button always works.
  document.querySelectorAll('[data-swipe]').forEach(b=>{
    b.onclick=()=>{
      if(!canControl())return;
      const m={left:[0.85,0.5,0.15,0.5],right:[0.15,0.5,0.85,0.5],
               up:[0.5,0.8,0.5,0.2],down:[0.5,0.2,0.5,0.8]}[b.dataset.swipe];
      agent('input',{action:'swipe',x1:m[0],y1:m[1],x2:m[2],y2:m[3],
                     normalized:true,duration:260});
    };
  });
  document.querySelectorAll('[data-scroll]').forEach(b=>{
    b.onclick=()=>{
      if(!canControl())return;
      agent('input',{action:'scroll',dx:0,dy:0.35*Number(b.dataset.scroll),
                     normalized:true,duration:220});
    };
  });
  $('#btnQuitController').onclick=()=>{
    if(!confirm('Quit the controller? The phone keeps trying to reconnect.'))return;
    send({cmd:'quit'});
    S.stopped=true;setStatus(false,'controller stopped');
    toast('controller stopping; the phone keeps reconnecting');
  };
}
wire();connect();
</script>
</body>
</html>
"""


if __name__ == "__main__":
    raise SystemExit(main())
