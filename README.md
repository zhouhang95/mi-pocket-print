# mi-pocket-print

逆向小米口袋照片打印机 Pro（`xiaomi.printer.ricott`）的蓝牙私有协议，做一条**相机 → FTP → Android 手机 → 打印机自动出片**的完整流水线，用自建 Android App 替代米家 App 直接驱动打印机。

> 本项目仅用于个人设备间的互操作性研究与学习。米家 App、固件及相关商标归小米所有，仓库中不含其代码或 APK。

## 功能

- **FTP 收图**：手机作为 FTP Server（端口 `2121`，账号 `sony` / `password`），相机拍完直接上传，文件保存到 `/sdcard/DCIM/FtpRecv/`
- **自动打印**：收到照片入队，自动走蓝牙 SPP + DH 握手 + 加密 RPC + channel 4 分块传图，驱动打印机出片
- **状态仪表盘**：相机连接、打印机连接与电量、关机倒计时、打印进度，卡片式 UI；可开关状态收集
- **后台常驻**：前台 Service + WakeLock + WiFi Lock，切后台/锁屏后继续收图打印，开机自启

## 协议要点

传输层走经典蓝牙 SPP（RFCOMM UUID `00001101`），BLE `0xFE95` 仅用于绑定识别。私有帧以 `0x7E 0x64` 定界：

```
7E 64 00 [ch] [it] [enc] [arcSn4LE] [msgSn4LE] [pkgTotal2] [pkgNum2] [msgAttr2] [body] [chk] 7E
```

- **DH 握手**：channel 255，it16/17/18/19 四步，`msgAttr = bodyLen + 5120` 证明 `encType=5`（AES-128-ECB）
- **固件弱点**：DH 模数 P 非素数（`2²·7³·83·179·270833·3009749` 全小因子），Pohlig-Hellman + CRT 可秒级恢复会话密钥
- **加密 RPC**：channel 3，body = AES-ECB(JSON-RPC)，命令 `get_prop` / `mixed_status` / `print_job` / `job_info`
- **电量**：来自 `mixed_status` 的 `battery-level`；`time_left`（毫秒，约 10 分钟）是距自动关机倒计时
- **打印图片**：JPEG 目标 `1040×1560`，横竖图统一长边对长边；channel 4，body = `jobId(4LE) | JPEG块`，块 ≤ 988B

完整推导与抓包证据见 [`REVERSE_ENGINEERING.md`](REVERSE_ENGINEERING.md)。

## 目录

```
.
├── REVERSE_ENGINEERING.md     # 协议逆向笔记（HCI 闭环、电量实测、纠错记录）
├── android-ftp-server/        # 主 App：FTP 收图 + 自动打印 + 状态 UI + 前台服务
│   ├── build.sh               # 免 Gradle 构建（javac → d8 → aapt2 → apksigner）
│   └── src/com/example/ftpserver/
│       ├── FtpServer.java     # 纯 Java FTP Server
│       ├── WorkService.java   # 前台 Service：后台承载全部工作
│       ├── PrinterClient.java # SPP + DH + 打印 + 读状态
│       ├── Protocol.java      # 帧构造 / AES / 握手 / RPC
│       ├── ImageUtil.java     # 图片处理（1040×1560，长边对长边）
│       ├── AppState.java      # Service 与 UI 的共享状态
│       ├── BootReceiver.java  # 开机自启
│       └── MainActivity.java  # 卡片式仪表盘 UI
```

## 构建安装

无需 Android Studio，手工构建只需 JDK + Android SDK（platform 33、build-tools 33.0.2）。先改 `android-ftp-server/build.sh` 顶部的 `SDK` 路径：

```bash
cd android-ftp-server
bash build.sh                                  # 产出 build/bin/ftpserver.apk
adb install -r build/bin/ftpserver.apk
```

## 相机配置

1. 手机开热点，相机连上该热点
2. 相机 FTP 目标填界面显示的 `IP:2121`
3. 账号 `sony`，密码 `password`，被动模式（PASV）

收到照片即自动打印。打印机需在 10 分钟唤醒窗口内（界面「距关机」倒计时可见时）。

## 后台保活

前台 Service 已带常驻通知。若国产 ROM 切后台仍被限制，手动设置一次：

- 应用管理 → FtpRecv → 省电策略改为「无限制」
- 同页面打开「允许开机启动」

## 设备

- 打印机：小米口袋照片打印机 Pro，`xiaomi.printer.ricott`，MAC `F0:13:C1:5B:EF:EB`
- 测试手机：Redmi K30（Android 12 / MIUI）、HyperOS 设备（Android 16）

## 许可

MIT License，详见 [`LICENSE`](LICENSE)。逆向结论与协议细节仅供学习研究；使用本项目造成的任何设备损坏或数据丢失由使用者自行承担。
