"""
Low-level wire protocol for the Xiaomi Portable Photo Printer Pro
(``xiaomi.printer.ricotg`` / "ricotta", made by Hannto).

Everything here was reverse-engineered from the official React Native plugin
and verified byte-for-byte against real Bluetooth captures and live hardware.

Transport : Bluetooth Classic / SPP (RFCOMM, UUID 00001101-0000-1000-8000-00805F9B34FB)
Auth      : Diffie-Hellman key agreement, then AES-128-ECB for every payload.
            No device secret / cloud token is required.
Framing   : custom 0x7E-delimited frame (see ``build_frame``).
"""

from __future__ import annotations

import secrets

try:
    from Crypto.Cipher import AES
except ImportError:  # pragma: no cover
    from Cryptodome.Cipher import AES


# ---------------------------------------------------------------- constants ---
FRAME_HEAD = 0x7E
FRAME_TAIL = 0x7E
VERSION_1_01 = 0x64
RESERVE = 0x00

# channelId
CHANNEL_BASE_ID = 0
CHANNEL_DATA_ID = 1
CHANNEL_FILE_ID = 2
CHANNEL_DATA_ENCRYPT_ID = 3
CHANNEL_FILE_ENCRYPT_ID = 4
CHANNEL_AUTH_ID = 255

# interactive
INTERACTIVE_REQUEST = 6
INTERACTIVE_RESPONSE = 7
INTERACTIVE_CLIENT_HELLO_DH = 16
INTERACTIVE_SERVER_HELLO_DH = 17
INTERACTIVE_CLIENT_CONFIRM_DH = 18
INTERACTIVE_SERVER_CONFIRM_DH = 19

# encoding
ENCODING_BINARY = 1
ENCODING_HEX = 2
ENCODING_JSON = 3

# encryptType (string keys) and their msgAttribute offset
ENCRYPT_NONE = "000"
ENCRYPT_ECB = "101"
ENCRYPT_OFFSET = {"000": 0, "001": 1024, "010": 2048, "011": 3072,
                  "100": 4096, "101": 5120, "110": 6144}


# ------------------------------------------------------------------- AES-ECB ---
def encrypt_ecb(key: bytes, data: bytes) -> bytes:
    """AES-128-ECB with **zero padding** (not PKCS#7)."""
    pad = (-len(data)) % 16
    data = bytes(data) + b"\x00" * pad
    return AES.new(bytes(key), AES.MODE_ECB).encrypt(data)


def decrypt_ecb(key: bytes, data: bytes, strip_zeros: bool = False) -> bytes:
    out = AES.new(bytes(key), AES.MODE_ECB).decrypt(bytes(data))
    if strip_zeros:
        out = out.rstrip(b"\x00")
    return out


# ---------------------------------------------------- DH helper (ascii-hex!) ---
# The firmware encodes big integers in an unusual way: a byte array is first
# interpreted as an ASCII string, and *that string* is parsed as a hexadecimal
# number.  The reverse turns a number into its uppercase hex string's bytes.
def handle_tail_zero(a: bytes) -> bytes:
    for i, b in enumerate(a):
        if b == 0:
            return bytes(a[:i])
    return bytes(a)


def bytes_to_int(buf: bytes) -> int:
    return int(bytes(buf).decode("latin1"), 16)


def int_to_bytes(n: int) -> bytes:
    return format(n, "X").encode("ascii")


def pack16_front(src: bytes) -> bytes:
    """Right-align ``src`` in 16 bytes, left-padded with '0' (0x30)."""
    t = bytearray(b"\x30" * 16)
    t[16 - len(src):] = src
    return bytes(t)


def pack16_end(buf: bytes) -> bytes:
    """Left-align ``buf`` in 16 bytes, right-padded with 0x00."""
    t = bytearray(16)
    t[: len(buf)] = buf
    return bytes(t)


def random_below(n: int) -> int:
    while True:
        r = secrets.randbelow(n - 2) + 2
        if 2 < r < n:
            return r


# --------------------------------------------------------------- framing ------
def build_frame(channel_id: int, interactive: int, encoding: int,
                arc_msg_sn: int, msg_sn: int, encrypt_type: str, body: bytes,
                pkg_total: int = 0, pkg_num: int = 0) -> bytes:
    """Build one wire frame.  ``body`` must already be encrypted if required;
    this function never encrypts (it mirrors the plugin's ``build(false)``)."""
    if isinstance(body, str):
        body = body.encode("utf-8")
    body = bytes(body)
    n = len(body)
    frame = bytearray(22 + n)
    frame[0] = FRAME_HEAD
    frame[1] = VERSION_1_01
    frame[2] = RESERVE
    frame[3] = channel_id
    frame[4] = interactive
    frame[5] = encoding
    frame[6:10] = arc_msg_sn.to_bytes(4, "little")
    frame[10:14] = msg_sn.to_bytes(4, "little")
    msg_attr = n + ENCRYPT_OFFSET[encrypt_type]
    if pkg_total > 1:
        msg_attr += 8192
    frame[14:16] = pkg_total.to_bytes(2, "little")
    frame[16:18] = pkg_num.to_bytes(2, "little")
    frame[18:20] = msg_attr.to_bytes(2, "little")
    frame[20:20 + n] = body
    frame[-2] = (sum(frame) - 126) & 0xFF  # checksum (head/tail are 0 here)
    frame[-1] = FRAME_TAIL
    return bytes(frame)


def parse_frame(frame: bytes) -> dict:
    """Parse a complete frame.  Body length is taken from msgAttribute."""
    msg_attr = int.from_bytes(frame[18:20], "little")
    body_len = msg_attr % 1024 if msg_attr < 8192 else (msg_attr - 8192) % 1024
    return {
        "channel_id": frame[3],
        "interactive": frame[4],
        "encoding": frame[5],
        "arc_msg_sn": int.from_bytes(frame[6:10], "little"),
        "msg_sn": int.from_bytes(frame[10:14], "little"),
        "pkg_total": int.from_bytes(frame[14:16], "little"),
        "pkg_num": int.from_bytes(frame[16:18], "little"),
        "msg_attr": msg_attr,
        "body": bytes(frame[20:20 + body_len]),
    }


# ------------------------------------------------------------- DH handshake ---
def build_hello(msg_sn: int) -> bytes:
    return build_frame(CHANNEL_AUTH_ID, INTERACTIVE_CLIENT_HELLO_DH, ENCODING_JSON,
                       msg_sn, msg_sn, ENCRYPT_ECB, b"hello")


def compute_confirm(server_hello_body: bytes, msg_sn: int, b: int | None = None):
    """Given the 36-byte server hello body (``G(4) | P(16) | RA(16)``), derive
    the session key and build the CONFIRM frame.

    Returns ``(confirm_frame, key, debug_dict)``.
    """
    G = server_hello_body[0:4]
    P = server_hello_body[4:20]
    RA = server_hello_body[20:36]
    g = bytes_to_int(handle_tail_zero(G))
    p = bytes_to_int(P)
    ra = bytes_to_int(RA)
    if b is None:
        b = random_below(p - 2)
    rb = pow(g, b, p)
    rb_bytes = int_to_bytes(rb)
    if len(rb_bytes) < 16:
        rb_bytes = pack16_front(rb_bytes)
    k = pow(ra, b, p)
    k_bytes = int_to_bytes(k)
    if len(k_bytes) < 16:
        k_bytes = pack16_end(k_bytes)
    key = bytes(k_bytes[:16])
    enc_p = encrypt_ecb(key, P)[:16]
    body = bytes(rb_bytes[:16]) + bytes(enc_p)
    frame = build_frame(CHANNEL_AUTH_ID, INTERACTIVE_CLIENT_CONFIRM_DH, ENCODING_JSON,
                        msg_sn, msg_sn, ENCRYPT_ECB, body)
    return frame, key, {"g": g, "p": p, "ra": ra, "b": b, "rb": rb, "k": k}
