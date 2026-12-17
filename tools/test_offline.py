"""Hardware-free end-to-end checks of the crypto / framing.

Run: python -m pytest  (or)  python tests/test_offline.py
"""
import json
import os
import secrets
import struct
import sys

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))

from xiaomi_photo_printer import protocol as P


def _server_hello(p, g, a):
    ra = pow(g, a, p)
    G = b"2" + b"\x00\x00\x00" if g == 2 else (P.int_to_bytes(g) + b"\x00" * 4)[:4]
    P_field = P.int_to_bytes(p).rjust(16, b"0")[:16]
    RA_field = P.int_to_bytes(ra).rjust(16, b"0")[:16]
    return G + P_field + RA_field, ra


def test_dh_mutual_key_and_confirm():
    p = 0xFFFFFFFFFFFFFFC5      # a 64-bit prime (16 hex digits)
    g, a = 2, secrets.randbelow(p - 3) + 2
    body, ra = _server_hello(p, g, a)
    assert len(body) == 36

    confirm, key_client, info = P.compute_confirm(body, msg_sn=2)
    assert info["g"] == g and info["p"] == p and info["ra"] == ra

    pc = P.parse_frame(confirm)
    assert pc["interactive"] == P.INTERACTIVE_CLIENT_CONFIRM_DH
    assert len(pc["body"]) == 32
    rb_field, enc_p = pc["body"][:16], pc["body"][16:32]

    # server side recomputes the same key and verifies enc(P)
    rb = P.bytes_to_int(rb_field)
    k = pow(rb, a, p)
    kb = P.int_to_bytes(k)
    key_server = P.pack16_end(kb) if len(kb) < 16 else kb[:16]
    assert key_server == key_client
    assert P.decrypt_ecb(key_server, enc_p)[:16] == P.int_to_bytes(p).rjust(16, b"0")[:16]


def test_command_roundtrip():
    key = bytes(range(16))
    data = {"method": "print_job", "id": 5,
            "params": {"file_size": 9, "copies": 1, "job_type": 0, "channel": 576}}
    enc = P.encrypt_ecb(key, json.dumps(data, separators=(",", ":")).encode())
    fr = P.build_frame(P.CHANNEL_DATA_ENCRYPT_ID, P.INTERACTIVE_REQUEST,
                       P.ENCODING_JSON, 5, 5, P.ENCRYPT_ECB, enc)
    body = P.parse_frame(fr)["body"]
    got = json.loads(P.decrypt_ecb(key, body, strip_zeros=True).decode())
    assert got == data


def test_file_split_roundtrip():
    key = bytes(range(16))
    original = secrets.token_bytes(7000)
    job_id = 7
    CHUNK = 988
    total = (len(original) + CHUNK - 1) // CHUNK
    reassembled = bytearray()
    for j in range(total):
        chunk = original[j * CHUNK:(j + 1) * CHUNK]
        enc = P.encrypt_ecb(key, struct.pack("<I", job_id) + chunk)
        fr = P.build_frame(P.CHANNEL_FILE_ENCRYPT_ID, P.INTERACTIVE_REQUEST,
                           P.ENCODING_HEX, j + 1, j + 1, P.ENCRYPT_ECB, enc,
                           pkg_total=total, pkg_num=j + 1)
        dec = P.decrypt_ecb(key, P.parse_frame(fr)["body"])
        assert struct.unpack("<I", dec[:4])[0] == job_id
        reassembled += dec[4:]
    assert bytes(reassembled[:len(original)]) == original


def test_hello_frame_matches_capture():
    # captured hello frame from a real session
    cap = bytes.fromhex("7e6400ff10030100000001000000000000000514"
                        ) + b"hello" + bytes.fromhex("a57e")
    assert P.build_hello(1) == cap


if __name__ == "__main__":
    test_dh_mutual_key_and_confirm()
    test_command_roundtrip()
    test_file_split_roundtrip()
    test_hello_frame_matches_capture()
    print("all offline tests passed")
