# ESP32-P4 固件

固件支持乐鑫原生 ESP-IDF 6.1.0 和 5.5.5。默认板型为 CB V3.2，CB V1.2 通过 `P4_BOARD` 选择。

| 开发板 | `P4_BOARD` | ESP-IDF | 芯片修订目标 | 转向舵机信号 |
| --- | --- | --- | --- | --- |
| 慧勤智远 ESP32-P4 CB V3.2 | `v3.2` | 6.1.0 / 5.5.5 | ESP32-P4 Rev 3.1–3.99 | GPIO20（P6 第 31 脚） |
| 慧勤智远 ESP32-P4 CB V1.2 | `v1.2` | 6.1.0 / 5.5.5 | ESP32-P4 Rev 0.1–1.99 | GPIO21（P6 第 34 脚） |

V3.2 使用 ESP32-P4NRW32X、16 MB QSPI Flash 和 32 MB PSRAM。该板的 GPIO21 接屏幕供电开关，GPIO19 接板载 ESP32-C6 的使能。舵机信号从原来的 P6 第 34 脚移到第 31 脚。GPIO20 和四路车灯引脚同时引到 SPI 屏接口，使用本项目接线时请留空该接口。

## 硬件连接

| 模块 | 接线或设置 |
| --- | --- |
| OV5647 | 接 CSI 摄像头排线座。GPIO28 和 GPIO29 用于板上的 I²C 总线 |
| USB 4G 模块 | 将模块的原生 USB 数据口接 P4 的 USB-A Host，插入已开通流量的 SIM 卡。模块固件须提供可拨 PPP 的 USB 串口 |
| ES8311 | 板载音频使用 GPIO2、GPIO3、GPIO4、GPIO5、GPIO6，GPIO11 控制功放 |
| 转向舵机 | 信号脚依上表接线。舵机使用符合规格的电源，与 ESP32 共地 |
| 有刷电调（V3.2） | 油门信号接 GPIO15（P6 第 28 脚），信号地接 GND（P6 第 5 或第 6 脚）。GPIO15 与触摸屏中断信号共用。P4 独立供电时，电调的 5.7 V BEC 红线应单独绝缘 |
| 车灯 | 前大灯 GPIO7（P6 第 24 脚），倒车灯 GPIO8（第 23 脚），左转向灯 GPIO9（第 26 脚），右转向灯 GPIO10（第 25 脚）。四路控制引脚均为低电平点亮 |

同一板型的固件按 USB VID:PID 自动选择拨号接口。更换下列模块时，断电换接后重新上电即可。

| 4G 模块 | USB VID:PID | USB 拨号接口号 |
| --- | --- | --- |
| 移远 EC20 R2.x（含常见 EC20-CE） | `2c7c:0125` | EC20F 使用接口 3 拨号，接口 2 可同时查询注册状态。其他布局可使用接口 2 拨号 |
| 移远早期 EC20 | `05c6:9215` | 3 |
| 合宙 Air724UG（AT 固件） | `1782:4e00` | 3 |
| 合宙 Air780E | `19d1:0001` | 2 |

如果 Air780E 出现 `Device ... suddenly disconnected`，随后又以 `19d1:0001` 枚举，表示 P4 的 USB 主机已经丢失该设备。V3.2 的 USB-A 从 `SYS_5V` 供电。排查时可在模块转接板的供电输入端测量掉线瞬间的电压，或按转接板的规格使用支持独立供电、隔离上游电源的接法做对照。固件在收到 USB 移除事件后会关闭旧 PPP 会话，在新接口完成拨号后恢复传输。

实测型号 EC20F 使用 IPv4 建立 USB PPP 链路。使用相同 SIM 和 APN 的双栈测试中，模块会在拨号成功后不久重新搜网。Air724UG 和 Air780E 使用各自原有的 PPP 协商方式。

开机搜网时，串口会输出 `Network registration CEREG=<n>,<stat>`。第二个数为 2 表示正在搜网，3 表示 LTE 注册被拒，1 或 5 表示已经注册，可以拨号。EC20 回落到 2G 或 3G 时，也能在 `CGREG` 确认分组数据服务已注册后拨号。注册检查失败后，固件等待 15 秒再试。已拨号后若信令长时间无响应，固件会检查项目服务器和独立公网地址的连通性。连续两轮确认链路异常时自动重拨。

接口号依据[乐鑫 USB PPP 示例](https://github.com/espressif/esp-iot-solution/blob/master/examples/usb/host/usb_cdc_4g_module/main/app_main.c)、[移远 USB 驱动手册](https://quectel.com/content/uploads/2024/02/Quectel_WCDMALTE_Linux_USB_Driver_User_Guide_V1.8-4.pdf#page=9)及 [Air72xU 的 USB 接口说明](https://github.com/torvalds/linux/commit/da90e45d5afc4da2de7cd3ea7943d0f1baa47cc2)。

GPIO3 已用于板载扬声器的 I²S 数据输出。舵机 PWM 为 50 Hz，中位 1500 µs，当前行程为 975–2025 µs，松手或超过 450 ms 没有有效转向指令时回中。首次联调时架空车轮，确认实际左右方向、中位和机械限位。

电调 PWM 为 50 Hz，1500 µs 停止。按本车的电机方向，左摇杆前推逐步缩短至 1100 µs，后拉逐步加长至 1900 µs。启动时保持中位至少 2 秒，切换前进和倒车前保持中位至少 250 ms。松手、结束会话或油门指令过期时恢复中位。油门指令到达车端后最多保持 450 ms，同时受信令服务器发出后 750 ms 的总时限约束。首次测试要架空驱动轮。若电调有「有刹车／无刹车」开关，需要一次后拉直接进入倒车时选无刹车档。

OV5647 使用乐鑫的 1280×960 RAW10 模式采集。高清编码中央 1280×720，标清把同一视野缩小到 640×360。两档均为 16:9、目标 20 fps，目标视频码率分别为 2.4 Mbps 和 1.1 Mbps。若 RAW10 模式初始化失败，固件会尝试恢复 800×800 采集和 800×450 高清输出。

接收端通过 WebRTC REMB 报告可用带宽时，P4 会在当前分辨率下降低 H.264 码率，带宽恢复后逐步回升到所选档位。转向、油门和松杆指令通过当前会话的 WebSocket 接收回调直接交给执行器，避开 ICE 协商队列。更换会话或信令掉线时，车端清除旧会话的控制权限并归零。

RAW10 模式使用 GBRG Bayer 排列和 ESP32-P4 ISP 的 Bayer 降噪。曝光通常上限为 8 ms，弱光需要高增益时可延长至 10 ms。标清以 2×2 区域平均缩小画面，减少缩放产生的噪点和混叠。

车端麦克风在回声消除后、Opus 编码前自动调节上行人声音量，保留静音门限和峰值保护。

板载喇叭使用固件内置的普通话录音，开机即可播放。即使手机没有打开 App，也会按车端的实际连接状态播报。

| 车端事件 | 播报 |
| --- | --- |
| 上电后音频硬件就绪 | 已启动，等待联网 |
| 4G 拨号取得 IP 地址 | 联网成功，准备连接服务器 |
| 设备连上服务器的 WebSocket 信令服务 | 连接服务器成功 |
| 拨号掉线，或已建立的服务器连接断开 | 网络已断开，正在重连 |

同一次故障只播一次断线提示。若只有服务器连接中断，恢复后直接播「连接服务器成功」。手机结束观看时，小车可以继续保持服务器连接。

## 配置和构建

使用公网 IP 的 Compose 部署时，直接把服务器生成的 `setup-output/config.local.h` 复制到固件的 `firmware/src/config.local.h`。手动部署时，可复制 [config.example.h](src/config.example.h) 为同目录的 `config.local.h` 并填写以下两项。

| 配置 | 内容 |
| --- | --- |
| `INTERCOM_HOST` | 对讲服务器的公网 IPv4 或 HTTPS 域名，省略协议、端口与路径 |
| `DEVICE_KEY` | 与服务器一致的 64 位十六进制设备密钥 |

安装 ESP-IDF 6.1.0 或 5.5.5，以及对应的 ESP32-P4 工具链。打开对应版本的终端，在仓库根目录选择构建命令。首次配置会获取锁定的组件版本，并下载经过 SHA-256 校验的 Opus 1.5.2 源码。Windows PowerShell 中，请将 `-D` 和带引号的板型赋值分开写。

```sh
cd firmware
idf.py --version
# ESP-IDF 6.1，CB V3.2
idf.py -B build-idf61-v32 -D "P4_BOARD=v3.2" build
# ESP-IDF 6.1，CB V1.2
idf.py -B build-idf61-v12 -D "P4_BOARD=v1.2" build
```

使用 ESP-IDF 5.5.5 时，在该版本的终端把构建目录改为 `build-v32` 或 `build-v12`。切换 SDK 安装路径时，请用新的构建目录。

## 烧录

V3.2 首次烧录前，备份原板 Flash。将板上的 `COM` 接口接到电脑，确认芯片修订版为 3.x，然后在 `firmware` 目录使用已构建的板型目录烧录引导程序、分区表和应用。以下以 Windows 上的 `COM18` 为例，请换成实际下载串口。

```sh
idf.py -B build-idf61-v32 -p COM18 -b 460800 flash monitor
```

首次启用 Flash 日志时，需要同时更新分区表和应用。已有匹配分区布局（含 `p4logs`）的板可以只更新应用固件。以下是 V1.2 的示例。

```sh
idf.py -B build-idf61-v12 -p COM18 -b 460800 app-flash
```

[partitions.csv](partitions.csv) 将应用放在 `0xd00000`，适用于本项目使用的 16 MB Flash 布局。单独更新应用前，核对板型、芯片版本和现有分区表。监视串口使用 115200 波特率。

```sh
idf.py -B build-idf61-v12 -p COM18 monitor
```

串口出现 `Matched USB Modem` 时可核对匹配的模块和接口号。出现 `USB 4G PPP connected:` 和 IP 地址表示拨号成功，随后固件同步系统时间并连接 WebRTC 信令服务。若看到 `No matched USB Modem found`，记录前一行的 VID、PID 并与上表核对。

## 电池供电时的掉线日志

小车启动后自动把复位原因、USB 模块连接和断开、蜂窝注册、PPP 拨号和 WebRTC 连接等事件写入 `p4logs`。拔掉电脑的 USB 线后会继续记录。256 KiB 的分区最多容纳 960 条记录，写满后按扇区覆盖最旧记录。突然断电时，尚未写完的最后几条可能丢失；读回工具会跳过校验失败的记录。

复现掉线后，记下手机提示和大约时间，再用数据线接回 P4 的 `COM` 口。读取时板子会短暂重启，之前写好的记录会保留。在已激活的 ESP-IDF 终端中，进入 `firmware` 目录，将 `COM27` 换成实际端口。

```powershell
mkdir -Force logs
python tools/read_boot_log.py --port COM27 --output logs/battery-test.txt
```
