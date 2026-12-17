# -*- coding: utf-8 -*-
"""一键：adb bugreport -> 提取 HCI snoop -> 解析 ricott 0x7E 帧。

针对小米/Redmi/HyperOS（Android 16 实测）：日志在 bugreport zip 的
FS/data/misc/bluetooth/logs/btsnooz_hci.log，本身就是标准 btsnoop（linktype 0x3ea）。

前置：打印机开机 + 米家里点过「连接」（触发 BLE 认证/SPP/DH 握手）+ HCI 日志开关已开 + adb 已授权。
运行：python3 tools/capture_and_parse.py [--bugreport 已有的zip路径]
"""
import argparse
import glob
import os
import shutil
import subprocess
import sys
import time
import zipfile

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(HERE)


def run(cmd, **kw):
    print("+ " + " ".join(cmd), flush=True)
    return subprocess.run(cmd, **kw)


def find_log_in_dir(d):
    pats = ["**/btsnooz_hci.log", "**/btsnoop_hci.log", "**/*btsnoop*.log", "**/*btsnooz*"]
    for pat in pats:
        hits = glob.glob(os.path.join(d, pat), recursive=True)
        if hits:
            # 优先非 .last 的当前日志
            hits.sort(key=lambda p: (p.endswith(".last"), -os.path.getsize(p)))
            return hits[0]
    return None


def main():
    ap = argparse.ArgumentParser(description="bugreport -> hci -> 帧解析")
    ap.add_argument("--bugreport", help="复用已有 bugreport zip，跳过抓取")
    ap.add_argument("--keep", action="store_true", help="保留解压目录和 zip")
    args = ap.parse_args()

    # 0. 检查 adb 设备
    r = run(["adb", "devices"], capture_output=True, text=True)
    print(r.stdout.strip())
    if "device\n" not in r.stdout and not r.stdout.strip().endswith("\tdevice"):
        if "\tdevice" not in r.stdout:
            print("✗ 没有授权的 adb 设备"); return 2

    zip_path = args.bugreport
    if not zip_path:
        # 1. 抓 bugreport（这一步耗时）
        zip_path = os.path.join(ROOT, "bugreport.zip")
        print("\n[*] 抓 bugreport（约 3-4 分钟，请耐心）...", flush=True)
        t0 = time.time()
        r = run(["adb", "bugreport", zip_path])
        if r.returncode != 0 or not os.path.exists(zip_path):
            print("✗ bugreport 失败"); return 3
        print(f"[*] 完成，用时 {time.time()-t0:.0f}s，大小 {os.path.getsize(zip_path)/1e6:.1f}MB")

    # 2. 解压找日志
    extract_dir = os.path.join(ROOT, "_bugreport_extract")
    if not os.path.exists(extract_dir):
        os.makedirs(extract_dir)
    print("\n[*] 解压 bugreport...", flush=True)
    with zipfile.ZipFile(zip_path) as z:
        # 只解压 bluetooth logs 相关，加快速度
        members = [m for m in z.namelist()
                   if "bluetooth/logs" in m.lower() and ("btsnoop" in m.lower() or "btsnooz" in m.lower())]
        if not members:
            print("✗ bugreport 里没有 bluetooth logs"); return 4
        for m in members:
            z.extract(m, extract_dir)
            print("  提取:", m)

    log_src = find_log_in_dir(extract_dir)
    if not log_src:
        print("✗ 找不到日志文件"); return 4
    log_dst = os.path.join(ROOT, "hci_latest.log")
    shutil.copy(log_src, log_dst)
    print(f"[*] 日志: {log_src} -> {log_dst} ({os.path.getsize(log_dst)}B)")

    # 3. 解析
    print("\n[*] 解析 0x7E 帧...", flush=True)
    r = run([sys.executable, os.path.join(HERE, "btsnoop_extract.py"), log_dst])
    if r.returncode != 0:
        print("✗ 解析失败"); return 5

    # 4. 提示
    print("\n=== 判断 ===")
    print("若上面列出了 it16/17/18/19 四步 + channel3 帧 → 国内 ricott 是 encType=5，闭环完成。")
    print("若 0 帧 → 抓日志时没在米家里点「连接」打印机（或日志模式是 EMPTY），需重新操作后再抓。")

    if not args.keep:
        shutil.rmtree(extract_dir, ignore_errors=True)
        if not args.bugreport:
            os.remove(zip_path)
    return 0


if __name__ == "__main__":
    sys.exit(main())
