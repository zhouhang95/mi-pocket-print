# -*- coding: utf-8 -*-
"""用 HCI 抓包拿到的真机原始 0x7E 帧在 Mac 上重放，验证 SPP 是否响应。

与 rfcomm_probe.py 的区别：
  - 帧来自真机抓包（frames.json），msg_sn=20..，是米家 App 真实会话里的字节；
  - rfcomm_probe.py 用的是海外库 build_hello(1)，msg_sn=1，格式对但序列号/上下文不同。

若设备对真机帧仍零回包 → 确认需要 BLE/MiOT 认证会话作为前置；
若响应 → 说明之前只是帧上下文不对，Mac 客户端可直接走 SPP。

用法：
  python3 tools/replay_real_frame.py            # 写真机 it16 hello
  python3 tools/replay_real_frame.py --all      # 连续发 it16/17/18/19 真机帧
  python3 tools/replay_real_frame.py --wait 6   # 每次等待秒数
"""
import argparse
import json
import os
import sys
import time

import IOBluetooth
from Foundation import NSObject, NSRunLoop, NSDate

ADDR = "F0-13-C1-5B-EF-EB"
ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))


def sdp_serial_channel(dev):
    dev.performSDPQuery_(__import__("objc").NULL)
    time.sleep(2.5)
    for s in dev.services() or []:
        attrs = s.attributes() or {}
        uuid = str(attrs.get(1, "")).replace(" ", "")
        name = s.getServiceName() or ""
        if "00001101" in uuid or "SerialPort" in name or "serial" in name.lower():
            try:
                err, cid = s.getRFCOMMChannelID_(None)
                if err == 0:
                    return cid
            except Exception:
                pass
    return None


def load_real_frames():
    frames = json.load(open(os.path.join(ROOT, "frames.json"), encoding="utf-8"))
    hs = {}
    for f in frames:
        if f.get("channel") == 255 and f.get("interactive") in (16, 17, 18, 19):
            # 取每个 it 的第一个（去重）
            hs.setdefault(f["interactive"], bytes.fromhex(f["raw"]))
    return hs


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--all", action="store_true", help="连续发 it16/17/18/19")
    ap.add_argument("--wait", type=float, default=5.0)
    ap.add_argument("--repeat", type=int, default=2)
    args = ap.parse_args()

    hs = load_real_frames()
    print("真机握手帧（来自 HCI 抓包）:")
    for it in sorted(hs):
        print(f"  it{it}: {hs[it].hex()}  ({len(hs[it])}B)")

    dev = IOBluetooth.IOBluetoothDevice.deviceWithAddressString_(ADDR)
    if not dev.isConnected():
        dev.openConnection()
        time.sleep(2)
    print(f"\n连接状态: {dev.isConnected()}")

    cid = sdp_serial_channel(dev)
    print(f"SDP SerialPort -> RFCOMM channel {cid}")
    if cid is None:
        cid = 1
        print("  SDP 未找到，回退 channel 1")

    buf = bytearray()
    events = []

    class RFDelegate(NSObject):
        def rfcommChannelDidConnect_(self, ch):
            events.append("CONNECTED")

        def rfcommChannelDidDisconnect_(self, ch):
            events.append("DISCONNECTED")

        def rfcommChannelData_length_(self, data, length):
            buf.extend(bytes(data))
            events.append(f"DATA:{length}")
            print(f"  [RX {length}B]: {' '.join(f'{x:02X}' for x in bytes(data)[:48])}")

    d = RFDelegate.alloc().init()
    err, ch = dev.openRFCOMMChannelSync_withChannelID_delegate_(None, cid, d)
    print(f"RFCOMM open err={err} isOpen={ch.isOpen() if ch else 'N/A'}")
    if err != 0 or ch is None:
        return 3

    def pump(sec):
        t0 = time.time()
        while time.time() - t0 < sec:
            NSRunLoop.currentRunLoop().runUntilDate_(NSDate.dateWithTimeIntervalSinceNow_(0.2))
            if buf:
                return

    payloads = [hs[it] for it in ([16, 17, 18, 19] if args.all else [16])]
    for rep in range(args.repeat):
        for p in payloads:
            werr = ch.writeSync_length_(bytes(p), len(p))
            print(f"write {p[4]:02d} ({len(p)}B) err={werr}")
            pump(args.wait)
            if buf:
                break
        if buf:
            break

    print(f"\n=== 结果 ===")
    print(f"events={events}")
    if buf:
        print(f"✓ 收到 {len(buf)}B: {' '.join(f'{x:02X}' for x in buf[:96])}")
        print("  → 设备对真机帧有响应！Mac 客户端可直接走 SPP。")
    else:
        print("✗ 仍零回包 → 即使真机原始帧也不响应，坐实 BLE/MiOT 认证会话门控。")
    try:
        ch.closeChannel()
    except Exception:
        pass
    return 0


if __name__ == "__main__":
    sys.exit(main())
