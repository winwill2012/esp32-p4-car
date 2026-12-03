# ESP32-P4 固件

固件使用 PlatformIO，默认构建 CB V3.2。使用旧板时，显式选择它的构建环境。

| 开发板 | PlatformIO 环境 | ESP-IDF | 芯片修订目标 | 转向舵机信号 |
| --- | --- | --- | --- | --- |
| 慧勤智远 ESP32-P4 CB V3.2 | `waiken-p4-v32` | 5.5.5 | ESP32-P4 Rev 3.1–3.99 | GPIO20（P6 第 31 脚） |
| 慧勤智远 ESP32-P4 CB V1.2 | `waiken-p4` | 5.5.1 | ESP32-P4 Rev 0.1–1.99 | GPIO21（P6 第 34 脚） |

V3.2 使用 ESP32-P4NRW32X、16 MB QSPI Flash 和 32 MB PSRAM。该板的 GPIO21 接屏幕供电开关，GPIO19 接板载 ESP32-C6 的使能。舵机信号从原来的 P6 第 34 脚移到第 31 脚。GPIO20 和四路车灯引脚同时引到 SPI 屏接口，使用本项目接线时请留空该接口。

## 硬件连接

| 模块 | 接线或设置 |
| --- | --- |
| OV5647 | 接 CSI 摄像头排线座。GPIO28 和 GPIO29 用于板上的 I²C 总线 |
| Air780E | 接 USB-A Host。当前配置匹配 USB VID:PID `19d1:0001` 的第 2 号接口；模块使用支持 USB PPP 的 AT 固件和已开通流量的 SIM |
| ES8311 | 板载音频使用 GPIO2、GPIO3、GPIO4、GPIO5、GPIO6，GPIO11 控制功放 |
| 转向舵机 | 信号脚依上表接线。舵机使用符合规格的电源，与 ESP32 共地 |
| 有刷电调（V3.2） | 油门信号接 GPIO15（P6 第 28 脚），信号地接 GND（P6 第 5 或第 6 脚）。GPIO15 与触摸屏中断信号共用。P4 独立供电时，电调的 5.7 V BEC 红线应单独绝缘 |
| 车灯 | 前大灯 GPIO7（P6 第 24 脚），倒车灯 GPIO8（第 23 脚），左转向灯 GPIO9（第 26 脚），右转向灯 GPIO10（第 25 脚）。四路控制引脚均为低电平点亮 |

GPIO3 已用于板载扬声器的 I²S 数据输出。舵机 PWM 为 50 Hz，中位 1500 µs，当前行程为 975–2025 µs，松手或超过 450 ms 没有有效转向指令时回中。首次联调时架空车轮，确认实际左右方向、中位和机械限位。

电调 PWM 为 50 Hz，1500 µs 停止。按本车的电机方向，左摇杆前推逐步缩短至 1100 µs，后拉逐步加长至 1900 µs。启动时保持中位至少 2 秒，切换前进和倒车前保持中位至少 250 ms。松手、结束会话或油门指令过期时恢复中位。油门指令到达车端后最多保持 450 ms，同时受信令服务器发出后 750 ms 的总时限约束。首次测试要架空驱动轮。若电调有「有刹车／无刹车」开关，需要一次后拉直接进入倒车时选无刹车档。

OV5647 使用乐鑫的 1280×960 RAW10 模式采集。高清编码中央 1280×720，标清把同一视野缩小到 640×360。两档均为 16:9、目标 20 fps，目标视频码率分别为 2.4 Mbps 和 1.1 Mbps。若 RAW10 模式初始化失败，固件会尝试恢复 800×800 采集和 800×450 高清输出。

RAW10 模式使用 GBRG Bayer 排列和 ESP32-P4 ISP 的 Bayer 降噪。曝光通常上限为 8 ms，弱光需要高增益时可延长至 10 ms。标清以 2×2 区域平均缩小画面，减少缩放产生的噪点和混叠。

车端麦克风在回声消除后、Opus 编码前自动调节上行人声音量，保留静音门限和峰值保护。

## 配置和构建

使用公网 IP 的 Compose 部署时，直接把服务器生成的 `setup-output/config.local.h` 复制到固件的 `firmware/src/config.local.h`。手动部署时，可复制 [config.example.h](src/config.example.h) 为同目录的 `config.local.h` 并填写以下两项。

| 配置 | 内容 |
| --- | --- |
| `INTERCOM_HOST` | 对讲服务器的公网 IPv4 或 HTTPS 域名，省略协议、端口与路径 |
| `DEVICE_KEY` | 与服务器一致的 64 位十六进制设备密钥 |

在仓库根目录构建 V3.2 固件，本项目使用 PlatformIO Core 6.1.19 验证。首次构建需要下载 PlatformIO 平台、ESP-IDF 组件和经过 SHA‑256 校验的 Opus 1.5.2 源码。V1.2 使用 `-e waiken-p4`。

```sh
pio run -d firmware -e waiken-p4-v32
```

## 烧录

V3.2 首次烧录前，备份原板 Flash。将板上的 `COM` 接口接到电脑，确认芯片修订版为 3.x，然后用对应环境烧录引导程序、分区表和应用。以下以 Windows 上的 `COM18` 为例，请换成实际下载串口。

```sh
pio run -d firmware -e waiken-p4-v32 -t upload --upload-port COM18
pio device monitor -d firmware -e waiken-p4-v32 --port COM18
```

如果 V1.2 已使用本项目或原型板的匹配分区布局，可以只更新应用固件。

```sh
python -m esptool --chip esp32p4 --port COM18 --baud 460800 write-flash 0xd00000 firmware/.pio/build/waiken-p4/firmware.bin
```

[partitions.csv](partitions.csv) 将应用放在 `0xd00000`，适用于本项目使用的 16 MB Flash 布局。单独更新应用前，核对板型、芯片版本和现有分区表。监视串口使用 115200 波特率。

```sh
pio device monitor -d firmware -e waiken-p4 --port COM18
```

正常启动时，串口依次报告 Air780E 枚举和 PPP 分配 IP、系统时间同步、WebRTC 信令连接。在网页建立会话后开始推流和对讲。
