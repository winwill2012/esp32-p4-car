# ESP32-P4 4G 遥控车

把慧勤智远 ESP32-P4 开发板、USB 4G 模块和 OV5647 摄像头装到莽牛 MN99S RC 小车上。手机通过公网查看实时画面、双向对讲、控制转向和车灯。CB V3.2 还可以控制电调油门。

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
    Phone["微联小车 Android / 微信小程序 / H5"]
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

准备一台具备固定公网 IPv4 的 Linux 云服务器，安装 Docker Engine 和 Compose 插件。若云主机通过 NAT 获得公网地址，公网到云主机的 TURN 端口需要保持一致。在安全组及系统防火墙放行以下入站端口。 [Docker Compose 安装文档](https://docs.docker.com/compose/install/linux/)

| 公网入站端口 | 用途 |
| --- | --- |
| TCP 80、443 | Caddy 的证书签发与续期入口、HTTPS 控制页与 WSS |
| UDP 3478、TCP 3478 | STUN 与 TURN 监听，TCP 可作为手机端的备用连接 |
| UDP 49180–49219 | coturn 的媒体中继端口 |

从 GitHub 仓库页面复制克隆地址，在云主机执行下面的命令。将 `REPOSITORY_URL` 和 `PUBLIC_IP` 替换成自己的仓库地址和公网 IPv4。

```sh
git clone REPOSITORY_URL esp32-p4-webrtc
cd esp32-p4-webrtc/server
docker compose version
bash setup.sh PUBLIC_IP
docker compose ps
```

脚本生成 `DEVICE_KEY`、`TURN_SECRET` 及本机部署配置，启动 `signaling`、`https`、`turn`。如果默认路由无法识别 TURN 的内网地址，执行 `bash setup.sh PUBLIC_IP TURN_LOCAL_IP`，第二个参数填写绑定 TURN 的本机 IPv4。Caddy 会为公网 IP 申请短期 HTTPS 证书并自动续签。

```sh
docker compose logs --tail=80 https
curl -fsS https://PUBLIC_IP/healthz
curl -fsS https://PUBLIC_IP/p4-intercom/rtc/cars
```

`/healthz` 返回 `ok`，车辆接口返回列表。小车完成烧录并连上信令后，列表中的 `online` 才变为 `true`。手机浏览器的 H5 入口为 `https://PUBLIC_IP/p4-intercom/rtc/`。内部 Node.js 端口 18128 已由 Caddy 代理，公网入口统一使用 HTTPS 443。

部署脚本另生成两个文件。把 `server/setup-output/config.local.h` 复制到开发电脑的 `firmware/src/config.local.h`。把 `server/setup-output/android-link.txt` 中的 HTTPS 地址填到手机 App「设置」。服务器的 `.env` 和 Caddy 数据卷用于保留部署配置和证书。车端配置、按该配置编译的固件和板上 Flash 备份均含部署信息，应与服务器配置一起私下保管。

当前控制端可通过 HTTPS 入口直接建立观看控制会话，默认开放给能够访问该入口的客户端。实际使用时，通过自己的网络入口将访问范围限制在获准控制小车的用户。多车登记使用 `.env` 中的 `P4_CARS`，每辆车配置独立设备密钥。 [服务器配置说明](server/README.md)

### 可选的环境探测

在服务器 `server/.env` 中设置 `DEEPSEEK_API_KEY`，将文件读取权限限制在部署账号，然后在 `server/` 重新构建信令服务。每次点击会发送一张照片到 DeepSeek，API 用量由所配置的账户承担。

```sh
docker compose up -d --build signaling
docker compose logs --tail=60 signaling
```

环境分析使用支持图像输入的 `deepseek-flash`。App 在视频已经播放时才可抓拍，接口接受最大 512 KiB 的单张 JPEG。 [DeepSeek 图像接口说明](https://api-docs.deepseek.com/guides/vision/)

### 使用自有域名

已有域名和 HTTPS 服务时，可以部署 Node.js 24 信令、Nginx 和 coturn。车端 `INTERCOM_HOST` 配置为证书匹配的域名，浏览器使用 `https://CONTROL_HOST/p4-intercom/rtc/`，通过 `/p4-intercom/rtc/cars` 核对信令状态。Android 原生 App 的服务器输入使用公网 IPv4，搭配系统信任且匹配该 IPv4 的证书。 [域名部署与 Nginx 示例](server/README.md#现有域名部署)

## 2. 构建并烧录车端固件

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

支持 Android 8.0 及以上版本。使用 JDK 17 和 Android SDK 35，在 Android Studio 打开 `android/`，也可运行项目自带的 Gradle Wrapper。在 Windows PowerShell 使用 `.\gradlew.bat :app:assembleDebug`。

```sh
cd android
./gradlew :app:assembleDebug
```

安装 `app/build/outputs/apk/debug/app-debug.apk`。打开「设置 → 服务器地址」，输入公网 IPv4 或粘贴服务器生成的 HTTPS 连接地址，点击「保存并连接」。首次使用对讲时授予录音权限。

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

### H5 和微信小程序

手机浏览器打开 `https://PUBLIC_IP/p4-intercom/rtc/`。首次连接默认小车，可在顶部切换车辆。每辆车同一时间只能有一个控制端，换客户端前先点「结束通讯」。

微信小程序在「设置」中选择双摇杆、陀螺仪、仅直连和双画面录制，控制页提供灯光、对讲、画面设置、环境探测和求助。画面停滞或小车离线会禁用驾驶控件。录制由网页在本机合成，内部声音只包含控制页播放的小车音频。导出、相机和运动传感器的支持取决于微信内核及设备权限。

**升级时需同步更新服务器和小程序。** 控制页来自服务器上的 `web-view` 网页。准备自己的小程序 AppID，在微信公众平台验证 HTTPS 业务域名后，在小程序「设置」粘贴 `https://CONTROL_HOST/p4-intercom/rtc/`。已有 Android 公网 IP 部署可保留现有地址，按[服务器说明](server/README.md#微信小程序与公网-ip-共用服务器)增配域名。详见[小程序导入和测试](miniprogram/README.md)。

## 常见问题

| 现象 | 排查顺序 |
| --- | --- |
| 页面打不开，或 App 提示连接失败 | 检查防火墙 TCP 80、443，确认 `docker compose ps` 中的状态，读 `https` 日志检查证书，再请求 `/p4-intercom/rtc/cars` |
| 车辆一直离线 | 检查实际烧录的板型、`INTERCOM_HOST` 和 `DEVICE_KEY`。从串口确认 USB 枚举、SIM 注册、PPP 获得 IP、系统校时和 WSS 连接 |
| 车辆在线但没有画面 | 先退出其他手机或 H5 的观看会话。确认摄像头、ICE 配置及 TURN 的 3478 和 UDP 中继范围。可切到标清检查蜂窝带宽 |
| 电池供电时反复断线 | 比对电脑供电和电池供电，查看 4G 模块的供电压降。复现后用 Flash 日志区分 P4 复位、USB 断开、PPP 重拨与信令重连 |
| 环境探测提示不可用 | 先确认 App 正在收到画面，再检查服务端的 `DEEPSEEK_API_KEY`、到 DeepSeek 的出站连接和 `signaling` 日志 |

Flash 日志可以在下一次接回电脑时读取。进入 `firmware/`，先创建 `logs/` 目录，再运行 `python tools/read_boot_log.py --port COM18 --output logs/battery-test.txt`，替换为实际串口。读取会短暂重启开发板。`logs/` 已被 Git 忽略。分享日志前移除设备密钥、真实 IP 和其他私人信息。 [日志说明](firmware/README.md#电池供电时的掉线日志)

## 代码目录

| 目录 | 内容 |
| --- | --- |
| [firmware/](firmware/) | 原生 ESP-IDF 工程、4G USB PPP、H.264 摄像头、双向音频、车端执行器和 Flash 诊断 |
| [android/](android/) | 原生 Android 控制台、WebRTC 客户端、双摇杆、陀螺仪和环境探测 |
| [server/](server/) | Node.js 信令、环境分析 API、H5 页面、Docker Compose 和 HTTPS/TURN 配置 |
| [miniprogram/](miniprogram/) | 微信小程序 WebView 入口 |
| [docs/hardware/](docs/hardware/) | 灯光和电调接线资料 |
