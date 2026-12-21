# 微联小车 Windows 烧录工具

面向使用慧勤智远 ESP32-P4 CB V3.2 或 V1.2、16 MB Flash 的用户。解压源码后，在 Windows x64 电脑上打开 [`downloads/`](../downloads/) 中的 EXE。电脑需要能识别开发板的 USB 串口。烧录无需联网，无需另装 ESP-IDF、Python、PlatformIO 或 esptool。自行打包的工具输出到本地 `dist/`。

## 第一次使用

1. 停车并结束手机通讯。若要保留开发板的原程序，请先自行备份。用支持数据传输的 USB 线将电脑连接到开发板标有 **COM** 的接口。烧录期间保持供电。
2. 打开「微联小车烧录工具」，选择串口。多个串口时可对比插拔前后的列表，找出新出现的 COM 号。默认按芯片修订版本选择固件，也可以指定板型进行双重核对。自动识别仅适用于上述两种板型，无法识别其他开发板的接线。
3. 新板和从旧版迁移的小车选「完整烧录」。点击「导入配置文件」，选择从自己服务器安全下载的 `setup-output/config.local.h`，也可以手填公网 IPv4 和设备密钥。IP 只填数字和点，不带协议、端口或路径。
4. 默认车使用服务器 `.env` 的 `DEVICE_KEY`。通过[新增小车脚本](../server/README.md#添加其他小车)登记的额外车辆，请导入各自的 `setup-output/cars/<车辆ID>/config.local.h`，或填写对应的 `P4_CARS` 中的 `key`。密钥为 64 位十六进制字符。请勿使用 `TURN_SECRET`、API Key 或其他车辆的密钥。
5. 核对串口与服务器地址，点击「一键烧录」。看到 100% 和校验成功后等待小车启动。在 Android App 的「设置」中填写同一个公网 IP，检查车辆状态和画面。写入校验只能确认板上的数据，无法确认密钥与服务器匹配或移动网络可用。

工具在内存中生成独立的设备配置，不把输入的密钥写入电脑日志、命令行或临时配置文件。板上使用明文 NVS，分区的只读属性限制固件写入。请私下保管原始配置、开发板及 Flash 备份。不要把自己的配置文件随工具一起分发。

## 三种烧录方式

| 模式 | 写入范围 | 适用场景 |
| --- | --- | --- |
| 完整烧录 | 引导程序、分区表、设备配置和应用 | 新板、旧固件迁移或重新安装，会覆盖原程序与小车配置 |
| 仅改配置 | 仅写 `p4config` | 更换服务器或密钥。工具先检查分区表和板上应用与本版通用固件是否匹配 |
| 保留配置升级 | 引导程序、分区表和应用 | 已使用通用固件。先核对分区表和板上配置完整性，通过后保留原配置，忽略输入框 |

三种模式都不会主动擦除整片 Flash。按本项目的布局，默认 NVS 和 `p4logs` 日志分区不在写入范围内。对于不同分区布局的旧程序，完整烧录可能覆盖其数据。工具不会修改 eFuse，不接受开启安全下载、安全启动或 Flash 加密的芯片。

## 常见问题

- **没有串口**　确认插入板上的 COM 口，换一条数据线，检查 Windows 设备管理器中 USB 转串口驱动是否正常。
- **连接失败**　关闭串口监视器等占用端口的程序。需要时按住 BOOT、轻按复位，进入下载模式后松开 BOOT，再试一次。若操作中止后仍停留在下载模式，手动按复位。
- **板型不符**　V3.2 对应芯片 Rev 3.1–3.99，V1.2 对应 Rev 0.1–1.99。请核对开发板型号，勿绕过检查。
- **旧配置不可用**　用服务器的配置文件重新完整烧录一次。旧私有固件的密钥编在程序中，工具不会尝试提取。
- **校验失败**　保持小车停车，检查供电和 USB 数据线，重新完整烧录，校验通过后再使用。

## 开发者打包

在 ESP-IDF 6.1.0 终端进入仓库根目录。先分别构建两个板型的通用固件，独立构建目录可避免沿用其他配置。工程的默认私有构建继续使用 `firmware/src/config.local.h`。通用构建不会包含这个文件。

```powershell
Set-Location firmware
idf.py -B build-tool-v32 -D "P4_BOARD=v3.2" -D "P4_GENERIC_FIRMWARE=ON" -D "SDKCONFIG=$PWD/build-tool-v32/sdkconfig" build
idf.py -B build-tool-v12 -D "P4_BOARD=v1.2" -D "P4_GENERIC_FIRMWARE=ON" -D "SDKCONFIG=$PWD/build-tool-v12/sdkconfig" build
Set-Location ..
```

在安装了 Python 3.13 x64（含 Tk）的 Windows 电脑上，从仓库根目录用普通 PowerShell 运行以下命令。

```powershell
python -m venv tmp/flasher-venv
$python = (Resolve-Path tmp/flasher-venv/Scripts/python.exe).Path
& $python -m pip install -r flasher/requirements-build.txt
& $python -B flasher/build.py --prepare-only
Push-Location flasher
& $python -B -m unittest discover -s tests
Pop-Location
& $python -B flasher/build.py
```

打包流程会校验两套镜像、芯片修订版本、通用固件标记、分区布局和烧录参数。打包完成自动在独立目录执行 EXE 的 `--self-test`，检查运行库、窗口、镜像、NVS 和两个版本的下载桩，输出 EXE 的 SHA-256。自检不打开串口。测试用 16 MiB 内存模拟开发板写入，不能替代实机验收。

烧录使用 [esptool](https://github.com/espressif/esptool) 的 Python API，配置使用 [Espressif NVS 生成器](https://github.com/espressif/esp-idf) 在内存中生成。打包过程只从构建目录选取通用固件需要的三个二进制文件。第三方许可说明随程序打包，构建时也可在 `tmp/flasher-build/payload/licenses.txt` 查看。
