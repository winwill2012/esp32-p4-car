"""Read the ESP32-P4 boot log over USB or decode an existing p4logs dump."""

import argparse
import hashlib
import struct
import sys
import zlib
from collections import Counter
from contextlib import redirect_stdout
from dataclasses import dataclass
from pathlib import Path


SECTOR_SIZE = 4096
TABLE_OFFSET = 0x8000
PARTITION = struct.Struct("<2sBBII16sI")
SECTOR = struct.Struct("<4sHHII")
RECORD = struct.Struct("<4sHHII")
MAX_PAYLOAD = 256
SLOT_SIZE = RECORD.size + MAX_PAYLOAD
GEN_MASK = 0xFFFFFFFF


def find_log_partition(table, flash_size):
    """Validate the on-board ESP-IDF table before using its offset and size."""
    if len(table) != SECTOR_SIZE:
        raise ValueError("Incomplete partition table")
    ranges = []
    target = None
    checksum_seen = False
    # The ESP-IDF table occupies up to 0xc00 bytes; a signature may follow.
    for pos in range(0, 0xC00, PARTITION.size):
        row = table[pos:pos + PARTITION.size]
        if row == b"\xff" * PARTITION.size:
            if table[pos:0xC00] != b"\xff" * (0xC00 - pos):
                raise ValueError("Partition table contains data after an erased entry")
            break
        if checksum_seen:
            raise ValueError("Unexpected partition entry after MD5")
        if row[:16] == b"\xeb\xeb" + b"\xff" * 14:
            if hashlib.md5(table[:pos]).digest() != row[16:]:
                raise ValueError("Partition table MD5 mismatch")
            checksum_seen = True
            continue
        magic, kind, subtype, start, size, raw_name, flags = PARTITION.unpack(row)
        if magic != b"\xaa\x50" or size == 0 or start + size > flash_size:
            raise ValueError(f"Invalid partition entry at table offset {pos:#x}")
        ranges.append((start, start + size))
        if raw_name.rstrip(b"\0") != b"p4logs":
            continue
        if target is not None or (kind, subtype) != (1, 0x40) or flags & 1:
            raise ValueError("Expected one unencrypted data/0x40 partition named p4logs")
        if start < TABLE_OFFSET + SECTOR_SIZE or (start % SECTOR_SIZE or size % SECTOR_SIZE):
            raise ValueError("Invalid p4logs sector range")
        target = start, size
    if not target:
        raise ValueError("No p4logs partition in the on-board table")
    ranges.sort()
    if any(end > following for (_, end), (following, _) in zip(ranges, ranges[1:])):
        raise ValueError("Overlapping partitions in the on-board table")
    return target


def read_board(port, baud):
    try:
        import esptool
        from esptool import cmds
        from esptool.util import flash_size_bytes
    except ImportError as error:
        raise ValueError("Use the ESP-IDF Python environment with esptool installed") from error

    # Both reads share one stub session, so the running firmware cannot rotate
    # the log while we read it. esptool progress belongs on stderr.
    with redirect_stdout(sys.stderr), esptool.detect_chip(port=port) as rom:
        esp = rom
        commands_v5 = hasattr(cmds, "run_stub")
        try:
            if rom.CHIP_NAME != "ESP32-P4":
                raise ValueError(f"Expected ESP32-P4, found {rom.CHIP_NAME}")
            esp = cmds.run_stub(rom) if commands_v5 else rom.run_stub()
            if baud != 115200:
                esp.change_baud(baud)
            # The esptool 4.x RAM stub attaches flash when it starts.
            if commands_v5:
                cmds.attach_flash(esp)
            size_label = cmds.detect_flash_size(esp)
            if not size_label:
                raise ValueError("Could not determine installed flash size")
            flash_size = flash_size_bytes(size_label)
            if not commands_v5:
                esp.flash_set_parameters(flash_size)

            def read_flash(address, size):
                if commands_v5:
                    return cmds.read_flash(esp, address, size, no_progress=True)
                return esp.read_flash(address, size)

            table = read_flash(TABLE_OFFSET, SECTOR_SIZE)
            start, size = find_log_partition(table, flash_size)
            data = read_flash(start, size)
            if len(data) != size:
                raise ValueError("Incomplete p4logs partition read")
            return data
        finally:
            if commands_v5:
                cmds.reset_chip(esp, "hard-reset")
            else:
                esp.hard_reset()


@dataclass
class Decoded:
    records: list
    issues: Counter


def decode(data):
    """Recover committed payloads in append order, across power cycles and wrap."""
    issues = Counter()
    sectors = []
    if not data:
        raise ValueError("Empty partition image")
    if len(data) % SECTOR_SIZE:
        issues["partial sector"] += 1
    for start in range(0, len(data), SECTOR_SIZE):
        sector = data[start:start + SECTOR_SIZE]
        if sector == b"\xff" * len(sector):
            continue
        if len(sector) < SECTOR.size:
            issues["invalid sector header"] += 1
            continue
        magic, version, header_size, sequence, crc = SECTOR.unpack_from(sector)
        if (magic, version, header_size) != (b"P4LG", 1, SECTOR.size) or zlib.crc32(sector[:12]) != crc:
            issues["invalid sector header"] += 1
            continue
        records = []
        for pos in range(SECTOR.size, len(sector), SLOT_SIZE):
            slot = sector[pos:pos + SLOT_SIZE]
            if slot == b"\xff" * len(slot):
                continue
            if len(slot) >= RECORD.size:
                tag, length, reserved, crc, tail = RECORD.unpack_from(slot)
                payload = slot[RECORD.size:RECORD.size + length]
                if (tag == b"P4LR" and 1 <= length <= MAX_PAYLOAD and len(payload) == length
                        and reserved == tail == 0 and zlib.crc32(slot[:8] + payload) == crc):
                    records.append(payload)
                    continue
            issues["incomplete or damaged slot"] += 1
        sectors.append((sequence, records))

    if not sectors:
        if issues["invalid sector header"]:
            raise ValueError("No valid P4LG v1 sector header in partition image")
        return Decoded([], issues)
    sectors.sort(key=lambda item: item[0])
    # Only a ringful of sector generations is retained. The unused gap in
    # the 32-bit sequence space separates the newest sector from the oldest.
    oldest = max(range(len(sectors)),
                 key=lambda i: (sectors[i][0] - sectors[i - 1][0]) & GEN_MASK)
    ordered = sectors[oldest:] + sectors[:oldest]
    return Decoded([record for _, rows in ordered for record in rows], issues)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    source = parser.add_mutually_exclusive_group(required=True)
    source.add_argument("--port", help="download port, e.g. COM28 (resets board)")
    source.add_argument("--input", type=Path, help="offline raw p4logs partition")
    parser.add_argument("--baud", type=int, default=460800, help="USB read speed (default 460800)")
    parser.add_argument("--save-raw", type=Path, help="also save the USB partition snapshot")
    parser.add_argument("--output", type=Path, help="UTF-8 log file (default stdout)")
    args = parser.parse_args()
    if args.save_raw and not args.port:
        parser.error("--save-raw requires --port")
    if args.baud <= 0:
        parser.error("--baud must be positive")
    paths = [p.resolve() for p in (args.input, args.output, args.save_raw) if p]
    if len(set(paths)) != len(paths):
        parser.error("input, raw snapshot and text output must use different files")

    try:
        data = read_board(args.port, args.baud) if args.port else args.input.read_bytes()
        if args.save_raw:
            args.save_raw.write_bytes(data)
        result = decode(data)
        text = "".join(row.decode("utf-8", errors="replace").rstrip("\r\n") + "\n"
                       for row in result.records)
        if args.output:
            args.output.write_bytes(text.encode("utf-8"))
        else:
            sys.stdout.reconfigure(encoding="utf-8")
            sys.stdout.write(text)
        print(f"Exported {len(result.records)} records.", file=sys.stderr)
        for issue, count in result.issues.items():
            print(f"{issue}: {count}", file=sys.stderr)
    except (OSError, ValueError, RuntimeError) as error:
        print(f"Export failed: {error}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
