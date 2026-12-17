# Android HCI 抓包指引（ricott 协议闭环验证）

目的：抓取米家 App 与打印机的完整蓝牙 HCI 流量，还原 `0x7E` 帧，  
确认国内 ricott 的 DH 握手 + AES-128-ECB（encType=5）流程，关闭 `REVERSE_ENGINEERING.md` 里的开放问题。

## 为什么必须走 HCI（而不是 Mac 直连）

真机实测（2026-12-17）已确认：SPP 通道存在（SDP 里 UUID `00001101`），但**冷连 SPP 时设备对  
hello / 垃圾帧都零回包**——设备要求同一会话内先完成 BLE 侧的 MiOT 绑定认证，才接受 SPP 命令。  
米家 App 的流程正是「BLE 认证 → 断开 → 切 SPP」。只有 HCI 抓包能看到这个完整切换过程。

## 一、准备（Mac 侧）

1. 装 adb（Homebrew 在本沙箱受限，请在**你自己的终端**里装）：
   ```bash
   brew install android-platform-tools
   adb version
   ```

2. 准备一根 USB 线，Android 手机开启「USB 调试」。
3. 确认解析脚本可用：`cd tools && python3 btsnoop_extract.py --selftest`（应输出两条"通过"）。

## 二、手机侧开启 HCI 日志

1. 设置 → 关于手机 → 连点「版本号」7 次，开启开发者选项。
2. 开发者选项里打开 **「启用蓝牙 HCI 信息收集日志」**（Bluetooth HCI snoop log）。
3. **关键**：开关一次手机蓝牙（关→开），否则日志不开始记录。
4. 手机连接电脑，`adb devices` 应看到设备（`unauthorized` 则手机上点允许）。

## 三、复现打印流程（开始抓包）

1. （可选）先清空旧日志：`adb shell rm -f /data/misc/bluetooth/logs/btsnoop_hci.log`
2. 打开米家 App → 进入打印机插件。
3. **完整走一遍**：如果设备已绑定，先「连接」；然后打印一张测试图。  
   这是为了捕获 BLE 认证 + 切 SPP + DH 握手 + print_job + 文件传输的完整链路。
   > 想抓到认证全过程，最彻底是在米家里「删除设备 → 重新添加 → 打印」。
4. 打印开始出纸后，即可停止抓包：关掉「启用蓝牙 HCI 日志」，再开关一次蓝牙。

## 四、导出日志

### ★ 小米 / Redmi / HyperOS（实测 Android 16，机型 2510DRK44C）
文件名是 **`btsnooz_hci.log`**（注意是 nooz 不是 noop），无 root 时**不在普通路径**，
只能通过 bugreport 拿到。而且该文件**本身就是标准 btsnoop 格式**（magic `btsnoop\0`、
linktype `0x3ea`），**不需要 btsnooz.py 解码**，直接喂给解析器即可。

**一键脚本**（本项目已验证）：
```bash
cd tools
python3 capture_and_parse.py        # 自动 bugreport → 解压 → 找日志 → 解析 → 打印帧
```
约 4 分钟（bugreport 较慢）。它会找 `FS/data/misc/bluetooth/logs/btsnooz_hci.log`，
复制为 `hci_latest.log`，再调 `btsnoop_extract.py`。

手工方式：
```bash
adb bugreport bugreport.zip
unzip bugreport.zip -d br/
find br/FS/data/misc/bluetooth/logs -iname '*btsnoop*' -o -iname '*btsnooz*'
cp br/FS/data/misc/bluetooth/logs/btsnooz_hci.log ./hci_latest.log
python3 tools/btsnoop_extract.py hci_latest.log
```

### 其它机型（标准路径）
- Android 8+：`/data/misc/bluetooth/logs/btsnoop_hci.log`（需 root）
- 老机型 ≤7：`/sdcard/btsnoop_hci.log`

### 前置检查（很重要）
```bash
adb shell "dumpsys bluetooth_manager | grep snoop_logger_tracing"   # 应为 [■]
adb shell "dumpsys bluetooth_manager | grep sSnoopLogSettingAtEnable"
# 若显示 EMPTY，记录的数据极少（多为 HCI 控制包）。需在开发者选项确认日志开关已开+已开关一次蓝牙
```

## 五、解析

```bash
cd tools
python3 btsnoop_extract.py ../btsnoop_hci.log            # 打印所有还原出的 0x7E 帧
python3 btsnoop_extract.py ../btsnoop_hci.log --out frames.json
python3 btsnoop_extract.py ../btsnoop_hci.log --key     # 尝试推导会话密钥（需 pip install sympy）
```

脚本会：

- 解析 btsnoop → HCI ACL → L2CAP → RFCOMM，按连接把手/方向/DLCI **重组透明流**  
  （处理一帧拆成多个 ACL 包、多帧粘在一个包里的情况）
- 按 `0x7E` 定界拆帧，解析每帧 channel / interactive / encoding / msgAttribute / body
- 识别 DH 握手四步（it16/17/18/19）、打印 `G/P/RA/RB`，并可读出加密的 `print_job` JSON

## 六、判断标准（闭环条件）

若在日志里看到完整四步：

```
it16 ch255  "hello"
it17 ch255  G | P | RA        (36B)
it18 ch255  RB | AES-ECB(K,P)[:16]   (32B)
it19 ch255  "ok"
```

且之后 channel 3 出现 `msgAttribute = bodyLen + 5120`（即 encType `101` = AES-ECB）的加密 JSON 帧，  
则**国内 ricott = encType 5，与海外 ricotg / 本笔记协议完全一致，开放问题关闭**。

若握手结构不同（比如走 RC4 token 或其它帧头），则是新发现，据实记录后继续逆向。

## 附：解析器能力边界

- 只处理 H4 / H4+ext linktype 的 btsnoop（Android 标准）。
- 若 RFCOMM 用了非 UIH 帧（极少见）会自动跳过。
- 密钥推导依赖从 `RB = G^b mod P` 求离散对数（P 为 64bit，sympy 可算但可能较慢）；  
  仅 `--key` 时才需要，帧还原本身零依赖。
