# ESP32-P4 4G 遥控车

把慧勤智远 ESP32-P4 开发板、USB 4G 模块和 OV5647 摄像头装到莽牛 MN99S RC 小车上。手机通过公网查看实时画面、双向对讲、控制转向和车灯。CB V3.2 还可以控制电调油门。

## 成品下载

**[下载完整源码 ZIP（含烧录工具和手机 App）](https://github.com/winwill2012/esp32-p4-car/archive/refs/heads/master.zip)**，也可以在仓库首页点击 **Code → Download ZIP**。解压后打开 [`downloads/`](downloads/) 文件夹，在 Windows 电脑上运行 `.exe`，将 `.apk` 传到安卓手机安装。两个文件都已打包好，无需自行编译。

如果只需要其中一个文件，可单独下载。

| 下载 | 适用设备 | 第一次使用 |
| --- | --- | --- |
| [Windows 一键烧录工具 1.0.0（EXE）](https://github.com/winwill2012/esp32-p4-car/releases/download/v1.1.26/P4-Car-Flasher-Windows-x64-1.0.0.exe) | Windows x64，慧勤智远 ESP32-P4 CB V3.2 / V1.2（16 MB Flash） | 已内置固件，无需安装 ESP-IDF。导入自己服务器生成的 `config.local.h` 或填写服务器 IP 和设备密钥。[烧录步骤](flasher/README.md) |
| [微联小车 1.1.26 正式版（APK）](https://github.com/winwill2012/esp32-p4-car/releases/download/v1.1.26/P4-Car-Android-1.1.26.apk) | Android 8.0 及以上 | 安装后在「设置 → 服务器地址」填写同一台服务器的公网 IPv4 或 HTTPS 地址。 |

从 Android Studio 调试版切换到正式版时，两者签名不同。请先记下服务器地址和个人设置，再卸载调试版并安装正式版。卸载会清除应用数据。Windows 工具未做代码签名，两个文件的 SHA-256 校验值见[发布说明](https://github.com/winwill2012/esp32-p4-car/releases/tag/v1.1.26)。

## 主要功能

| 功能 | 当前实现 |
| --- | --- |
| 蜂窝联网 | 原生 USB 数据口接开发板的 USB-A Host。固件自动识别移远 EC20、合宙 Air724UG 或 Air780E，再通过 PPP 拨号 |
| 实时音视频 | H.264 视频和双向 16 kHz 单声道 Opus。OV5647 以 1280×960 采集，常用输出为高清 1280×720 或标清 640×360，目标帧率 20 fps |
| 遥控 | 通过 WebSocket 控制转向、油门和前灯，倒车与转向联动车灯。Android 支持摇杆和手机倾斜转向 |
| 车端声音 | 板载麦克风支持回声消除。扬声器播报开机、4G 联网、服务器连接和断线状态。约 10 秒未识别到 USB 4G 模块时提醒一次，也可接受 Android 的「请求帮助」 |
| 环境探测 | Android 按需截取小车视频的一帧。自建服务器可调用 DeepSeek，将场景、人员、物品和前方通路以文字返回 |
| 多车与诊断 | 同一服务器可登记多辆小车，每辆车同时接受一个观看控制会话。固件在 Flash 记录复位、USB、PPP 和信令事件 |

## 系统架构

```mermaid
flowchart LR
    Phone["微联小车 Android App"]
    P4["ESP32-P4 小车<br/>USB 4G PPP"]
    HTTPS["Caddy<br/>HTTPS / WSS"]
    Signal["Node.js 信令与 API"]
    TURN["coturn<br/>STUN / TURN"]
    AI["DeepSeek 图像 API"]

    Phone <-->|会话与遥控| HTTPS
    P4 <-->|设备信令| HTTPS
    HTTPS <-->|反向代理| Signal
    P4 <-->|WebRTC 直连媒体| Phone
    P4 <-->|需要中继时转发媒体| TURN
    Phone <--> TURN
    Phone -->|Android 按需上传 JPEG| HTTPS
    Signal <-->|图像分析与文字结果| AI
```

- 小车拨号获得 IP，校时后使用设备密钥连接 WSS。手机打开控制台后，信令服务让双方交换 SDP 和 ICE 候选，并在同一车辆会话中转发转向、油门、灯光和求助。
- 默认固件为 4G 网络优先尝试 TURN 中继，媒体经过 coturn，服务器用 `TURN_SECRET` 生成有时效的凭据。中继配对失败后，小车会在下一次协商中同时尝试直连和中继。选择「仅 P2P 直连」时，手机与小车直接传输 H.264 和 Opus。
- 小车待机时保留 4G 和信令连接，心跳和重连仍会产生一定流量。建立观看会话后才开始该会话的音视频传输。松开摇杆、控制会话结束或有效指令超时后，板端分别将转向和电调恢复至中位。
- 环境探测使用画面中已解码的单帧 JPEG，通过 HTTPS 交给自建服务器。响应包含可直接显示的文字，以及便于 App 突出显示人员和物体的结构化字段。

## 硬件与接线

| 开发板 | 构建参数 | 芯片修订目标 | 转向 | 电调油门 |
| --- | --- | --- | --- | --- |
| 慧勤智远 ESP32-P4 CB V3.2 | `P4_BOARD=v3.2` | Rev 3.1–3.99 | GPIO20（P6 第 31 脚） | GPIO15（P6 第 28 脚） |
| 慧勤智远 ESP32-P4 CB V1.2 | `P4_BOARD=v1.2` | Rev 0.1–1.99 | GPIO21（P6 第 34 脚） | 本项目的电调接线以 V3.2 为准 |

- 摄像头接 CSI 排线座。4G 模块接 USB-A Host，使用已开通流量的 SIM 卡，并确认模块固件提供可拨 PPP 的 USB 串口。电脑下载与串口监视使用开发板上标记为 `COM` 的接口。
- 支持自动识别移动、联通和电信的常见 SIM 卡，优先使用模块原有 APN。若小车播报 SIM 卡有 PIN 保护，请先检查开机卡锁。见[换卡和运营商识别](firmware/README.md#换卡和运营商识别)。
- 前灯、倒车灯、左转向灯和右转向灯依次使用 GPIO7、GPIO8、GPIO9、GPIO10，低电平点亮。音频使用板载 ES8311，GPIO11 控制功放。 [接线与模块兼容表](firmware/README.md)
- 舵机、电调和开发板的信号地需共地，为各设备使用符合规格的供电。V3.2 使用独立 5 V 电源时，按接线说明处理电调 BEC 红线。首次测试时架空驱动轮，先确认油门中位、转向方向和机械限位。 [电调与供电说明](firmware/README.md#硬件连接)

## 1. 部署服务器

### 公网 IPv4 和 Docker Compose

准备一台具备固定公网 IPv4 的 Linux 云服务器，安装 Docker Engine、Compose 插件和 Python 3.8 或更高版本。若云主机通过 NAT 获得公网地址，公网到云主机的 TURN 端口需要保持一致。在安全组及系统防火墙放行以下入站端口。 [Docker Compose 安装文档](https://docs.docker.com/compose/install/linux/)

| 公网入站端口 | 用途 |
| --- | --- |
| TCP 80、443 | Caddy 证书签发与续期、HTTPS 接口与 WSS 信令 |
| UDP 3478、TCP 3478 | STUN 与 TURN 监听，TCP 可作为手机端的备用连接 |
| UDP 49180–49219 | coturn 的媒体中继端口 |

从 GitHub 仓库页面复制克隆地址，在云主机执行下面的命令。将 `REPOSITORY_URL` 和 `PUBLIC_IP` 替换成自己的仓库地址和公网 IPv4。

```sh
git clone REPOSITORY_URL esp32-p4-webrtc
cd esp32-p4-webrtc/server
docker compose version
bash setup.sh PUBLIC_IP
```

脚本生成 `DEVICE_KEY`、`TURN_SECRET` 及本机部署配置，启动 `signaling`、`https`、`turn`。如果默认路由无法识别 TURN 的内网地址，执行 `bash setup.sh PUBLIC_IP TURN_LOCAL_IP`，第二个参数填写绑定 TURN 的本机 IPv4。Caddy 会为公网 IP 申请短期 HTTPS 证书并自动续签。

部署结束会自动运行[服务器自检](server/README.md#自动自检)。日后可直接让有服务器访问权限的 AI「检查小车服务器部署并给出结果」，无需手工收集日志或复制密钥。报告会区分服务故障和小车离线。本机通过后，还需从外网确认云安全组、实际图传和控制。公网入口统一使用 HTTPS 443，内部信令端口 18128 无需对外开放。

部署脚本另生成两个文件。把 `server/setup-output/config.local.h` 安全下载到电脑，在烧录工具中导入。把 `server/setup-output/android-link.txt` 中的 HTTPS 地址填到手机 App「设置」。服务器的 `.env` 和 Caddy 数据卷用于保留部署配置和证书。车端配置、按该配置编译的私有固件和板上 Flash 备份均含部署信息，应与服务器配置一起私下保管。

当前控制端可通过 HTTPS 入口直接建立观看控制会话，默认开放给能够访问该入口的客户端。实际使用时，通过自己的网络入口将访问范围限制在获准控制小车的用户。

**新增小车**时，先让所有车辆停车并结束通讯。进入服务器部署目录，执行 `bash add-car.sh --name "越野车"`。脚本会生成独立密钥，更新信令服务并导出专属烧录文件。把新车的文件导入烧录工具，旧车无需重刷。支持批量新增、预览和重新导出。[多车操作说明](server/README.md#添加其他小车)

### 可选的环境探测

在服务器 `server/.env` 中设置 `DEEPSEEK_API_KEY`，将文件读取权限限制在部署账号，然后在 `server/` 重新构建信令服务。每次点击会发送一张照片到 DeepSeek，API 用量由所配置的账户承担。

```sh
docker compose up -d --build signaling
docker compose logs --tail=60 signaling
```

环境分析使用支持图像输入的 `deepseek-flash`。App 在视频已经播放时才可抓拍，接口接受最大 512 KiB 的单张 JPEG。 [DeepSeek 图像接口说明](https://api-docs.deepseek.com/guides/vision/)

### 使用自有域名

已有域名和 HTTPS 服务时，可以部署 Node.js 24 信令、Nginx 和 coturn。车端 `INTERCOM_HOST` 可配置为证书匹配的域名。Android 原生 App 仍需公网 IPv4 入口、匹配该 IPv4 的可信证书和对应的 `PUBLIC_ORIGIN`。 [域名部署与 Nginx 示例](server/README.md#现有域名部署)

## 2. 构建并烧录车端固件

### Windows 一键烧录

拿到「微联小车烧录工具」EXE 后可直接运行，无需安装 ESP-IDF、Python 或开发工具。支持本项目 16 MB Flash 的 CB V3.2 和 V1.2。停车并连接开发板的 COM 接口，选择串口和「完整烧录」，导入服务器生成的 `config.local.h` 或填写公网 IPv4、64 位设备密钥，点击「一键烧录」。等待校验通过后再断开 USB。后续可单独更换服务器配置或保留配置升级。[使用方法和打包说明](flasher/README.md)

### 自行编译私有固件

安装乐鑫 **ESP-IDF 6.1.0** 或 **5.5.5**、ESP32-P4 工具链和 Git。打开对应版本的 ESP-IDF 终端，用 `idf.py --version` 核对版本。工程已将目标设为 `esp32p4`，两套 SDK 使用独立的依赖锁定文件和板型配置。初次构建需要从组件仓库下载依赖和 Opus 1.5.2 源码。 [ESP-IDF 6.1 安装指南](https://docs.espressif.com/projects/esp-idf/zh_CN/v6.1/esp32p4/get-started/index.html)

如果 Opus 下载受网络影响，可将项目指定的源码压缩包放到 `<构建目录>/vendor/opus-1.5.2.tar.gz`。CMake 会核对 SHA-256 后再解压。切换 SDK 安装目录时，选一个尚未使用的 `-B` 构建目录。 [Opus 1.5.2 源码包](https://codeload.github.com/xiph/opus/tar.gz/refs/tags/v1.5.2)

构建前确认 `firmware/src/config.local.h` 已就位。手动部署可以复制 [配置示例](firmware/src/config.example.h) 为 `config.local.h`，填写服务器同一台车的 `DEVICE_KEY` 和 `INTERCOM_HOST`。主机字段使用纯公网 IPv4 或域名，省略协议、端口和路径。

在仓库根目录进入 `firmware/`，按板型选择构建命令。以下写法可在 Windows PowerShell 或 Bash 中运行。保留 `-D` 和后面带引号的独立参数，避免 PowerShell 拆开板型中的小数点。

```sh
cd firmware
idf.py --version

# ESP-IDF 6.1，CB V3.2
idf.py -B build-idf61-v32 -D "P4_BOARD=v3.2" build

# ESP-IDF 6.1，CB V1.2
idf.py -B build-idf61-v12 -D "P4_BOARD=v1.2" build
```

默认开启 `P4_TURN_FIRST`，在常用 4G 环境下可以缩短首次协商时间，但视频会消耗中继服务器带宽。如果网络经常可以直连，可在构建命令的 `build` 前加 `-D "P4_TURN_FIRST=OFF"`，使小车从首次连接起同时探测直连和中继。该选项会保存在构建目录中，传入 `ON` 即可重新开启。

使用 5.5.5 时，在对应的终端运行同样的板型参数，构建目录用 `build-v32` 或 `build-v12`。首次安装前备份板上的 Flash，确认芯片修订版与板型。用数据线连接 `COM` 口，关闭其他占用串口的程序。下面以 ESP-IDF 6.1、CB V3.2 和 Windows 串口 `COM18` 为例。替换成实际串口及已编译的构建目录，Linux 上通常使用 `/dev/ttyUSB0` 或 `/dev/ttyACM0`。

```sh
# 首次安装、更新分区或更换引导程序
idf.py -B build-idf61-v32 -p COM18 -b 460800 flash monitor

# 板型和现有分区一致时更新应用
idf.py -B build-idf61-v32 -p COM18 -b 460800 app-flash
idf.py -B build-idf61-v32 -p COM18 monitor
```

全量烧录会写入引导程序、分区表和应用。单独烧录应用以 [16 MB 分区布局](firmware/partitions.csv) 中的应用位置为准。首次部署 Flash 日志需要一起写入分区表。串口依次出现 `Matched USB Modem`、`USB 4G PPP connected` 和 WebRTC 信令连接日志时，可用车辆列表核对在线状态。 [板型和完整烧录说明](firmware/README.md#烧录)

## 3. 连接手机和操作

### Android

直接安装[成品 APK](#成品下载) 即可。打开「设置 → 服务器地址」，输入公网 IPv4 或粘贴服务器生成的 HTTPS 连接地址，点击「保存并连接」。首次使用对讲时授予录音权限。

如需自行编译调试版，使用 JDK 17 和 Android SDK 35，在 Android Studio 打开 `android/`，也可运行项目自带的 Gradle Wrapper。在 Windows PowerShell 使用 `.\gradlew.bat :app:assembleDebug`。

```sh
cd android
./gradlew :app:assembleDebug
```

调试版输出到 `android/app/build/outputs/apk/debug/app-debug.apk`。

| 操作 | 使用方式 |
| --- | --- |
| 前进、倒车、转向 | 左摇杆前推或后拉控制油门，右摇杆控制转向。车端提供相应能力后控件可用 |
| 手机倾斜转向 | 在「设置 → 控制方式」选「陀螺仪」，保持手机处于舒适中立姿势来校准。左摇杆继续控制油门，随时可按「方向回中」 |
| 录制模式 | 在「设置 → 视频录制」打开「录制模式」，按需选择麦克风和内部声音。视频包含手机视角、小车视角和操控过程，顶部录制按钮和计时不入镜。视频保存在手机的 `Movies/P4Car` |
| 收听、对讲与全屏 | 点「声音」和「麦克风」启用相应音频方向。全屏时横向显示画面和控件，可在「画面」调节清晰度或翻转 |
| 环境探测 | 看到实时画面后点「环境探测」，查看场景、人员、物品和通路描述 |
| 请求帮助 | 支持该功能的车端接到请求后排队播报，App 收到车端受理确认后提示已送达 |
| 切换小车 | 非全屏控制页点「切换小车」，选中已登记的车辆。App 结束原车辆会话后再连接所选车辆 |

详细操作见 [Android 客户端说明](android/README.md)。

## 常见问题

| 现象 | 排查顺序 |
| --- | --- |
| App 提示连接失败 | 让 AI 运行服务器自检，查看证书、信令路由、车辆接口和 TURN 结果，再核对云安全组 |
| 车辆一直离线 | 检查实际烧录的板型、`INTERCOM_HOST` 和 `DEVICE_KEY`。从串口确认 USB 枚举、SIM 注册、PPP 获得 IP、系统校时和 WSS 连接 |
| 车辆在线但没有画面 | 先退出其他手机的观看会话。确认摄像头、ICE 配置及 TURN 的 3478 和 UDP 中继范围。可切到标清检查蜂窝带宽 |
| 电池供电时反复断线 | 比对电脑供电和电池供电，查看 4G 模块的供电压降。复现后用 Flash 日志区分 P4 复位、USB 断开、PPP 重拨与信令重连 |
| 环境探测提示不可用 | 先确认 App 正在收到画面，再检查服务端的 `DEEPSEEK_API_KEY`、到 DeepSeek 的出站连接和 `signaling` 日志 |

Flash 日志可以在下一次接回电脑时读取。进入 `firmware/`，先创建 `logs/` 目录，再运行 `python tools/read_boot_log.py --port COM18 --output logs/battery-test.txt`，替换为实际串口。读取会短暂重启开发板。`logs/` 已被 Git 忽略。分享日志前移除设备密钥、真实 IP 和其他私人信息。 [日志说明](firmware/README.md#电池供电时的掉线日志)

## 代码目录

| 目录 | 内容 |
| --- | --- |
| [downloads/](downloads/) | 源码压缩包内附的 Windows 一键烧录工具 EXE 和 Android 正式版 APK |
| [firmware/](firmware/) | 原生 ESP-IDF 工程、4G USB PPP、H.264 摄像头、双向音频、车端执行器和 Flash 诊断 |
| [flasher/](flasher/) | Windows 一键烧录工具、通用固件打包和独立设备配置 |
| [android/](android/) | 原生 Android 控制台、WebRTC 客户端、双摇杆、陀螺仪和环境探测 |
| [server/](server/) | Node.js 信令、环境分析 API、Docker Compose、HTTPS/TURN 配置和自动自检 |
| [docs/hardware/](docs/hardware/) | 灯光和电调接线资料 |
