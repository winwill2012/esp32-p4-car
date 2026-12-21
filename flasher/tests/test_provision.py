from contextlib import redirect_stderr, redirect_stdout
from io import StringIO
import unittest
from unittest.mock import patch

from provision import make_partition, parse_header, read_partition, validate_config


HOST = "1.1.1.1"
KEY = "aBcD0123" * 8
HEADER = f'#pragma once\n#define INTERCOM_HOST "{HOST}"\n#define DEVICE_KEY "{KEY}"\n'


class ProvisionTests(unittest.TestCase):
    def test_public_ip_and_key(self):
        self.assertEqual(validate_config(HOST, KEY), (HOST, KEY.lower()))
        for host in ("", "https://1.1.1.1", "1.1.1.1:443", "1.1.1.1/", "01.1.1.1",
                     "1.1.1.1 ", "example.org", "::1", "256.1.1.1", "0.0.0.0",
                     "10.0.0.1", "100.64.0.2", "127.0.0.1", "169.254.1.1",
                     "172.16.1.1", "192.168.1.1", "192.0.0.9", "203.0.113.10",
                     "198.18.1.1", "224.0.0.1", "255.255.255.255"):
            with self.subTest(host=host), self.assertRaisesRegex(ValueError, "公网 IPv4"):
                validate_config(host, KEY)
        for key in ("", KEY[:-1], KEY + "1", KEY + "\n", "０" * 64, "g" * 64):
            with self.assertRaisesRegex(ValueError, "64") as error:
                make_partition(HOST, key)
            self.assertNotIn(KEY[:32], str(error.exception))

    def test_header_import(self):
        for text in (HEADER, "\ufeff" + HEADER.replace("\n", "\r\n")):
            self.assertEqual(parse_header(text), (HOST, KEY.lower()))

    def test_reject_incomplete_ambiguous_or_executable_input(self):
        for text in ("", HEADER.split("#define DEVICE_KEY")[0], HEADER * 2,
                     HEADER + '#include "secret"\n', HEADER + "#undef DEVICE_KEY",
                     HEADER.replace(HOST, r"\x31.1.1.1"), HEADER.replace(KEY, "$(echo x)"),
                     "#if 0\n" + HEADER + "#endif"):
            with self.assertRaises(ValueError) as error:
                parse_header(text)
            self.assertNotIn(KEY, str(error.exception))
            self.assertNotIn(HOST, str(error.exception))

    def test_nvs_format_and_silent_round_trip(self):
        for host in (HOST, "123.123.123.123"):
            stream = StringIO()
            with redirect_stdout(stream), redirect_stderr(stream), patch("builtins.open", side_effect=AssertionError):
                image = make_partition(host, KEY)
                self.assertEqual(read_partition(image), (host, KEY.lower()))
            self.assertEqual(stream.getvalue(), "")
            self.assertIsInstance(image, bytes)
            self.assertEqual(len(image), 0x4000)
            self.assertEqual(image[64:68], bytes.fromhex("00 01 01 ff"))
            self.assertEqual(image[72:78], b"p4car\0")
            self.assertEqual(image[88], 1)
            for offset, name, value, span in ((96, b"host", host, 2), (160, b"device_key", KEY.lower(), 4)):
                self.assertEqual(image[offset:offset + 4], bytes([1, 0x21, span, 0xFF]))
                self.assertEqual(image[offset + 8:offset + 9 + len(name)], name + b"\0")
                self.assertEqual(image[offset + 24:offset + 26], (len(value) + 1).to_bytes(2, "little"))
                self.assertEqual(image[offset + 32:offset + 33 + len(value)], value.encode() + b"\0")
            self.assertEqual(image[4096:], b"\xff" * 12288)

    def test_reuse_refuses_blank_partial_or_corrupt_images(self):
        image = make_partition(HOST, KEY)
        for invalid in (b"", bytes(0x4000), b"\xff" * 0x4000, image[:-1], image + b"\0"):
            with self.assertRaises(ValueError):
                read_partition(invalid)
        for position in (0, 28, 32, 72, 96, 124, 128, 135, 168, 192, 256, 4096, -1):
            corrupt = bytearray(image)
            corrupt[position] ^= 1
            with self.subTest(position=position), self.assertRaises(ValueError) as error:
                read_partition(bytes(corrupt))
            self.assertNotIn(KEY.lower()[:32], str(error.exception))
