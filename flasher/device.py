"""ESP32-P4 USB serial operations. No configuration in files, process arguments or logs."""
import re

import esptool
from esp_pylib.logger import EspLog, EspLogBase
from serial.tools.list_ports import comports

from payload import APP, CONFIG, TABLE, REVISIONS, load_images
from provision import PARTITION_SIZE, make_partition, read_partition


class FlashError(Exception):
    """Only fixed, user-facing descriptions are passed to the UI."""


def ports():
    return sorted((p.device, p.description) for p in comports()
                  if re.fullmatch(r"COM[1-9]\d*", p.device, re.I))


class Progress(EspLogBase):
    """Only forward numerical write progress; never render raw serial traffic."""
    def __init__(self, emit, mode):
        self.emit = emit
        self.mode = mode
        self.writing = False
        self.last = 0

    def print(self, *args, **kwargs):
        pass

    note = warn = err = hint = debug = set_verbosity = print

    def progress_bar(self, cur_iter, total_iters, *args, **kwargs):
        # esptool starts a new progress bar for every compressed segment.
        if not self.writing or not total_iters or (self.mode != "config" and total_iters < 65536):
            return
        value = 24 + min(65, int(cur_iter * 65 / total_iters))
        if value > self.last:
            self.last = value
            self.emit(value, "正在写入设备配置" if self.mode == "config" else "正在写入固件，请保持 USB 连接")


def identify(rom, board):
    if rom.CHIP_NAME != "ESP32-P4":
        raise FlashError("连接的芯片不是 ESP32-P4，请确认串口。")
    if rom.secure_download_mode or rom.get_secure_boot_enabled() or rom.get_flash_encryption_enabled():
        raise FlashError("芯片已开启安全下载、安全启动或 Flash 加密，已停止写入。")
    rev = rom.get_chip_revision()
    actual = next((b for b, (low, high) in REVISIONS.items() if low <= rev <= high), None)
    if not actual:
        raise FlashError("内置固件不支持此芯片修订版本，未写入任何内容。")
    if board != "auto" and board != actual:
        raise FlashError(f"板型不符。芯片修订版本对应 CB {actual.upper()}，请核对开发板。")
    return actual


def flash(port, board, mode, config, emit):
    if not re.fullmatch(r"COM[1-9]\d*", port, re.I):
        raise FlashError("请先选择小车开发板的 COM 串口。")
    if mode not in ("full", "config", "upgrade") or board not in ("auto", *REVISIONS):
        raise FlashError("请选择有效的板型和烧录方式。")
    try:
        nvs = None if mode == "upgrade" else make_partition(*config)
    except (ValueError, TypeError):
        raise FlashError("请核对服务器公网 IPv4 和 64 位设备密钥。") from None

    previous = EspLog.instance
    progress = Progress(emit, mode)
    EspLog.set_logger(progress)
    failure = "连接失败。请关闭其他串口工具，检查数据线，或按住 BOOT 并轻按复位后重试。"
    try:
        emit(2, "正在连接开发板")
        with esptool.detect_chip(port, baud=115200, connect_attempts=3) as rom:
            actual = identify(rom, board)
            emit(7, f"已识别 ESP32-P4 · CB {actual.upper()}，正在检查固件")
            failure = "内置固件校验失败，请重新下载完整的烧录工具。"
            images = load_images(actual)
            failure = "无法初始化 Flash，请检查供电、串口与 USB 数据线。"
            esp = esptool.run_stub(rom)
            esp.change_baud(460800)
            esptool.attach_flash(esp)
            if esptool.detect_flash_size(esp) != "16MB":
                raise FlashError("本工具仅支持带 16 MB Flash 的 CB 开发板，已停止写入。")
            emit(15, f"CB {actual.upper()} · 16 MB，正在检查分区")
            if mode != "full":
                failure = "读取分区失败，请检查 USB 连接后重试。"
                if esptool.read_flash(esp, TABLE, len(images[TABLE]), no_progress=True) != images[TABLE]:
                    raise FlashError("板上分区与通用固件不匹配，请导入配置并选择「完整烧录」。")
            if mode == "config":
                # A private build can have the same partition table but ignore NVS.
                failure = "板上程序与本工具的通用固件不匹配，请选择「完整烧录」。"
                esptool.verify_flash(esp, [(APP, images[APP])])
            elif mode == "upgrade":
                failure = "未读到有效的原配置，请导入配置并选择「完整烧录」。"
                read_partition(esptool.read_flash(esp, CONFIG, PARTITION_SIZE, no_progress=True))
            parts = {} if mode == "config" else images.copy()
            if nvs is not None:
                parts[CONFIG] = nvs
            segments = sorted(parts.items())
            emit(24, "正在写入设备配置" if mode == "config" else f"正在写入 CB {actual.upper()} 固件")
            failure = "写入失败。请确认供电稳定，关闭占用串口的程序，再重新烧录。"
            progress.writing = True
            esptool.write_flash(esp, segments, flash_mode="dio", flash_freq="80m",
                                flash_size="16MB", compress=True)
            progress.writing = False
            emit(91, "正在校验 Flash 数据")
            failure = "Flash 校验未通过，请检查连接并重新烧录。"
            esptool.verify_flash(esp, segments, flash_mode="dio", flash_freq="80m", flash_size="16MB")
            emit(98, "校验通过，正在重启开发板")
            failure = "写入校验已通过，自动复位失败，请手动按一下复位键。"
            esptool.reset_chip(esp)
        emit(100, f"CB {actual.upper()} 烧录成功，已校验并发送复位指令。")
        return actual
    except FlashError:
        raise
    except (Exception, SystemExit):
        raise FlashError(failure) from None
    finally:
        EspLog.set_logger(previous)
