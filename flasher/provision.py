"""Import server settings and build the P4's dedicated p4config NVS image."""

from io import BytesIO
from ipaddress import IPv4Address, IPv4Network
import re

from esp_idf_nvs_partition_gen.nvs_partition_gen import NVS, Page


PARTITION_SIZE = 0x4000
_DEFINE = re.compile(r'#[ \t]*define[ \t]+(INTERCOM_HOST|DEVICE_KEY)[ \t]+"([^"\\]*)"')
_BAD_HEADER = "请选择服务器生成的 setup-output/config.local.h，需包含唯一的 INTERCOM_HOST 和 DEVICE_KEY。"
_BAD_PARTITION = "未找到完整有效的小车配置，请重新导入配置文件或填写服务器 IP 和设备密钥。"


def validate_config(host: str, key: str) -> tuple[str, str]:
    """Match setup.sh's public IPv4 rules and normalize the device key."""
    try:
        address = IPv4Address(host) if isinstance(host, str) else None
    except ValueError:
        address = None
    if (address is None or not address.is_global or address.is_multicast
            or address in IPv4Network("192.0.0.0/24")):
        raise ValueError("请输入服务器的公网 IPv4 地址，不要包含协议、端口或路径。")
    if not isinstance(key, str) or not re.fullmatch(r"[0-9a-fA-F]{64}", key):
        raise ValueError("设备密钥必须是 64 位十六进制字符（0–9、a–f 或 A–F）。")
    return str(address), key.lower()


def parse_header(text: str) -> tuple[str, str]:
    """Accept only the literal definitions emitted by server/setup.sh."""
    values = {}
    for raw in text.removeprefix("\ufeff").splitlines():
        line = raw.strip(" \t")
        if not line or line == "#pragma once":
            continue
        match = _DEFINE.fullmatch(line)
        if not match or match[1] in values:
            raise ValueError(_BAD_HEADER)
        values[match[1]] = match[2]
    if len(values) != 2:
        raise ValueError(_BAD_HEADER)
    return validate_config(values["INTERCOM_HOST"], values["DEVICE_KEY"])


def make_partition(host: str, key: str) -> bytes:
    """Generate v2 NVS entirely in RAM. NVS adds one reserved page on close."""
    host, key = validate_config(host, key)
    output = BytesIO()
    with NVS(output, PARTITION_SIZE - Page.PAGE_PARAMS["max_size"], Page.VERSION2) as nvs:
        nvs.write_namespace("p4car")
        nvs.write_entry("host", host, "string")
        nvs.write_entry("device_key", key, "string")
    data = output.getvalue()
    if len(data) != PARTITION_SIZE:
        raise ValueError("生成的配置分区大小异常，已停止烧录。")
    return data


def read_partition(data: bytes) -> tuple[str, str]:
    """Only reuse a complete image in our fixed, firmware-read-only layout."""
    if len(data) != PARTITION_SIZE:
        raise ValueError(_BAD_PARTITION)
    # Entries: namespace, host header + 1 slot, device_key header + 3 slots.
    host_pos = Page.FIRST_ENTRY_OFFSET + 2 * Page.SINGLE_ENTRY_SIZE
    key_pos = Page.FIRST_ENTRY_OFFSET + 4 * Page.SINGLE_ENTRY_SIZE
    try:
        host = data[host_pos:host_pos + 16].partition(b"\0")[0].decode("ascii")
        key = data[key_pos:key_pos + 64].decode("ascii")
        expected = make_partition(host, key)
    except ValueError:
        raise ValueError(_BAD_PARTITION) from None
    # Also verify NVS headers, CRCs, bitmap, terminators and unused pages.
    if data != expected:
        raise ValueError(_BAD_PARTITION)
    return host, key
