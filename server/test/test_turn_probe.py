import base64
import hashlib
import hmac
from pathlib import Path
import socket
import struct
import sys
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from turn_probe import stun_binding, turn_allocate


HOST = "192.0.2.10"
SECRET = "test-only"
COOKIE = 0x2112A442
TX = b"t" * 12
USER = b"160:p4-check-747474747474"
PASSWORD = base64.b64encode(hmac.digest(SECRET.encode(), USER, "sha1"))
KEY = hashlib.md5(USER + b":demo:" + PASSWORD).digest()
CHALLENGE = bytes.fromhex("0009000400000401 0014000464656d6f 0015000361626300")
ADDRESS = struct.pack("!HHI", 1, 49197 ^ 0x2112, 0xC000020A ^ COOKIE)
RELAY = bytes.fromhex("00160008") + ADDRESS
LIFETIME_ZERO = bytes.fromhex("000d000400000000")


def reply(kind, attrs, key=None, tx=TX):
    header = struct.pack("!HHI12s", kind, len(attrs) + (24 if key else 0), COOKIE, tx)
    if not key:
        return header + attrs
    mac = hmac.digest(key, header + attrs, "sha1")
    # Extra trailing attribute must not be hashed or used for authenticated data.
    packet = header + attrs + bytes.fromhex("00080014") + mac + bytes.fromhex("80220000")
    return packet[:2] + struct.pack("!H", len(packet) - 20) + packet[4:]


class TestTurnProbe(unittest.TestCase):
    def setUp(self):
        def patched(name, **kwargs):
            p = patch("turn_probe." + name, **kwargs)
            self.addCleanup(p.stop)
            return p.start()

        patched("time.time", return_value=100)
        patched("os.urandom", side_effect=lambda n: b"t" * n)
        self.sock = patched("socket.socket").return_value.__enter__.return_value
        self.challenge = reply(0x113, CHALLENGE)
        self.allocation = reply(0x103, RELAY, KEY)
        self.release = reply(0x104, LIFETIME_ZERO, KEY)

    def test_stun_binding(self):
        self.sock.recv.return_value = reply(0x101, bytes.fromhex("00200008") + ADDRESS)
        self.assertTrue(stun_binding(HOST))
        self.sock.connect.assert_called_once_with((HOST, 3478))
        self.sock.send.assert_called_once_with(struct.pack("!HHI12s", 1, 0, COOKIE, TX))

    def test_bad_binding(self):
        for packet in (b"bad", reply(0x101, b""), reply(0x101, RELAY, tx=b"x" * 12),
                       reply(0x101, bytes.fromhex("00200008"))):
            with self.subTest(packet=packet), self.assertRaises(ValueError):
                self.sock.recv.return_value = packet
                stun_binding(HOST)

    def test_authenticated_allocation_and_release(self):
        self.sock.recv.side_effect = [self.challenge, self.allocation, self.release]
        self.assertEqual(turn_allocate(HOST, SECRET), (HOST, 49197))
        self.assertEqual(self.sock.send.call_count, 3)
        for call, method in zip(self.sock.send.call_args_list[1:], (3, 4)):
            raw = call.args[0]
            self.assertEqual(raw[:4], struct.pack("!HH", method, len(raw) - 20))
            self.assertIn(USER, raw)
            self.assertIn(CHALLENGE[8:], raw)
            self.assertNotIn(SECRET.encode(), raw)
            self.assertEqual(hmac.digest(KEY, raw[:-24], "sha1"), raw[-20:])
        self.assertIn(LIFETIME_ZERO, self.sock.send.call_args.args[0])

    def test_rejection_does_not_release(self):
        self.sock.recv.side_effect = [self.challenge, reply(0x113, CHALLENGE)]
        with self.assertRaises(ValueError):
            turn_allocate(HOST, SECRET)
        self.assertEqual(self.sock.send.call_count, 2)

    def test_bad_or_lost_allocation_still_releases(self):
        for result in (reply(0x103, RELAY), reply(0x103, RELAY, b"wrong"),
                       reply(0x103, b"", KEY), socket.timeout()):
            self.sock.recv.side_effect = [self.challenge, result, self.release]
            with self.assertRaises((ValueError, OSError)):
                turn_allocate(HOST, SECRET)
            self.assertIn(LIFETIME_ZERO, self.sock.send.call_args.args[0])

    def test_unconfirmed_release_fails(self):
        for result in (reply(0x104, LIFETIME_ZERO[:-1] + b"\x01", KEY), socket.timeout()):
            self.sock.recv.side_effect = [self.challenge, self.allocation, result]
            with self.assertRaisesRegex(ValueError, "release unconfirmed"):
                turn_allocate(HOST, SECRET)
