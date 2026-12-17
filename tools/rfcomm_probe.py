# -*- coding: utf-8 -*-
"""ricott 真机底层探测：SDP 服务枚举 + RFCOMM channel 1 直连 + DH hello。

这是 verify_protocol.py 的底层版。实测发现：macOS 自动创建的 /dev/cu.Pro-* 串口节点
写数据零回包；必须用 IOBluetooth 直接开 RFCOMM channel 1。且冷连 SPP 时设备对
hello 甚至垃圾帧都沉默——疑似要求先有 BLE/MiOT 认证会话作为前置（见下）。

前置：
  1. 打印机开机、在范围内、已配对
  2. 运行本脚本的 App 要有蓝牙权限（系统设置 → 隐私与安全 → 蓝牙）
  3. pip install pyobjc-framework-IOBluetooth pycryptodome（或用 WorkBuddy 内置 pyobjc）

运行：
  python3 tools/rfcomm_probe.py
  python3 tools/rfcomm_probe.py --repeat 5     # 多试几次
  python3 tools/rfcomm_probe.py --junk         # 发垃圾帧测试设备是否在任何 SPP 数据上有反应
"""
import argparse
import os
import sys
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from xiaomi_photo_printer import protocol as P  # noqa (占位，实际下面用相对路径)

import IOBluetooth
from Foundation import NSObject, NSRunLoop, NSDate

ADDR = "F0-13-C1-5B-EF-EB"
CHANNEL = 1


def sdp_scan(dev):
    dev.performSDPQuery_(__import__("objc").NULL)
    time.sleep(2.5)
    out = []
    for s in dev.services() or []:
        name = s.getServiceName()
        attrs = s.attributes() or {}
        if name is None and "00001101" in str(attrs.get(1, "")).replace(" ", ""):
            name = "SerialPort"
        # 用专用 API 读 RFCOMM channel（attribute 4 正则容易抓错数字）
        try:
            err, cid = s.getRFCOMMChannelID_(None)
            ch = cid if err == 0 else None
        except Exception:
            ch = None
        out.append((name, ch, str(attrs.get(1, ""))))
    return out


def serial_channel(dev):
    """从 SDP 里找 SPP（UUID 00001101）对应的真实 RFCOMM channel。"""
    for s in dev.services() or []:
        attrs = s.attributes() or {}
        uuid1 = str(attrs.get(1, "")).replace(" ", "")
        # SPP service class UUID = 00001101
        if "00001101" in uuid1:
            err, cid = s.getRFCOMMChannelID_(None)
            if err == 0:
                return cid
    return CHANNEL  # fallback


def pump(seconds):
    t0 = time.time()
    while time.time() - t0 < seconds:
        NSRunLoop.currentRunLoop().runUntilDate_(NSDate.dateWithTimeIntervalSinceNow_(0.2))


def main():
    ap = argparse.ArgumentParser(description="ricott RFCOMM 底层探测")
    ap.add_argument("--repeat", type=int, default=3)
    ap.add_argument("--junk", action="store_true")
    ap.add_argument("--wait", type=float, default=3.0)
    args = ap.parse_args()

    dev = IOBluetooth.IOBluetoothDevice.deviceWithAddressString_(ADDR)
    if dev is None:
        print("✗ 找不到设备（先在系统蓝牙里配对）"); return 2
    if not dev.isConnected():
        print("openConnection:", dev.openConnection()); time.sleep(2)
    print(f"设备: {dev.name()}  connected={dev.isConnected()}")

    svcs = sdp_scan(dev)
    print(f"\n=== SDP 服务 ({len(svcs)}) ===")
    for name, ch, uuid in svcs:
        print(f"  {name!r:14} RFCOMM ch={ch}  UUID={uuid}")

    cid = serial_channel(dev)
    print(f"\nSPP (00001101) -> RFCOMM channel {cid}（文档写 1，以 SDP 实测为准）")

    buf = bytearray()
    events = []
    class RFDelegate(NSObject):
        def rfcommChannelDidConnect_(self, ch): events.append("CONNECTED")
        def rfcommChannelDidDisconnect_(self, ch): events.append("DISCONNECTED")
        def rfcommChannelData_length_(self, data, length):
            buf.extend(bytes(data)); events.append(f"DATA:{length}")
    d = RFDelegate.alloc().init()

    # pyobjc 把 out 参数展开成第 1 个入参，传 None
    err, ch = dev.openRFCOMMChannelSync_withChannelID_delegate_(None, cid, d)
    print(f"\n=== RFCOMM channel {cid} ===\nopen err={err} isOpen={ch.isOpen() if ch else 'N/A'}")
    if err != 0 or ch is None:
        print("✗ 打不开 RFCOMM 通道"); return 3

    payload = (bytes.fromhex(
        "7E 64 00 FF 10 03 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 FF 7E"
    ) if args.junk else P.build_hello(1))
    label = "垃圾帧" if args.junk else "DH hello"

    for i in range(args.repeat):
        werr = ch.writeSync_length_(bytes(payload), len(payload))
        print(f"{label}#{i+1}: write err={werr}")
        pump(args.wait)
        if buf:
            break

    print(f"\n结果: events={events}")
    if buf:
        print(f"✓ 收到 {len(buf)}B: {' '.join(f'{x:02X}' for x in buf[:64])}")
        print("  → 设备响应 SPP！可以继续跑 verify_protocol.py 验证 DH 流程。")
    else:
        print("✗ 零回包。设备对 SPP 数据完全沉默（连垃圾帧都不回），")
        print("  与逆向文档一致：疑似要求先完成 BLE/MiOT 认证会话，冷连 SPP 不响应。")
        print("  下一步：需先走米家 BLE 认证（0xFE95 REGISTER 流程）再切 SPP，")
        print("  或抓 HCI 日志确认设备端 SPP server 的门控条件。")
    return 0


if __name__ == "__main__":
    sys.exit(main())
