# 米家 App 逆向分析笔记（打印机协议）

## 素材来源

- 下载页：`https://link.vvstc.com/index.html?id=com.xiaomi.smarthome`（vivo 应用商店 H5）
- APK：`tools/mi-home.apk`，米家 `com.xiaomi.smarthome` v11.10.701，268MB
- 解包：`tools/mi-home/`
- 反编译：`jadx -r -d jadx_out mi-home/classes56.dex`，源码在 `tools/jadx_out/sources/`

## vivo 应用商店 APK 下载方法（可复用）

```bash
# 1. 查应用信息（form 编码，needDownloadUrl=true 才会返回下载地址）
curl -X POST 'https://h5-api.appstore.vivo.com.cn/detailInfo' \
  -d 'appId=0&h5_websource=h5appstore&frompage=applinking&needDownloadUrl=true\
&id=com.xiaomi.smarthome&packageName=com.xiaomi.smarthome\
&model=V2172&vvc_model=V2172&pictype=webp&os_version=12&deviceType=phone' \
  -H 'Content-Type: application/x-www-form-urlencoded' \
  -H 'User-Agent: Mozilla/5.0 (Linux; Android 12)'

# 返回 JSON 含 download_url 和 apk 路径

# 2. 下载（跟随 302 到 vivo CDN）
curl -sSL 'https://appstore.vivo.com.cn/appinfo/downloadApkFile-h5appstore?id=96857' \
  -H 'User-Agent: Mozilla/5.0 (Linux; Android 12)' -o mi-home.apk
```

## 打印机型号（来自 assets/device_config/plugin_config_cn-zh_cn）

| 型号 model | 名称 | pd_id |
|---|---|---|
| `xiaomi.printer.ricott` | 米家口袋照片打印机Pro ← 我们的 | 24429 |
| `hannto.printer.basil` | 小米口袋照片打印机(ZINK) | 1240 |
| `hannto.printer.mint` | 米家口袋照片打印机1S | 18271 |
| `xiaomi.printer.syrup` | 米家桌面照片打印机2 | 29841 |
| `hannto.printer.honey` | 小米米家照片打印机 | 893 |

注意：参考库 README 写的 `ricotg` 拼写有误，实际是 **`ricott`**。代号 `ricotta`。

## 关键代码位置

- **`_m_j/c6l.java`** — 打印桥接层，通过 `XmPluginHostApi.callMethod` 调插件 RPC：
  - 命令：`print_job`、`cancel_job`、`get_prop`
  - `OooO0Oo()`：查状态用 `prop.status`，走 `batchGetDeviceProps`
  - `OooO0oO()`：print_job 参数含 channel/account/send_time/url/file_name/copies/job_type 等
- **`com/hannto/printservice/hanntoprintservice/HanntoPrinter.java:138`**：
  - 解析 `prop.status`，按 `;` 分割，第 0 段是状态枚举（1/2/3/4/5/6）
  - 用于安卓系统打印服务判断设备就绪状态，**不是电量**
- **`com/hannto/print/Common.java`**：`BASIL_ROOT_PATH = /hannto/ricotta/`（basil 与 ricotta 共用代码库）
- **`_m_j/rol.java`**：QueryJobStatusRunnable，任务状态 `finished`/`canceled`/`aborted`，轮询间隔常量 60

## 核心结论

> ⚠️ **2026-12-18 更新**：下面第 2/3 条「没有电量属性」的结论**已被 HCI 抓包推翻**，见文末
> §「HCI 抓包闭环 + 电量实测」。dex 里看不到电量，是因为真正逻辑在动态插件里，不是设备不支持。

**Pro (ricotta) 型号（dex 层观察，部分已被抓包修正）：**
1. 有 RPC 命令：`print_job` / `cancel_job` / `get_prop` / `job_info`（抓包另发现 `mixed_status`）
2. ~~状态属性只有 `prop.status`，没有电量属性~~ → **错！抓包实测有 `battery-level`**
3. `com/hannto/print` 包内没有 battery 代码（对，但逻辑在插件 JS 里）
4. **没有 `retime`**（那是 ZINK/basil 型号专有）—— 此条仍成立

**对本项目的影响（已修正）：**
- ~~电量显示「不支持」是正确行为~~ → **错！Pro 能读电量**，见抓包章节
- Pro 无法用软件重置自动关机计时（retime 不适用，此条仍成立）
- ~~mizink 的 `mixed_status`/`battery` 不适用于 Pro~~ → **错！Pro 也用 `mixed_status`**

## 待进一步逆向（如需）

- `get_prop` 的完整 params 数组（可能还有其它属性名，但 dex 里只见到 `prop.status`）
- ~~蓝牙帧协议本身在动态下载的插件里（本 APK 只是桥接层）。如需更底层，需登录小米账号签名的 `fetch_plugin` 接口拿 `xiaomi.printer.ricott` 插件 MPK~~ → **已于 2026-12-17 通过公开逆向资料补齐，见下文 §「蓝牙协议帧」**

---

# 蓝牙协议帧（ricott / Pro，2026-12-17 补齐）

> 关键结论先行：**打印数据根本不走 BLE GATT**，而是 BLE `0xFE95` 只做「绑定/认证」，绑定完成后手机
> 对**同一个 MAC** 改用**经典蓝牙 BR/EDR RFCOMM SPP（UUID `00001101`）**跑一套私有 `0x7E`
> 分帧协议。本 APK（米家）只是桥接层，`com.hannto.print` 里没有任何帧代码——帧逻辑在 RN 插件 +
> 设备固件里。这也解释了之前 ESP32-C3（纯 BLE）设备页永远卡「连接中」的根因。

## 资料来源（公开仓库，非本 APK）
- `tuat-yate/xiaomi-photo-printer`（= `lizongze303/xiaomi-photo-printer`）：海外版 `xiaomi.printer.ricotg`
  完整实现，`protocol.py` 逐字段对照真机，**帧与真机字节级一致、可直接打印**。
- `fliptheweb/mi-portable-photo-printer`（mizink）：ZINK 版 `hannto.printer.basil`，证明 Hannto 家族同帧格式，仅 cipher 不同。
- `haohaozi328-arch/miot-ble-sdk` `docs/ricott-print-protocol-analysis.md`： ricott 专文，`tools/ricott_spp_mock.py` 服务端全实现。
- 本地校验：`/tmp/ricott_frame_check.py` 重建 `build_frame`，hello/server-hello/print_job 三帧 checksum 全部自洽。

## 传输层
| 阶段 | 承载 | 说明 |
|---|---|---|
| 绑定/认证 | BLE `0xFE95`（特征 `0010`/`0019`） | MiBeacon 扫描识别 → GATT 认证 → `REGISTER COMPLETE 0x11` → 下发 did；spec 只有 siid1 设备信息 + 空壳 siid4/siid5(Battery) |
| 打印通道 | **BR/EDR RFCOMM SPP `00001101`**（channel 1） | Android/PC 走这条；iOS 走 iAP2 channel 22，微信小程序 channel 23 |
| 链路特性 | 透明字节流 | 空闲 ~15s 断链需心跳；一次 write 可合并最多 3 帧（粘包），必须按 `0x7E` 拆帧 |
| 设备 | PID `0x5F6D`(24429) | `xiaomi.printer.ricott`；海外兄弟型号 ricotg/ricotp；汉图(Hannto)代工，热升华+色带 |

## 帧格式（0x7E 定界，总长 = 22 + bodyLen）
```
off  len  字段
 0    1   0x7E  帧头
 1    1   0x64  版本 1.01
 2    1   0x00  保留
 3    1   channelId   1=JSON数据 2=文件 3=加密JSON 4=加密文件 255=认证
 4    1   interactive  6=请求 7=响应 16~19=DH握手四步
 5    1   encoding     1=binary 2=hex 3=json
 6    4   arcMsgSn   (u32 LE，一般 0)
10    4   msgSn      (u32 LE，每侧自增)
14    2   packageTotal (u16 LE)
16    2   packageNum   (u16 LE，1-based)
18    2   msgAttribute (u16 LE) = bodyLen + encryptOffset [+8192 若多包]
20    N   body（按需加密）
20+N  1   checksum = (sum(帧[0..20+N)) - 0x7E) & 0xFF  （头尾 0x7E 抵消）
21+N  1   0x7E  帧尾
```
- `encryptOffset`（由 msgAttribute 高位里的 encType 决定）：`000`=0 明文、`101`=**5120** AES-ECB（Pro 用）、
  `001/010/011/100/110` = 1024/2048/3072/4096/6144。
- 解包取 bodyLen：`msg_attr % 1024`（多包时 `(msg_attr-8192) % 1024`）。
- 实帧示例（DH hello，ch255/it16）：
  `7E 64 00 FF 10 03 01 00 00 00 01 00 00 00 00 00 00 00 05 14 68 65 6C 6C 6F A5 7E`
  其中 `msgAttribute=0x1405=5125=5+5120`，checksum `0xA5` 校验通过。

## DH 握手 + AES-128-ECB（无云端 token，设备侧自协商）
```
App→设备  ch255 it16 body="hello"
设备→App  ch255 it17 body = G(4B) | P(16B) | RA(16B)   （共36B）
App→设备  ch255 it18 body = RB(16B) | AES-ECB(K,P)[:16]
设备→App  ch255 it19 body="ok"（明文补零）
后续所有数据帧用 K 做 AES-128-ECB，零填充（非 PKCS#7）
```
- `K = RA^b mod P = G^(ab) mod P`；会话密钥 = **K 的 ASCII-hex 前 16 字节**。
- ★Hannto 的坑：大数是「字节数组当 ASCII 字符串，再按 16 进制解释」：
  `bytes_to_int(buf)=int(buf.decode('latin1'),16)`；`int_to_bytes(n)=format(n,'X').encode()`；
  RB 不足 16B 左补 `'0'`(0x30)，K 不足 16B 右补 `0x00`。
- P 字段 16 个 hex 字符 → 模数上限 **64-bit**（不是 128-bit），mock 用 `2^64−59`，G=3。
- mizink(basil) 不同：用 12B miio token 做 RC4（encType 4 + token），无 DH；Pro 是 encType 5。

## JSON-RPC 命令（channel 3，加密；body = AES-ECB(JSON)）
```
→ print_job {file_size, copies, job_type:0照片/1证件/2证件照/3文档/100OTA, channel:576}
← {"result":{"job_id":N}}
→ job_info {job_id}  ← [{job_state: downloading/printing/...}]（轮询进度）
```
- 文件走 channel 4：body = `AES-ECB(job_id(4B LE) | JPEG块)`，每块 ≤988B，每块独立加密，
  `packageTotal/packageNum` 标分包。basil 另有 `clean_data`/`mixed_status`/`confirm_job`，Pro 无。

## 对本项目的影响
- Pro 的电量确实没有真实属性：spec 里 siid5(Battery) 是空壳 → UI 显示「不支持」正确。
- 想让 ESP32 假设备被米家识别为可打印：必须经典蓝牙（ESP32-WROOM/WROVER），S3/C3/C6 不行；
  且经典 MAC 要对齐 BLE 广播地址（`esp_base_mac_addr_set`），否则手机连不上。
- 协议验证捷径：`python tools/ricott_spp_mock.py --loopback`（上游仓库）已回环自测通过；
  真机需 Linux + 可改 MAC 的 CSR dongle（¥10）让手机 SPP page 命中。
- 国内 ricott 的 encType 是否确定 = 5 仍待真机一验（同 Pro 平台，高概率）；海外 ricotg 已实锤。

## 真机验证实测（2026-12-17，macOS）
在真机 `米家口袋打印机Pro-EFEB`（F0:13:C1:5B:EF:EB）上做了底层实测，得到新证据：
- **SDP 三通道实锤**：用 pyobjc `IOBluetoothDevice.performSDPQuery` 读到设备注册 3 个经典蓝牙服务，
  与逆向文档完全一致：
  - `SerialPort` → RFCOMM **channel 1**，UUID `00001101`（就是打印通道）✅
  - `WeChat` → channel 23（自定义 uuid128 `e5b152ed...`）
  - iAP2 → channel 22（uuid128 `decafade...`）
  → 证明国内 ricott **确实有标准 SPP 通道**（UUID `00001101`），传输层与海外版一致。
  - ⚠️ **channel 号以 SDP 实测为准**：文档/海外版写 channel 1，但真机用
    `SDPServiceRecord.getRFCOMMChannelID_(None)` 读到 SerialPort 实际是 **channel 2**（iAP2=22/WeChat=23）。
    channel 可能是动态分配的，硬编码 1 不可靠——用 SDP 读，别写死。
- `/dev/cu.Pro-EFEB` 串口节点存在但写 hello **零回包**——它是 macOS 配对时创建的节点，
  实测并非可靠的打印通道（可能是僵尸节点）。
- 改用 `IOBluetoothDevice.openRFCOMMChannelSync_withChannelID_delegate_(None,cid,delegate)`
  **真正打开 SPP 通道**（`isOpen=True`, `MTU:650`），`writeSync` DH hello 成功（err=0），
  但设备**12s 内零回包**；channel 1 和实测的 channel 2 都试过、连发 3 次、发垃圾帧都不回、也不主动断链。
  pyobjc 连接生命周期绑定进程：脚本退出即断链，故全部流程必须在同一进程内完成。
- **推断**：设备 SPP server 有前置门控——要求同一会话内先完成 BLE 侧的 MiOT 绑定/认证
  （`REGISTER COMPLETE 0x11`），之后才接受 SPP 命令。这与逆向文档观察一致：
  米家插件是「BLE 绑定 → 断开 → 立刻切 SPP」，SPP 会话依赖前一次 BLE 认证状态。
  冷启动直连 SPP（无 BLE 认证前置）→ 设备沉默。
- **结论**：传输层（SDP/SPP/UUID）已在真机实锤；encType=5/DH-AES-ECB 尚未能闭环验证，
  因为 Mac 端无法轻易复现米家的 BLE 认证握手。要闭环有两条路：
  1. 用 Android 手机抓 HCI snoop（`bt snoop`），复现插件完整流程后从日志里取 DH 帧；
  2. 在 ESP32 上实现 BLE 认证 + SPP server（即上游 `printer_ricott_adv` 的下一步），
     让米家插件自己跑完全流程，从 server 侧直接看 DH/JSON-RPC 明文。
- pyobjc 环境注意：delegate 回调 `rfcommChannelData_length_(self,data,length)` 是 2 参数（不含 self）；
  `openRFCOMMChannelSync_withChannelID_delegate_(None, cid, delegate)` 第一个参数是 out 通道传 None。


## HCI 抓包路线（闭环 encType 的下一步）
由于真机冷连 SPP 零回包（需 BLE 认证前置，见上节），Mac 端无法轻易复现米家认证。
改走 Android HCI 抓包：**完整操作指引见 `HCI_CAPTURE_GUIDE.md`**，解析器 `tools/btsnoop_extract.py`。
- 解析器零依赖，已自测通过（含跨 ACL 拆包 + 多帧粘包 + DH 握手四步还原）。
- 用法：`python3 tools/btsnoop_extract.py <btsnoop_hci.log> [--key] [--out frames.json]`
- 闭环标准：日志里出现 it16/17/18/19 四步 + channel3 msgAttribute=bodyLen+5120 → encType=5 实锤。
- adb/Homebrew 在本沙箱装不了，需用户自己终端 `brew install android-platform-tools`。

## 真机验证工具（已就绪，待打印机开机）

- `tools/verify_protocol.py` — **只读验证**：连串口后仅做 DH 握手 + `job_info` 查询，**不提交打印、不耗纸**，
  用来确认国内 ricott 是否 encType=5（AES-ECB），关闭上面那个开放问题。
  - 前置：打印机开机 + macOS 已配对 + `pip install pyserial pycryptodome`
  - 运行：`python3 tools/verify_protocol.py --dump`
  - 修复点：macOS 下 pyserial 的 hwid 为 `n/a`，不能靠 `list_ports()` 过滤，脚本改为直接匹配 `/dev/cu.Pro-*`。
- `tools/xiaomi_photo_printer/` — tuat-yate 客户端库（协议实现），`tools/test_offline.py` — 离线自测
  （含真机抓包 hello 帧比对，2026-12-17 全部通过）。
- 当前状态：打印机未开机，真机握手**尚未执行**；脚本离线行为已验证（能找到串口、超时不崩溃）。
- 已配对设备：`米家口袋打印机Pro-EFEB` / `F0:13:C1:5B:EF:EB` → `/dev/{cu,tty}.Pro-EFEB`。

---

# ★ HCI 抓包闭环 + 电量实测（2026-12-18，真机实锤）

## 抓包条件
- 手机：Redmi K30（`dc67bfdc`），Android 12 / MIUI；之前 HyperOS 那台（Android 16）也试过。
- **关键前提**：开发者选项「打开蓝牙数据包日志」的**模式必须是 FULL/全部**，默认是 `empty`
  （只记 HCI 控制包、剥离 GATT/RFCOMM 数据）。改完后必须**开关一次蓝牙**才生效——
  验证标志：`dumpsys bluetooth_manager | grep SnoopLogSetting` 从 `empty` 变 `full`。
- 触发流量：`am start` 打开米家 `com.xiaomi.smarthome` 到打印机插件页（`PluginRNActivity`），
  App 自动连设备读状态；**不用点打印、不耗纸**。
- 日志导出：该文件在 bugreport zip 的 `FS/data/misc/bluetooth/logs/btsnoop_hci.log`（或 `btsnooz_hci.log`），
  本机可直接 `adb bugreport` + 解压。一键：`python3 tools/capture_and_parse.py`。

## 结论 1：encType=5 实锤（国内 ricott 与海外 ricotg 同协议）
抓包完整还原 DH 握手四步（channel 255），逐字段：
```
it16 client-hello : 7E 64 00 FF 10 03 ... 05 14 "hello"        msgAttr=5125 = 5+5120
it17 server-hello : ch255 it17, body=G(4)|P(16)|RA(16)=36B      enc=hex
                    G=32000000(→g=2) P=E6969D3D495BE32C RA=7C06D8561D34EB98
it18 client-confirm: body=RB(16)|AES-ECB(K,P)[:16]              msgAttr=5152 = 32+5120
                    RB=0469DDE8BC0645AC encP=5b5a11bf40ef4a355b2e9362ee3d6a9b
it19 server-confirm: body="ok"
```
- `msgAttr = bodyLen + 5120` → encType `101` = **AES-128-ECB**，实锤。
- 本会话密钥：`K=0x3e2d5f2b912ef1cc`，AES key = ASCII `"3E2D5F2B912EF1CC"`（16 字节）。
  encP 校验 `AES-ECB(K,P)[:16] == 抓到的 encP` → **MATCH**，密钥推导正确。
- ★固件弱点：DH 模数 P=`0xe6969d3d495be32c` **不是素数**，分解 = `2²·7³·83·179·270833·3009749`（全小因子）。
  用 Pohlig-Hellman + CRT 可在秒级从抓包恢复会话密钥 → **空中加密可被完全旁路**。
  工具：`tools/decrypt_capture.py --recover-key`。

## 结论 2：电量确实有！之前"Pro 无电量"结论作废
解密 channel 3 加密 JSON-RPC 后，App 读电量的真实流程：
```
→ get_prop    ["device_info"]       ← 设备信息(fw/sn/macs/did/time_left)
→ get_prop    ["big_data"]          ← 使用统计(printed/finished/poweroned...)
→ get_prop    [...]                 ← 触发状态上报
← {"category":"idle","sub_category":"init","error":0,
   "battery":2,"battery-level":28,"battery-temp":2,
   "time_left":596804,"clean_remain":14,"sensor":4}          ← 电量在这里！
→ mixed_status {}  (App 每~3秒轮询一次，time_left 递减)       ← 持续读电量
```
- 电量字段：`battery-level`（百分比，实测 28）、`battery`（状态枚举，实测 2）、`battery-temp`（实测 2）。
- **`mixed_status` 命令在 Pro 上确实存在**（与 basil 共用），之前判断"不适用 Pro"错误。
- 这与 spec 快照里 siid5(Battery) 空壳不矛盾：spec 是标准 MiOT 通道，电量走的是 SPP 私有 RPC。

## 抓包里见到的完整命令集（channel 3，加密 JSON-RPC）
`get_prop` (params: `device_info`/`big_data`/...)、`mixed_status`（轮询状态/电量）。
`print_job`/`job_info` 本次未触发（没打印）。

## 工具链（本项目 tools/）
- `btsnoop_extract.py` — btsnoop→HCI→ACL→按 0x7E 定界拆帧；暴力流提取法（真机验证）。
  `--selftest` 通过；`--out` 导出 JSON。零依赖。
- `decrypt_capture.py` — 用会话密钥解密 channel 3/4；`--recover-key` 从握手恢复密钥。
- `capture_and_parse.py` — 一键 bugreport→解压→解析。
- `btsnooz.py` — AOSP 官方（本机型用不上，HyperOS 的日志文件已是标准 btsnoop）。
- 抓包数据：`hci_latest.log`（1268 条 HCI 记录）、`frames.json`、`decrypted_rpc.json`。

## Mac 端可行性（2026-12-18 实测）

用户问：协议已全清楚，能否在 Mac 上做真客户端（读电量/打印）？

**实测**：用 HCI 抓包拿到的**真机原始握手帧**（`frames.json` 里 it16 `7e6400ff1003...1500...hello...cd7e`，msg_sn=21，非海外库的 sn=1）在 Mac 上原样重放：
- `tools/replay_real_frame.py`：SDP 找到 SerialPort → RFCOMM channel 1 → `isOpen=True` → `writeSync err=0`
- 设备**依然零回包**（连发多次 it16/17/18/19 都不回）。
- 对比：海外 tuat-yate 库的 `PhotoPrinter(port)` 在 Mac 串口上也是零回包（之前验证过）。

**结论**：协议（帧/DH/AES/命令/电量）虽已完全还原，但**Mac 上目前无法让设备应答**。根因不是帧格式（真机帧都不回），而是设备 SPP server 有门控——米家插件是先走米家 BLE/MiOT 认证会话，拿到授权状态后才切 SPP 发帧。冷连 SPP（无论 Mac 串口还是 IOBluetooth RFCOMM 直连）都不响应。这也解释了为什么 HCI 日志里抓到的帧 msg_sn 从 20 起（前面有认证上下文）。

**Mac 上真正能落地的三条路**：
1. **Espressif ESP32 经典蓝牙**做中间人/假设备（ESP32 Classic SPP 可被米家配对），从 server 侧看米家主动发的明文帧；或反向让 ESP32 伪装打印机骗过米家认证——工作量大但最彻底。
2. **Linux + BlueZ 抓一次真实连接做桥**：在 Linux 上跑 `bluetoothctl` + `btmon`，若能复现认证门控条件，可在 Linux 上实现客户端（Mac 达不到，因为 Apple 不给 RFCOMM 认证状态注入）。
3. **放弃直连，做离线工具链**：Mac 上已有完整能力做「抓包解析 + 密钥恢复 + 解密」（`tools/` 全套），只是不能主动控制打印机。

注：HCI 日志里 `hci_latest.log` 只覆盖连接建立之后的数据段（无 Connection Complete 事件），无法据此判断连接阶段是否走过 BLE；但真机帧重放零回包已足以证明 SPP 门控存在。

## ★★ Android 原生客户端验证成功（2026-12-18，闭环）

**结论修正**：Mac 上"SPP 门控"是假象——是 Apple 蓝牙栈（IOBluetooth/`createRfcommSocketToServiceRecord` 在 macOS 的行为）导致冷连零回包。**Android 原生 `BluetoothSocket` 直接可用，无需任何 BLE/MiOT 认证前置**。

真机（Redmi K30 / Android 12 + 打印机 F0:13:C1:5B:EF:EB）实测全流程：
```
✓ SPP 连接成功 (createRfcommSocketToServiceRecord, UUID 00001101)
✓ DH 握手: hello(sn=1) -> server-hello(G|P|RA) -> confirm -> "ok"
  K=38433333433337453436383831353630 (P 位数=64)
✓ get_prop ["device_info"] -> 明文 {"fw_ver":"2.1.2_0041","hw_ver":"REVA","sku":"BHR081PCN", ...}
✓ mixed_status {} -> 明文 {"battery":19,"battery-level":75,"battery-temp":2,
                           "time_left":529370,"clean_remain":14,"sensor":12, ...}
```
→ Pro 电量确实可读（`battery-level`），之前"Pro 无电量"结论错误已彻底纠正。

**Android 工程**：`android-verify/`（纯 Java，无 Gradle）
- `src/com/example/printerprobe/Protocol.java` — protocol.py 的 Java 翻译（DH/AES-ECB/0x7E 帧）
- `src/com/example/printerprobe/MainActivity.java` — SPP 连接 + 握手 + 读状态，权限就绪自动开始
- `build.sh` — 手工构建链（需 /tmp/android-sdk：cmdline-tools + platform 33 + build-tools 33.0.2）
- 坑1：读帧校验和构造时 chk/tail=0，校验须只对 `full[0..len-3]` 求和 -126（不能含已填的 chk/tail）。
- 坑2：MIUI 的 adb `input tap` 需 INJECT_EVENTS 拿不到 → App 改为权限就绪自动跑。
- 坑3：MIUI 安装需开「USB 安装」+「USB 调试」，否则 INSTALL_FAILED_USER_RESTRICTED。

**下一步**：打印功能（print_job + channel 4 传 JPEG，1040×1560）尚未做，协议已具备，见 client.py 的 print_jpeg。
