import hashlib
import struct
import subprocess
import sys
import tempfile
import unittest
import zlib
from pathlib import Path
from unittest.mock import MagicMock, patch

import read_boot_log as reader


def sector(sequence, slots):
    data = bytearray(b"\xff" * 4096)
    header = struct.pack("<4sHHI", b"P4LG", 1, 16, sequence)
    data[:16] = header + struct.pack("<I", zlib.crc32(header))
    for index, payload in slots.items():
        prefix = struct.pack("<4sHH", b"P4LR", len(payload), 0)
        record = prefix + struct.pack("<II", zlib.crc32(payload, zlib.crc32(prefix)), 0) + payload
        pos = 16 + index * 272
        data[pos:pos + len(record)] = record
    return data


def entry(name=b"p4logs", start=0xA0000, size=0x20000, kind=1, subtype=0x40, flags=0):
    return struct.pack("<2sBBII16sI", b"\xaa\x50", kind, subtype, start, size, name, flags)


def table(*entries):
    data = b"".join(entries)
    checked = data + b"\xeb\xeb" + b"\xff" * 14 + hashlib.md5(data).digest()
    return checked.ljust(4096, b"\xff")


class LogReaderTest(unittest.TestCase):
    def test_power_loss_rotation_reboot_and_counter_wrap(self):
        # Array order follows flash addresses, and uptime restarts at each boot.
        first = sector(0xFFFFFFFE, {0: b"boot A +999", 14: b"last message"})
        second = sector(0xFFFFFFFF, {1: b"boot B +0", 2: b"partially written", 4: b"resumed +17"})
        second[16 + 2 * 272 + 17] ^= 0x40  # torn payload, next valid slot still readable
        second[16 + 3 * 272:16 + 3 * 272 + 4] = b"P4LR"  # torn header
        damaged_sector = sector(1, {0: b"untrusted"})
        damaged_sector[8] ^= 1
        newest = sector(2, {0: "已连接".encode()})
        result = reader.decode(sector(0, {0: b"boot C +0"}) + damaged_sector + newest
                               + b"\xff" * 4096 + first + second)
        self.assertEqual(result.records, [b"boot A +999", b"last message", b"boot B +0",
                                          b"resumed +17", b"boot C +0", "已连接".encode()])
        self.assertEqual(result.issues, {"invalid sector header": 1, "incomplete or damaged slot": 2})

    def test_truncated_dump_keeps_complete_records(self):
        partial = sector(17, {0: b"previous", 1: b"unfinished"})[:16 + 272 + 17]
        result = reader.decode(partial)
        self.assertEqual(result.records, [b"previous"])
        self.assertEqual(result.issues["partial sector"], 1)

    def test_full_record_and_unused_partition(self):
        self.assertEqual(reader.decode(sector(0, {0: b"x" * 256})).records, [b"x" * 256])
        self.assertEqual(reader.decode(b"\xff" * 4096).records, [])
        for bad in (b"", b"not a log"):
            with self.subTest(bad=bad), self.assertRaises(ValueError):
                reader.decode(bad)

    def test_partition_lookup_depends_on_label_type_bounds_and_checksum(self):
        flash_size = 16 * 1024 * 1024
        self.assertEqual(reader.find_log_partition(table(entry(start=0x21000)), flash_size),
                         (0x21000, 0x20000))
        corrupt = bytearray(table(entry()))
        corrupt[12] ^= 1
        for image in [corrupt, table(entry(b"nvs")), table(entry(kind=0)), table(entry(subtype=2)),
                      table(entry(flags=1)), table(entry(start=0x8000)), table(entry(start=0x21001)),
                      table(entry(size=0x101)), table(entry(start=flash_size)), table(entry(), entry()),
                      table(entry(), entry(b"other", start=0xA1000)), b"\xff" * 14]:
            with self.subTest(image=image[:32]), self.assertRaises(ValueError):
                reader.find_log_partition(image, flash_size)

    def test_board_snapshot_reads_only_validated_range_then_resets(self):
        tool = MagicMock()
        rom = tool.detect_chip.return_value.__enter__.return_value
        rom.CHIP_NAME = "ESP32-P4"
        stub = tool.cmds.run_stub.return_value
        util = MagicMock()
        util.flash_size_bytes.return_value = 16 * 1024 * 1024
        payload = sector(0, {0: b"hello"})
        with patch.dict(sys.modules, {"esptool": tool, "esptool.util": util}):
            tool.cmds.read_flash.side_effect = [table(entry(start=0x21000, size=4096)), payload]
            self.assertEqual(reader.read_board("mock", 460800), payload)
            self.assertEqual([c.args[1:] for c in tool.cmds.read_flash.call_args_list],
                             [(0x8000, 4096), (0x21000, 4096)])
            tool.cmds.reset_chip.assert_called_once_with(stub, "hard-reset")
            tool.cmds.read_flash.reset_mock()
            tool.cmds.read_flash.side_effect = [table(entry(b"not-logs"))]
            with self.assertRaises(ValueError):
                reader.read_board("mock", 115200)
            self.assertEqual(tool.cmds.read_flash.call_count, 1)
            self.assertEqual(tool.cmds.reset_chip.call_count, 2)

    def test_esp_idf_esptool_four_snapshot_and_reset(self):
        tool = MagicMock()
        del tool.cmds.run_stub
        rom = tool.detect_chip.return_value.__enter__.return_value
        rom.CHIP_NAME = "ESP32-P4"
        stub = rom.run_stub.return_value
        util = MagicMock()
        util.flash_size_bytes.return_value = 16 * 1024 * 1024
        payload = sector(0, {0: b"hello"})
        with patch.dict(sys.modules, {"esptool": tool, "esptool.util": util}):
            stub.read_flash.side_effect = [table(entry(start=0x21000, size=4096)), payload]
            self.assertEqual(reader.read_board("mock", 460800), payload)
            self.assertEqual([c.args for c in stub.read_flash.call_args_list],
                             [(0x8000, 4096), (0x21000, 4096)])
            stub.hard_reset.assert_called_once()

    def test_offline_cli_utf8(self):
        with tempfile.TemporaryDirectory() as directory:
            raw = Path(directory, "日志.bin")
            output = Path(directory, "导出.txt")
            raw.write_bytes(sector(0, {0: "启动\r\n".encode(), 1: "重新连接".encode()}))
            subprocess.run([sys.executable, "-B", reader.__file__, "--input", str(raw),
                            "--output", str(output)], check=True, capture_output=True)
            self.assertEqual(output.read_text(encoding="utf-8"), "启动\n重新连接\n")


if __name__ == "__main__":
    unittest.main()
