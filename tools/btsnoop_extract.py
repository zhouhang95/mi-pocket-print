# -*- coding: utf-8 -*-
"""从 Android HCI snoop (btsnoop) 日志里还原 ricott 的 0x7E 打印帧。

零第三方依赖，纯 Python 解析。处理链路：
  btsnoop 文件 → HCI ACL 包 → H2 帧(1-byte hdr, BC/EE/PS) → L2CAP → RFCOMM →
  透明字节流 → 按 0x7E 定界拆帧 → 解析帧字段 → 识别 DH 握手 / JSON-RPC / 文件帧。

关键点：SPP 是透明串口流，一帧可能被拆到多个 HCI ACL 包，也可能多个帧粘在一个包里，
所以必须按 (connection handle, direction, RFCOMM DLCI) 重组字节流再拆帧。

用法：
  python3 tools/btsnoop_extract.py <btsnoop_hci.log>            # 打印所有帧
  python3 tools/btsnoop_extract.py <log> --key                  # 顺便推导会话密钥
  python3 tools/btsnoop_extract.py <log> --out frames.json      # 导出 JSON
  python3 tools/btsnoop_extract.py --selftest                    # 自测（造 btsnoop 样本验证解析）
"""
import argparse
import json
import os
import struct
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

FRAME_HEAD = 0x7E
VERSION = 0x64
ENCRYPT_OFFSET = {"000": 0, "001": 1024, "010": 2048, "011": 3072,
                  "100": 4096, "101": 5120, "110": 6144}


# ---------------------------------------------------------- btsnoop 文件解析 ---
def read_btsnoop(path):
    """产出 (ts_us, direction, h4_type, h4_payload)。direction: 0=host->ctl 1=ctl->host。"""
    with open(path, "rb") as f:
        header = f.read(16)
        if len(header) < 16 or header[:8] != b"btsnoop\x00":
            raise ValueError("不是 btsnoop 文件（magic 不符）: %r" % header[:8])
        version, linktype = struct.unpack(">II", header[8:16])
        # linktype: 1=H4, 101=H4+ext, 1002(0x3ea)=H4 with extended header (btsnooz 输出)
        recs = []
        while True:
            rh = f.read(24)
            if len(rh) < 24:
                break
            orig_len, cap_len, flags, drops, ts = struct.unpack(">IIIIq", rh)
            pkt = f.read(cap_len)
            if len(pkt) < cap_len:
                break
            direction = (flags >> 1) & 0x1  # bit1=1 -> controller->host
            # 实测 HyperOS/Android16 的 btsnooz_hci.log 虽标 linktype 1002(0x3ea)，
            # 但数据段就是标准 H4（首字节 = HCI 类型 01/02/04），无 extended 头。
            # 若遇到首字节为 0x00 的变体，才按 [0x00,type,len_hi,len_lo] 剥离。
            if linktype in (1002, 101) and len(pkt) >= 4 and pkt[0] == 0x00 and pkt[1] in (1, 2, 4):
                hci_type = pkt[1]
                payload = pkt[4:]
                if payload:
                    recs.append((ts, direction, hci_type, payload))
                continue
            if not pkt:
                continue
            recs.append((ts, direction, pkt[0], pkt[1:]))
    return recs


def parse_acl(payload):
    """解析 H4 ACL 包，产出 (handle, pb, l2cap_payload)。"""
    if len(payload) < 4:
        return None
    handle_field, data_len = struct.unpack("<HH", payload[:4])
    handle = handle_field & 0x0FFF
    pb = (handle_field >> 12) & 0x3
    data = payload[4:4 + data_len]
    return handle, pb, data


def parse_h2(data):
    """解析 H2 (Three-wire) 帧头。返回 (dlci, payload) 或 None。"""
    if not data:
        return None
    b0 = data[0]
    ee, ps = (b0 >> 7) & 0x1, (b0 >> 6) & 0x1
    dlci = (b0 >> 2) & 0x3F
    if ee == 0:  # 单字节头，无 payload
        return dlci, data[1:]
    if ee == 1:  # 两字节头
        if len(data) < 2:
            return None
        return dlci, data[2:]
    return None


def parse_rfcomm(data):
    """解析 L2CAP payload 里的 RFCOMM UIH 帧。

    UIH 帧: address(1) + control(1=0x03) + length(1 或 2) + payload + FCS(1)。
    返回 (dlci, payload)。Android H4 btsnoop 里 L2CAP channel 承载的就是 RFCOMM 帧。
    """
    if not data or len(data) < 4:
        return None
    addr = data[0]
    ctrl = data[1]
    if (ctrl & 0xEF) != 0x03:  # 只认 UIH (0x03/0x13)
        return None
    dlci = (addr >> 2) & 0x3F
    # length 字段：EA=1 时 1 字节，EA=0 时 2 字节
    if data[2] & 0x1:
        length = data[2] >> 1
        off = 3
    else:
        if len(data) < 4:
            return None
        length = ((data[3] << 7) | (data[2] >> 1))
        off = 4
    body = data[off:off + length]
    return dlci, body


# --------------------------------------------------------------- 字节流重组 ---
def reassemble(recs):
    """按 (handle, direction, dlci) 重组 SPP 透明流。

    两级重组：
      1) H4 ACL 分片 -> 完整 L2CAP 包：按 (dir,handle) 收集，pb=0(START) 带 L2CAP 头
         (len+cid)，pb=1(CONTINUE)/pb=2(END) 是纯续接数据无头，拼起来。
      2) L2CAP payload(cid=0x40 RFCOMM 等) -> 去掉 RFCOMM UIH 头 -> 透明字节流。
    一帧可能跨多个 L2CAP 包，多个帧也可能粘在一个包里，最终统一交给 split_frames 拆。
    """
    from collections import OrderedDict
    frags = OrderedDict()
    for ts, direction, h4type, payload in recs:
        if h4type != 0x02:  # 只看 ACL
            continue
        acl = parse_acl(payload)
        if not acl:
            continue
        handle, pb, l2cap = acl
        key = (direction, handle)
        frags.setdefault(key, []).append((pb, l2cap))

    streams = {}
    for (direction, handle), flist in frags.items():
        cur = bytearray()
        cid = None
        completed = []  # (cid, l2cap_payload)
        for pb, l2cap in flist:
            if pb == 0:  # START: 带 L2CAP 头
                if len(l2cap) < 4:
                    continue
                l2len, cid = struct.unpack("<HH", l2cap[:4])
                cur = bytearray(l2cap[4:])
                # 单包情况：payload 已满 l2len，直接完成（无需等 END 包）
                if l2len and len(cur) >= l2len:
                    completed.append((cid, bytes(cur[:l2len])))
                    cur = bytearray()
            elif pb in (1, 2):  # CONTINUE / END: 纯数据
                cur.extend(l2cap)
                if pb == 2:
                    completed.append((cid, bytes(cur)))
                    cur = bytearray()
        for cid, l2payload in completed:
            if not l2payload:
                continue
            rf = parse_rfcomm(l2payload)
            if rf is None:
                continue
            dlci, body = rf
            skey = (handle, direction, dlci)
            streams.setdefault(skey, bytearray()).extend(body)
    return streams


def reassemble_bruteforce(recs):
    """暴力法：按 (dir,handle) 直接拼接 ACL 里的 L2CAP 段（不做 RFCOMM 层解析）。

    真机验证（Redmi K30/Android12 full snoop）：帧直接嵌在 L2CAP 段里，前面虽有
    H2/RFCOMM 头，但只要按 0x7E64 + 长度 + checksum 定界就能提取，比严格分层解析稳健。
    """
    from collections import defaultdict
    streams = defaultdict(bytearray)
    for ts, direction, h4type, payload in recs:
        if h4type != 0x02:
            continue
        acl = parse_acl(payload)
        if not acl:
            continue
        handle, pb, l2cap = acl
        streams[(direction, handle)].extend(l2cap)
    return streams


# ---------------------------------------------------------------- 0x7E 拆帧 ---
def split_frames(stream):
    """从透明字节流里按 0x7E 定界拆帧。

    帧长由 msgAttribute 决定: total = 22 + bodyLen。用长度定位帧尾比找下一个 0x7E 更可靠
    （body 里可能含 0x7E），并校验帧尾确实是 0x7E、checksum 自洽。
    """
    frames = []
    n = len(stream)
    i = 0
    while i < n - 1:
        if stream[i] != FRAME_HEAD or stream[i + 1] != VERSION:
            i += 1
            continue
        if n - i < 22:
            break
        ma = int.from_bytes(stream[i + 18:i + 20], "little")
        blen = ma % 1024 if ma < 8192 else (ma - 8192) % 1024
        total = 22 + blen
        if i + total <= n and stream[i + total - 1] == FRAME_HEAD:
            frame = bytes(stream[i:i + total])
            # checksum 校验: sum[1:-2] & 0xFF == frame[-2]
            if (sum(frame[1:-2]) & 0xFF) == frame[-2]:
                frames.append(frame)
                i += total
                continue
        # 长度/校验不匹配，可能是脏数据，往后挪一个字节重同步
        i += 1
    return frames


def parse_frame(frame):
    if len(frame) < 22:
        return None
    ma = int.from_bytes(frame[18:20], "little")
    blen = ma % 1024 if ma < 8192 else (ma - 8192) % 1024
    if len(frame) < 22 + blen:
        return None
    return {
        "channel": frame[3],
        "interactive": frame[4],
        "encoding": frame[5],
        "arc_msg_sn": int.from_bytes(frame[6:10], "little"),
        "msg_sn": int.from_bytes(frame[10:14], "little"),
        "pkg_total": int.from_bytes(frame[14:16], "little"),
        "pkg_num": int.from_bytes(frame[16:18], "little"),
        "msg_attr": ma,
        "body": bytes(frame[20:20 + blen]),
        "chksum": frame[-2],
        "raw": bytes(frame),
    }


CH_NAME = {1: "数据", 2: "文件", 3: "加密数据", 4: "加密文件", 255: "认证"}
IT_NAME = {6: "请求", 7: "响应", 16: "client-hello", 17: "server-hello",
           18: "client-confirm", 19: "server-confirm"}


def describe(f):
    ch, it = f["channel"], f["interactive"]
    b = f["body"]
    extra = ""
    if ch == 255 and it == 16:
        extra = f' body="{b.decode("latin1", "replace").strip(chr(0))}"'
    elif ch == 255 and it == 17 and len(b) >= 36:
        extra = f" G={b[0:4].hex()} P={b[4:20].decode('latin1')} RA={b[20:36].decode('latin1')}"
    elif ch == 255 and it == 18 and len(b) >= 32:
        extra = f" RB={b[0:16].decode('latin1')} encP={b[16:32].hex()}"
    elif ch == 255 and it == 19:
        extra = f' body="{b.decode("latin1", "replace").strip(chr(0))}"'
    return (f"ch={ch:3d}({CH_NAME.get(ch,'?'):5}) it={it:2d}({IT_NAME.get(it,'?'):14}) "
            f"enc={f['encoding']} msgAttr={f['msg_attr']:5d} bodylen={len(b):4d}{extra}")


# ------------------------------------------------------------ 会话密钥推导 ---
def infer_key(frames):
    """从 server-hello (G,P,RA) + client-confirm (RB) 推导 AES 会话密钥 K。"""
    sh = next((f for f in frames if f["channel"] == 255 and f["interactive"] == 17), None)
    cf = next((f for f in frames if f["channel"] == 255 and f["interactive"] == 18), None)
    if not sh or not cf:
        return None
    b = sh["body"]
    if len(b) < 36:
        return None
    P = int(b[4:20].decode("latin1"), 16)
    RA = int(b[20:36].decode("latin1"), 16)
    Gfield = b[0:4]
    g = int(Gfield.decode("latin1").rstrip("\x00"), 16)
    RB = int(cf["body"][0:16].decode("latin1"), 16)
    # K = RA^b mod P，但不知 b；用离散对数从 RB=G^b mod P 求 b（P 是 64bit，sympy 可做）
    try:
        from sympy.ntheory.residue_ntheory import discrete_log
        b_int = discrete_log(P, RB, g)
    except Exception as e:
        return {"error": f"需要 sympy 求离散对数: {e}", "g": g, "p": P, "ra": RA, "rb": RB}
    K = pow(RA, b_int, P)
    kb = format(K, "X").encode("ascii")
    if len(kb) < 16:
        kb = kb + b"\x00" * (16 - len(kb))
    key = kb[:16]
    return {"g": g, "p": hex(P), "b": b_int, "key_hex": key.hex(), "key_ascii": key.decode("latin1")}


# ------------------------------------------------------------------ 自测 ---
def selftest():
    """造一个含 DH 握手的 btsnoop 样本，验证解析链路（纯 stdlib，零外部依赖）。"""
    import struct as st

    def make_btsnoop_record(ts, flags, pkt):
        return st.pack(">IIIIq", len(pkt), len(pkt), flags, 0, ts) + pkt

    def build_frame(channel, interactive, encoding, arc_sn, msg_sn, etype, body):
        """内联的 0x7E 帧构造器（与协议一致，仅用于自测造样本）。"""
        if isinstance(body, str):
            body = body.encode()
        n = len(body)
        f = bytearray(22 + n)
        f[0], f[1], f[2] = 0x7E, 0x64, 0x00
        f[3], f[4], f[5] = channel, interactive, encoding
        f[6:10] = arc_sn.to_bytes(4, "little")
        f[10:14] = msg_sn.to_bytes(4, "little")
        f[18:20] = (n + ENCRYPT_OFFSET[etype]).to_bytes(2, "little")
        f[20:20 + n] = body
        f[-2] = (sum(f) - 126) & 0xFF
        f[-1] = 0x7E
        return bytes(f)

    # 造一个 hello 帧作为 SPP payload
    hello = build_frame(255, 16, 3, 1, 1, "101", b"hello")

    # H4 ACL(handle=0x100) + L2CAP(cid=0x40) + RFCOMM UIH 帧 + hello
    # RFCOMM UIH: addr=(dlci=1<<2|EA)=0x07, ctrl=0x03(UIH), len(7bit<<1|1), payload
    rf = bytes([0x07, 0x03, (len(hello) << 1) | 1]) + hello
    l2 = st.pack("<HH", len(rf), 0x0040) + rf
    acl = st.pack("<HH", 0x0100, len(l2)) + l2
    pkt = b"\x02" + acl

    buf = b"btsnoop\x00" + st.pack(">II", 1, 1)  # version1, linktype=H4
    buf += make_btsnoop_record(0, 0, pkt)  # direction host->ctl
    tmp = "/tmp/_selftest_btsnoop.log"
    open(tmp, "wb").write(buf)

    recs = read_btsnoop(tmp)
    assert len(recs) == 1, recs
    streams = reassemble(recs)
    assert streams, "重组失败"
    allframes = []
    for stm in streams.values():
        allframes += [parse_frame(f) for f in split_frames(stm)]
    allframes = [f for f in allframes if f]
    assert len(allframes) == 1 and allframes[0]["channel"] == 255, allframes
    print("自测1 通过：从合成的 btsnoop 里正确还原出 1 个认证帧 (ch255 it16)。")
    print("  " + describe(allframes[0]))

    # 自测 2：四帧握手 + 跨多个 ACL 包拆分 + 两帧粘在一个包里
    def frac(n):
        return bytes([0x07, 0x03, (n << 1) | 1])
    srv_body = b"0003" + b"E6969D3D495BE32C" + b"1234567890ABCDEF"
    frames = [
        build_frame(255, 16, 3, 1, 1, "101", b"hello"),
        build_frame(255, 17, 3, 2, 2, "101", srv_body),
        build_frame(255, 18, 3, 3, 3, "101", b"0123456789ABCDEF" + b"\x00" * 16),
        build_frame(255, 19, 3, 4, 4, "101", b"ok\x00"),
    ]
    def acl_pkt(seq, payload, direction=0):
        rf = frac(len(payload)) + payload
        l2 = st.pack("<HH", len(rf), 0x0040) + rf
        acl = st.pack("<HH", 0x0100, len(l2)) + l2
        # direction 用 flags bit1 区分；host->ctl=0, ctl->host=2
        return st.pack(">IIIIq", len(b"\x02" + acl), len(b"\x02" + acl),
                       (2 if direction else 0), 0, seq) + b"\x02" + acl
    buf2 = b"btsnoop\x00" + st.pack(">II", 1, 1)
    # 第1帧拆成3段ACL包
    f0 = frames[0]
    for k in range(3):
        buf2 += acl_pkt(k, f0[k * 9:(k + 1) * 9])
    # 第2、3帧粘在一个ACL包里（同方向）
    buf2 += acl_pkt(3, frames[1] + frames[2])
    # 第4帧单独
    buf2 += acl_pkt(4, frames[3])
    tmp2 = "/tmp/_selftest_btsnoop2.log"
    open(tmp2, "wb").write(buf2)
    recs2 = read_btsnoop(tmp2)
    streams2 = reassemble(recs2)
    got = []
    for stm in streams2.values():
        got += [parse_frame(f) for f in split_frames(stm)]
    got = [f for f in got if f]
    its = sorted(f["interactive"] for f in got)
    assert its == [16, 17, 18, 19], f"期望握手四步, 得到 {its}"
    print("自测2 通过：跨 ACL 拆包 + 两帧粘包后，正确还原 DH 握手四步 it=", its)
    os.remove(tmp2)
    os.remove(tmp)


def main():
    ap = argparse.ArgumentParser(description="从 btsnoop 还原 ricott 0x7E 帧")
    ap.add_argument("log", nargs="?", help="btsnoop_hci.log 路径")
    ap.add_argument("--key", action="store_true", help="推导会话密钥（需 sympy）")
    ap.add_argument("--out", help="导出帧列表 JSON")
    ap.add_argument("--selftest", action="store_true")
    args = ap.parse_args()

    if args.selftest:
        selftest(); return 0
    if not args.log:
        ap.print_help(); return 1

    recs = read_btsnoop(args.log)
    print(f"读取 {len(recs)} 条 HCI 记录")

    # 优先暴力法（真机验证过），它按 (dir,handle) 拼 L2CAP 段，最稳
    streams = reassemble_bruteforce(recs)
    print(f"重组出 {len(streams)} 条字节流: " +
          ", ".join(f"dir={k[0]}/h={k[1]:03x}({len(v)}B)" for k, v in streams.items()))

    allframes = []
    for key, stm in streams.items():
        fs = [parse_frame(f) for f in split_frames(stm)]
        fs = [f for f in fs if f]
        for f in fs:
            f["_stream"] = f"dir={key[0]}/h={key[1]:03x}"
        allframes += fs
        print(f"  流 {key}: 拆出 {len(fs)} 帧")
    # 去重（同一帧可能在多个 handle 出现）
    seen = set(); dedup = []
    for f in allframes:
        sig = (f["channel"], f["interactive"], f["msg_sn"], f["body"].hex())
        if sig in seen: continue
        seen.add(sig); dedup.append(f)
    allframes = dedup
    allframes.sort(key=lambda f: (f["msg_sn"], f["interactive"]))
    print(f"\n=== 共 {len(allframes)} 个 0x7E 帧 ===")
    for f in allframes:
        print("  " + describe(f))

    if args.key:
        print("\n=== 会话密钥推导 ===")
        print(json.dumps(infer_key(allframes), ensure_ascii=False, indent=2))

    if args.out:
        out = []
        for f in allframes:
            d = {k: (v.hex() if isinstance(v, bytes) else v) for k, v in f.items()}
            out.append(d)
        with open(args.out, "w") as fp:
            json.dump(out, fp, ensure_ascii=False, indent=2)
        print(f"\n已导出 {args.out}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
