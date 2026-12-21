"""Local IPv4 UDP probes for the project's coturn (STUN and TURN REST)."""

import base64
import hashlib
import hmac
import os
import socket
import struct
import time


COOKIE = 0x2112A442
HEADER = struct.Struct("!HHI12s")
BIND, ALLOCATE, REFRESH = 1, 3, 4
USERNAME, INTEGRITY, ERROR, LIFETIME = 0x06, 0x08, 0x09, 0x0D
REALM, NONCE, XOR_RELAYED, TRANSPORT, XOR_MAPPED = 0x14, 0x15, 0x16, 0x19, 0x20


class _Rejected(ValueError):
    """The server explicitly refused the transaction."""


def _attr(kind, value):
    return struct.pack("!HH", kind, len(value)) + value + bytes(-len(value) % 4)


def _exchange(sock, method, body=b"", key=None, challenge=False):
    tx = os.urandom(12)
    size = len(body) + (24 if key else 0)
    packet = HEADER.pack(method, size, COOKIE, tx) + body
    if key:
        packet += _attr(INTEGRITY, hmac.digest(key, packet, "sha1"))
    sock.send(packet)
    reply = sock.recv(4096)
    if len(reply) < HEADER.size:
        raise ValueError("short STUN response")
    kind, size, cookie, echoed = HEADER.unpack_from(reply)
    if (cookie, echoed, size) != (COOKIE, tx, len(reply) - HEADER.size) or size % 4:
        raise ValueError("invalid STUN header")
    if kind != method + (0x110 if challenge else 0x100):
        if kind == method + 0x110:
            raise _Rejected("TURN request rejected")
        raise ValueError("unexpected STUN response")

    attrs = {}
    pos = HEADER.size
    while pos < len(reply):
        tag, length = struct.unpack_from("!HH", reply, pos)
        end = pos + 4 + length
        if end > len(reply):
            raise ValueError("truncated STUN attribute")
        value = reply[pos + 4:end]
        if key and tag == INTEGRITY:
            # RFC 8489 §14.5: exclude trailing attributes such as FINGERPRINT.
            signed = HEADER.pack(kind, end - HEADER.size, COOKIE, tx) + reply[HEADER.size:pos]
            if not hmac.compare_digest(hmac.digest(key, signed, "sha1"), value):
                raise ValueError("invalid TURN response integrity")
            return attrs
        attrs.setdefault(tag, value)
        pos = end + (-length % 4)
    if key:
        raise ValueError("unsigned TURN response")
    return attrs


def _address(value):
    if len(value) != 8 or value[1] != 1:
        raise ValueError("missing STUN IPv4 address")
    port, ip = struct.unpack_from("!HI", value, 2)
    return socket.inet_ntoa(struct.pack("!I", ip ^ COOKIE)), port ^ (COOKIE >> 16)


def stun_binding(host, timeout=2):
    """Verify a Binding success, including the IPv4 XOR-MAPPED-ADDRESS."""
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as sock:
        sock.settimeout(timeout)
        sock.connect((host, 3478))
        _address(_exchange(sock, BIND).get(XOR_MAPPED, b""))
        return True


def turn_allocate(host, secret, timeout=2):
    """Allocate and immediately release one relay. Never contact a peer."""
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as sock:
        sock.settimeout(timeout)
        sock.connect((host, 3478))
        udp = _attr(TRANSPORT, b"\x11\0\0\0")
        challenge = _exchange(sock, ALLOCATE, udp, challenge=True)
        realm, nonce = challenge.get(REALM), challenge.get(NONCE)
        if challenge.get(ERROR, b"")[2:4] != b"\x04\x01" or not realm or not nonce:
            raise ValueError("expected TURN authentication challenge")

        # Match webrtc.mjs TURN REST credentials and coturn's long-term auth.
        user = f"{int(time.time()) + 60}:p4-check-{os.urandom(6).hex()}".encode()
        password = base64.b64encode(hmac.digest(secret.encode(), user, "sha1"))
        key = hashlib.md5(b":".join((user, realm, password))).digest()
        auth = _attr(USERNAME, user) + _attr(REALM, realm) + _attr(NONCE, nonce)
        rejected = False
        try:
            result = _exchange(sock, ALLOCATE, udp + auth, key)
            return _address(result.get(XOR_RELAYED, b""))
        except _Rejected:
            rejected = True
            raise
        finally:
            # Even when the response was lost, the allocation might exist.
            if not rejected:
                try:
                    released = _exchange(sock, REFRESH, _attr(LIFETIME, bytes(4)) + auth, key)
                    if released.get(LIFETIME) != bytes(4):
                        raise ValueError("nonzero or missing TURN lifetime")
                except (OSError, ValueError) as exc:
                    raise ValueError("TURN release unconfirmed") from exc
