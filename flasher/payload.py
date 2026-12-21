"""Only package the explicitly generic, board-specific IDF build products."""
import hashlib
import json
from pathlib import Path
import re
import struct
import sys

from esptool.bin_image import LoadFirmwareImage

VERSION = "1.0.0"
BOOT, TABLE, CONFIG, APP = 0x2000, 0x8000, 0x10000, 0xD00000
REVISIONS = {"v3.2": (301, 399), "v1.2": (1, 199)}
FILES = {BOOT: "bootloader/bootloader.bin", TABLE: "partition_table/partition-table.bin", APP: "p4_intercom.bin"}
ROOT = Path(__file__).resolve().parents[1]
ASSETS = (Path(sys._MEIPASS) / "payload" if getattr(sys, "frozen", False)
          else ROOT / "tmp" / "flasher-build" / "payload")


def build_path(board):
    return ROOT / "firmware" / ("build-tool-" + board.replace(".", ""))


def validate_images(board, images):
    if set(images) != set(FILES) or len(images[BOOT]) > TABLE - BOOT or len(images[APP]) > 0x300000:
        raise ValueError("固件文件缺失或超出分区大小。")
    for offset in (BOOT, APP):
        fw = LoadFirmwareImage("esp32p4", images[offset])
        if (fw.chip_id != 18 or (fw.min_rev_full, fw.max_rev_full) != REVISIONS[board]
                or not fw.append_digest or fw.stored_digest != fw.calc_digest
                or fw.checksum != fw.calculate_checksum()):
            raise ValueError("芯片修订版本或固件校验值不符。")
    if b"P4CAR_NVS_V1" not in images[APP] or re.search(rb"Authorization: Bearer [0-9a-fA-F]{64}", images[APP]):
        raise ValueError("拒绝打包非通用固件。")
    table = images[TABLE]
    expected = [
        (1, 2, 0x9000, 0x4000, b"nvs", 0),
        (1, 1, 0xF000, 0x1000, b"phy_init", 0),
        (1, 2, CONFIG, 0x4000, b"p4config", 2),
        (1, 0x40, 0xBC0000, 0x40000, b"p4logs", 0),
        (0, 0x10, APP, 0x300000, b"intercom", 0),
    ]
    rows = b"".join(struct.pack("<HBBII16sI", 0x50AA, *row) for row in expected)
    checksum = b"\xeb\xeb" + b"\xff" * 14 + hashlib.md5(rows).digest()
    if table != (rows + checksum).ljust(0xC00, b"\xff"):
        raise ValueError("分区表与烧录工具不兼容。")


def load_images(board):
    folder = ASSETS / board
    hashes = json.loads((folder / "sha256.json").read_text(encoding="utf-8"))
    files = {}
    for offset, name in FILES.items():
        data = (folder / Path(name).name).read_bytes()
        if hashlib.sha256(data).hexdigest() != hashes[name]:
            raise ValueError("固件校验失败。")
        files[offset] = data
    validate_images(board, files)
    return files
