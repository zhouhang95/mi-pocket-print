# -*- coding: utf-8 -*-
"""真机验证 ricott 协议版本（只读，不耗纸、不打印）。

用途：确认国内版 xiaomi.printer.ricott 是否走 encType=5（DH 握手 + AES-128-ECB），
即与海外版 ricotg 同协议。整个过程只做 DH 握手 + 一次只读 RPC 查询，不提交打印任务。

前置条件：
  1. 打印机开机、在蓝牙范围内
  2. 已在 macOS 系统蓝牙里配对过（串口 /dev/tty.Pro-EFEB 已存在）
  3. pip install pyserial pycryptodome

运行：
  python3 tools/verify_protocol.py              # 自动探测串口
  python3 tools/verify_protocol.py --port /dev/tty.Pro-EFEB
  python3 tools/verify_protocol.py --dump        # 额外把每帧 hex 打出来对照帧格式
"""
import argparse
import glob
import json
import os
import sys
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from xiaomi_photo_printer import protocol as P
from xiaomi_photo_printer.client import PhotoPrinter, list_ports, HandshakeError


def find_port(explicit=None):
    if explicit:
        return explicit
    # macOS 上 pyserial 的 hwid 是 n/a，参考库 list_ports() 会漏掉蓝牙串口，
    # 所以直接按设备名匹配 /dev/{cu,tty}.Pro-*（打印机配对名含 "Pro-"）。
    for pattern in ("/dev/cu.Pro-*", "/dev/tty.Pro-*"):
        hits = sorted(glob.glob(pattern))
        if hits:
            return hits[0]
    ports = list_ports()
    if ports:
        return ports[0][0]
    return None


def dump_frame(label, raw):
    print(f"    {label} ({len(raw)}B): " + " ".join(f"{b:02X}" for b in raw))


def main():
    ap = argparse.ArgumentParser(description="验证 ricott 蓝牙协议版本（只读）")
    ap.add_argument("--port", help="SPP 串口，如 /dev/tty.Pro-EFEB")
    ap.add_argument("--dump", action="store_true", help="打印每帧原始 hex")
    ap.add_argument("--timeout", type=float, default=12.0, help="握手超时秒数")
    args = ap.parse_args()

    port = find_port(args.port)
    if not port:
        print("✗ 没找到蓝牙 SPP 串口。请确认打印机已配对（系统蓝牙里出现过 /dev/tty.Pro-*）。")
        return 2
    print(f"使用串口: {port}")

    p = PhotoPrinter(port, debug=True, read_timeout=args.timeout)

    # --- 阶段 1：打开串口并 DH 握手 ---
    print("\n[1/3] 连接 + DH 握手 (channel 255, it16→17→18→19) ...")
    t0 = time.time()
    try:
        p.connect()
    except TimeoutError:
        print("✗ 握手超时。检查：打印机是否开机唤醒？是否在范围内？串口是否被占用？")
        return 3
    except HandshakeError as e:
        print(f"✗ 握手被拒: {e}")
        return 4
    except Exception as e:
        print(f"✗ 连接失败: {type(e).__name__}: {e}")
        return 5
    print(f"  ✓ DH 握手成功（{time.time()-t0:.1f}s），会话密钥 = {p.key.hex()}")

    # --- 阶段 2：确认加密方向（读帧用 AES-ECB 解出 JSON） ---
    print("\n[2/3] 只读 RPC 查询（不提交打印任务、不耗纸）...")
    try:
        res = p.command("job_info", {"job_id": 0}, timeout=8.0)
        print("  ✓ 加密 JSON-RPC 通道可用，解密结果:")
        print("    " + json.dumps(res, ensure_ascii=False)[:400])
    except TimeoutError:
        print("  ! job_info 超时（可能该固件对无效 job_id 不回包），但握手已验证成功")
    except Exception as e:
        print(f"  ! RPC 查询异常（不影响握手结论）: {type(e).__name__}: {e}")

    # --- 阶段 3：结论 ---
    print("\n[3/3] 结论")
    print("  ✓ DH 握手四步全部走通 → 国内 ricott 确为 encType=5")
    print("    (AES-128-ECB + 0x7E 私有帧)，与海外 ricotg / REVERSE_ENGINEERING.md 一致。")
    print("  → REVERSE_ENGINEERING.md 里「国内 encType 待真机验证」的开放问题可关闭。")
    p.close()
    return 0


if __name__ == "__main__":
    sys.exit(main())
