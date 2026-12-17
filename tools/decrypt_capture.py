# -*- coding: utf-8 -*-
"""解密已抓包的 ricott channel 3/4 加密帧（会话密钥来自 DH 握手）。

用法：
  python3 tools/decrypt_capture.py hci_latest.log
  python3 tools/decrypt_capture.py hci_latest.log --recover-key   # 从握手恢复密钥并校验
"""
import argparse
import json
import sys
import os

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import btsnoop_extract as B

DEFAULT_KEY = b"3E2D5F2B912EF1CC"  # 2026-12-17 抓包恢复的会话密钥（ASCII hex）


def extract_frames(log):
    recs = B.read_btsnoop(log)
    streams = B.reassemble_bruteforce(recs)
    frames = []
    for stm in streams.values():
        frames += [B.parse_frame(f) for f in B.split_frames(stm)]
    frames = [f for f in frames if f]
    seen = set(); uniq = []
    for f in frames:
        sig = (f["channel"], f["interactive"], f["msg_sn"], f["body"].hex())
        if sig in seen: continue
        seen.add(sig); uniq.append(f)
    uniq.sort(key=lambda f: (f["msg_sn"], f["interactive"]))
    return uniq


def recover_key(frames, expected_encP="5b5a11bf40ef4a355b2e9362ee3d6a9b"):
    """从 DH 握手的 G/P/RA/RB 恢复 AES 会话密钥（针对真机小因子模数）。"""
    from sympy import factorint, gcd
    from sympy.ntheory.modular import crt
    from sympy.ntheory.residue_ntheory import discrete_log, n_order
    from Crypto.Cipher import AES

    sh = next(f for f in frames if f["channel"]==255 and f["interactive"]==17)
    cf = next(f for f in frames if f["channel"]==255 and f["interactive"]==18)
    b = sh["body"]
    g = int(b[0:4].rstrip(b"\x00").decode("latin1"), 16)
    p = int(b[4:20].decode("latin1"), 16)
    ra = int(b[20:36].decode("latin1"), 16)
    rb = int(cf["body"][0:16].decode("latin1"), 16)
    congruences = []
    for q, e in factorint(p).items():
        mod = q**e
        gm, rm = g % mod, rb % mod
        if gcd(gm, mod) != 1:
            continue
        try:
            order = n_order(gm, mod)
            congruences.append((int(discrete_log(mod, rm, gm)), order))
        except Exception:
            pass
    b_int, _ = crt([c[1] for c in congruences], [c[0] for c in congruences])
    k = pow(ra, int(b_int), p)
    kb = format(k, "X").encode("ascii")
    if len(kb) < 16: kb += b"\x00" * (16 - len(kb))
    key = kb[:16]
    P_field = b[4:20]
    encP = AES.new(key, AES.MODE_ECB).encrypt(P_field)[:16].hex()
    print(f"g={g} p={p} b={b_int} K={hex(k)}")
    print(f"AES key={key!r}  encP={encP}  match={encP==expected_encP}")
    return key


def main():
    ap = argparse.ArgumentParser(description="解密 ricott HCI 抓包的加密帧")
    ap.add_argument("log", help="btsnoop hci log 路径")
    ap.add_argument("--recover-key", action="store_true", help="从握手恢复密钥")
    ap.add_argument("--key", default=DEFAULT_KEY.decode(), help="16 字节密钥(ASCII)")
    ap.add_argument("--out", help="导出解密 JSON 到文件")
    args = ap.parse_args()

    frames = extract_frames(args.log)
    print(f"提取 {len(frames)} 帧")
    key = args.key.encode() if isinstance(args.key, str) else args.key
    if args.recover_key:
        key = recover_key(frames)
        print("使用恢复的密钥:", key)

    from Crypto.Cipher import AES
    cipher = AES.new(key, AES.MODE_ECB)
    results = []
    for f in frames:
        if f["channel"] not in (3, 4): continue
        dec = cipher.decrypt(f["body"]).rstrip(b"\x00")
        txt = dec.decode("utf-8", "replace")
        results.append({"sn": f["msg_sn"], "ch": f["channel"], "it": f["interactive"], "json": txt})
        print(f"  ch{f['channel']} it{f['interactive']} sn{f['msg_sn']}: {txt[:300]}")
    if args.out:
        json.dump(results, open(args.out, "w"), ensure_ascii=False, indent=2)
        print(f"已导出 {args.out}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
