"""Run the bundled images through esptool against a 16 MiB in-memory P4."""
import hashlib
import struct
import unittest
from unittest.mock import Mock, patch
import zlib

from esptool.targets.esp32p4 import ESP32P4ROM, ESP32P4StubLoader

import device
from payload import APP, ASSETS, CONFIG, REVISIONS, load_images
from provision import make_partition


class MemoryP4(ESP32P4StubLoader):
    """Replace the serial device side of esptool's compressed stub protocol."""

    def __init__(self, revision_word):
        self.rom = ESP32P4ROM(port=Mock())
        super().__init__(self.rom)
        self.revision_word = revision_word
        self.rom.read_reg = self.read_reg
        self.rom.run_stub = lambda stub: self
        self.flash = bytearray(b"\xa5") * (16 * 1024 * 1024)
        self.writes = []
        self.digests = []
        self.resets = 0

    def read_reg(self, addr):
        return self.revision_word if addr == self.EFUSE_BLOCK1_ADDR + 8 else 0

    def run_spiflash_command(self, cmd, *args, **kwargs):
        # JEDEC ID, SFDP discovery signature, reset-enable and reset.
        return {0x9F: 0x1840EF, 0x5A: 0x50444653, 0x66: 0, 0x99: 0}[cmd]

    def hard_reset(self):
        self.resets += 1

    def read_flash(self, offset, length, progress_fn=None):
        return bytes(self.flash[offset:offset + length])

    def command(self, op, data=b"", chk=0, **kwargs):
        cmds = self.ESP_CMDS
        if op == cmds["FLASH_DEFL_BEGIN"]:
            size, self.blocks, _, offset, encrypted = struct.unpack("<5I", data)
            if encrypted or offset % 4096 or offset + size > len(self.flash):
                raise AssertionError("invalid flash range")
            self.writes.append((offset, size))
            erased = (size + 4095) & ~4095
            self.flash[offset:offset + erased] = b"\xff" * erased
            self.cursor, self.end, self.seq = offset, offset + size, 0
            self.stream = zlib.decompressobj()
        elif op == cmds["FLASH_DEFL_DATA"]:
            length, seq = struct.unpack_from("<II", data)
            block = data[16:]
            if (length, seq, chk) != (len(block), self.seq, self.checksum(block)):
                raise AssertionError("invalid flash block")
            raw = self.stream.decompress(block)
            if self.cursor + len(raw) > self.end:
                raise AssertionError("data exceeds requested range")
            self.flash[self.cursor:self.cursor + len(raw)] = raw
            self.cursor += len(raw)
            self.seq += 1
        elif op == cmds["FLASH_DEFL_END"]:
            if self.cursor != self.end or self.seq != self.blocks or not self.stream.eof:
                raise AssertionError("incomplete transfer")
        elif op == cmds["SPI_FLASH_MD5"]:
            offset, size = struct.unpack_from("<II", data)
            self.digests.append((offset, size))
            return 0, hashlib.md5(self.read_flash(offset, size)).digest() + b"\0\0"
        elif op not in (cmds["CHANGE_BAUDRATE"], cmds["SPI_SET_PARAMS"]):
            raise AssertionError(f"unexpected stub operation {op:#x}")
        return 0, b"\0\0"


@unittest.skipUnless(all((ASSETS / b / "sha256.json").is_file() for b in REVISIONS),
                     "Prepare the generic flasher payloads first")
class MemoryTests(unittest.TestCase):
    def exercise(self, board, revision_word):
        images = load_images(board)
        target = MemoryP4(revision_word)
        expected = target.flash.copy()
        first = ("1.1.1.1", "abcd0123" * 8)
        second = ("8.8.8.8", "ef456789" * 8)
        for cycle, (mode, config) in enumerate(
                [("full", first), ("config", second), ("upgrade", None)], 1):
            parts = {} if mode == "config" else images.copy()
            if config:
                parts[CONFIG] = make_partition(*config)
            for offset, data in parts.items():
                # The chip erases whole sectors even for a partial final sector.
                end = (offset + len(data) + 4095) & ~4095
                expected[offset:end] = data.ljust(end - offset, b"\xff")
            target.writes.clear()
            target.digests.clear()
            progress = []
            with patch.object(device.esptool, "detect_chip", return_value=target.rom):
                result = device.flash("COM999", "auto", mode, config,
                                      lambda percent, text: progress.append(percent))
            self.assertEqual(result, board)
            self.assertEqual(target.resets, cycle)
            self.assertEqual(progress, sorted(progress))
            self.assertIn(89, progress)
            self.assertEqual(progress[-1], 100)
            ranges = sorted((o, len(d)) for o, d in parts.items())
            preflight = [(APP, len(images[APP]))] if mode == "config" else []
            self.assertEqual(target.writes, ranges)
            self.assertEqual(target.digests, preflight + ranges + ranges)
            self.assertTrue(target.flash == expected, f"unexpected flash bytes after {mode}")
            if mode == "config":
                # Replace a corrupted application while preserving the second NVS.
                target.flash[APP] ^= 1

    def test_rev_0_1(self):
        self.exercise("v1.2", 0x01)

    def test_rev_3_1(self):
        self.exercise("v3.2", 0x31)

    def test_corruption_after_write_fails_final_verification(self):
        target = MemoryP4(0x31)
        for offset, data in load_images("v3.2").items():
            target.flash[offset:offset + len(data)] = data
        progress = []

        def inject_fault(percent, text):
            progress.append(percent)
            if percent == 91:
                target.flash[CONFIG] ^= 1

        with patch.object(device.esptool, "detect_chip", return_value=target.rom):
            with self.assertRaisesRegex(device.FlashError, "校验未通过"):
                device.flash("COM999", "auto", "config", ("1.1.1.1", "abcd0123" * 8), inject_fault)
        self.assertEqual(progress[-1], 91)
        self.assertEqual(target.resets, 0)
