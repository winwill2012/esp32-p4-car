"""AI runner: check an existing Compose host over SSH, then probe its public IPv4."""
import argparse
import ipaddress
import json
from pathlib import Path
import re
import shlex
import subprocess
import sys

import check


def remote_report(host, directory, docker_config, public_ip):
    if not re.fullmatch(r"(?:[\w.][\w.-]*@)?[\w][\w.-]*", host):
        raise ValueError
    if not directory.startswith("/") or (docker_config and not docker_config.startswith("/")):
        raise ValueError
    # Stream only this repository's two modules. Do not copy .env or install files.
    here = Path(__file__).resolve().parent
    probe = (here / "turn_probe.py").read_bytes()
    source = ("import sys, types\n"
              "if sys.version_info < (3, 8): sys.exit(2)\n"
              "mod = sys.modules['turn_probe'] = types.ModuleType('turn_probe')\n"
              "exec(%r, mod.__dict__)\n" % probe).encode() + (here / "check.py").read_bytes()
    cmd = "cd " + shlex.quote(directory) + " && "
    if docker_config:
        cmd += "DOCKER_CONFIG=" + shlex.quote(docker_config) + " "
    cmd += "python3 -I -B -X utf8 - --json --expect-ip " + shlex.quote(public_ip)
    result = subprocess.run(["ssh", "-T", "-o", "BatchMode=yes", "-o", "StrictHostKeyChecking=yes",
                             "-o", "ConnectTimeout=8", host, cmd], input=source,
                            stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=90)
    if result.returncode not in (0, 1, 2):
        raise ValueError
    data = json.loads(result.stdout)
    if data.get("scope") != "server-local" or not data.get("checks"):
        raise ValueError
    return data


def run(host, directory, public_ip, docker_config=None):
    report = check.Report()
    try:
        remote = remote_report(host, directory, docker_config, public_ip)
        report.items = remote["checks"]
        report.vehicles = remote["vehicles"]
        report.blocked = remote["status"] == "error"
        report.limits = remote["unverified"]
    except (OSError, subprocess.TimeoutExpired, ValueError, KeyError, TypeError, AttributeError):
        report.blocked = True
        report.add("ssh", "fail", "未取得服务器本机报告", "核对 SSH 密钥、已知主机、部署绝对路径和远端 Python 版本。")
        report.limits.append("服务器本机部署状态")

    external = check.Report()
    check.tcp_check(external, public_ip, 80)
    check.https_checks(external, public_ip, target=public_ip)
    check.stun_check(external, public_ip)
    for item in external.items:
        item["id"] = "public_" + item["id"]
        item["message"] = "外部探测 · " + item["message"]
        report.items.append(item)
    final = report.result()
    final["scope"] = "server-and-external"
    final["external_vehicles"] = external.vehicles
    final["unverified"][0] = "完整的云安全组规则、UDP 中继端口范围和跨网媒体传输"
    return final


def main():
    parser = argparse.ArgumentParser(description="在有 SSH 授权的外部电脑自检服务器，输出脱敏 JSON。")
    parser.add_argument("--ssh", required=True, help="已验证的 SSH 主机别名或 user@host")
    parser.add_argument("--dir", required=True, help="目标服务器 Compose 部署绝对路径")
    parser.add_argument("--ip", required=True, type=ipaddress.IPv4Address, help="要验证的服务器公网 IPv4")
    parser.add_argument("--docker-config", help="可选，服务器上已受信任的 Docker CLI 配置目录")
    args = parser.parse_args()
    if not args.ip.is_global or args.ip.is_multicast:
        parser.error("请提供部署使用的公网 IPv4。")
    result = run(args.ssh, args.dir, str(args.ip), args.docker_config)
    print(json.dumps(result, ensure_ascii=False))
    return {"fail": 1, "error": 2}.get(result["status"], 0)


if __name__ == "__main__":
    sys.exit(main())
