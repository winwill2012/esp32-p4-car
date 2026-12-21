"""Non-interactive checks for a local P4 Compose deployment. No raw command output is reported."""
import argparse
import base64
import datetime
import http.client
import ipaddress
import json
import os
from pathlib import Path
import re
import shutil
import socket
import ssl
import subprocess
import sys
import time

from turn_probe import stun_binding, turn_allocate

SCOPE = "server-local"
LIMITS = ["公网安全组、端口映射和跨网媒体传输", "真机控制、音视频与付费环境探测"]
LOOPBACK = "127.0.0.1"
PORTS = (49180, 49219)
KEY = re.compile(r"[a-f0-9]{64}")
NETWORK_ERRORS = (OSError, ValueError, http.client.HTTPException)


class Report:
    def __init__(self):
        self.items = []
        self.vehicles = None
        self.blocked = False
        self.limits = list(LIMITS)

    def add(self, name, status, message, hint=None):
        item = dict(id=name, status=status, message=message)
        if hint:
            item["hint"] = hint
        self.items.append(item)

    def result(self):
        counts = {s: sum(i["status"] == s for i in self.items) for s in ("pass", "warn", "fail")}
        status = "error" if self.blocked else "fail" if counts["fail"] else "warn" if counts["warn"] else "pass"
        return dict(scope=SCOPE, status=status, counts=counts, vehicles=self.vehicles,
                    checks=self.items, unverified=self.limits,
                    checked_at=datetime.datetime.now(datetime.timezone.utc).isoformat(timespec="seconds"))


def command(*args):
    # Docker output can contain deployment keys, client identities and private logs.
    try:
        proc = subprocess.run(args, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE,
                              stderr=subprocess.PIPE, timeout=8, check=False)
    except (OSError, subprocess.TimeoutExpired):
        return None
    if proc.returncode:
        return None
    data = proc.stdout + (proc.stderr if args[:2] == ("docker", "logs") else b"")
    return data.decode("utf-8", "replace").strip()


def read_env():
    # Only read literal settings written by setup.sh, never source a shell file.
    values = {}
    for line in Path(".env").read_text(encoding="utf-8").splitlines():
        key, sep, value = line.partition("=")
        if sep and key in ("PUBLIC_IP", "TURN_LOCAL_IP", "DEVICE_KEY", "TURN_SECRET", "P4_CARS", "DEEPSEEK_API_KEY"):
            if key in values:
                raise ValueError
            value = value.strip()
            if len(value) >= 2 and value[0] == value[-1] and value[0] in ("'", '"'):
                value = value[1:-1]
            values[key] = value

    public = ipaddress.IPv4Address(values.get("PUBLIC_IP", ""))
    local = ipaddress.IPv4Address(values.get("TURN_LOCAL_IP", ""))
    if not public.is_global or public.is_multicast or local.is_unspecified or local.is_multicast or local.is_loopback:
        raise ValueError
    if not all(KEY.fullmatch(values.get(k, "")) for k in ("DEVICE_KEY", "TURN_SECRET")):
        raise ValueError
    if values["DEVICE_KEY"] == values["TURN_SECRET"]:
        raise ValueError
    return values


def inspect_container(ref):
    data = command("docker", "inspect", "--type", "container", ref)
    return json.loads(data)[0] if data else None


def deployment(report):
    if command("docker", "info", "--format", "{{.ServerVersion}}") is None:
        report.add("docker", "fail", "无法访问 Docker 引擎", "确认已安装、已启动并有权访问本机 Docker。")
        report.blocked = True
        return {}
    report.add("docker", "pass", "Docker 引擎可访问")
    services = command("docker", "compose", "config", "--services")
    ids = command("docker", "compose", "ps", "-a", "-q")
    if not services or ids is None:
        report.add("compose", "fail", "无法解析或查询 Compose 项目", "检查 Compose 插件、项目目录、.env 和覆盖配置。")
        report.blocked = True
        return {}
    report.add("compose", "pass", "Compose 配置可解析，项目可查询")
    containers = {}
    for ref in ids.split():
        item = inspect_container(ref)
        if item:
            name = (item["Config"].get("Labels") or {}).get("com.docker.compose.service")
            if name in ("signaling", "https", "turn"):
                containers[name] = item
    # An existing installation may explicitly disable Compose TURN in an override.
    if "turn" not in services.split() and "turn" not in containers:
        containers["turn"] = inspect_container("p4-webrtc-turn")
    for name in ("signaling", "https", "turn"):
        item = containers.get(name)
        state = item["State"] if item else {}
        health = state.get("Health", {}).get("Status")
        if not state.get("Running") or state.get("Paused") or state.get("Restarting") or health in ("starting", "unhealthy"):
            report.add(name, "fail", name + " 容器缺失、未就绪或不健康", "核对容器状态及该服务的启动日志。")
        else:
            report.add(name, "pass", name + " 运行中，累计重启 %d 次" % item["RestartCount"])
    return containers


def configuration(report, env, containers):
    try:
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as sock:
            sock.bind((env["TURN_LOCAL_IP"], 0))
    except OSError:
        report.add("local_ip", "fail", "TURN 绑定地址当前不可用", "将 TURN_LOCAL_IP 设为服务器实际网卡 IPv4。")
        return False
    report.add("local_ip", "pass", "本机可绑定 TURN 网卡地址")
    if containers.get("signaling"):
        live = dict(e.split("=", 1) for e in containers["signaling"]["Config"]["Env"] if "=" in e)
        match = (live.get("PUBLIC_ORIGIN") == "https://" + env["PUBLIC_IP"]
                 and live.get("TURN_HOST") == env["PUBLIC_IP"]
                 and all(live.get(k) == env[k] for k in ("DEVICE_KEY", "TURN_SECRET"))
                 and json.loads(live.get("P4_CARS") or "[]") == json.loads(env.get("P4_CARS") or "[]"))
        if match:
            report.add("settings", "pass", "信令地址、车辆与密钥配置和 .env 一致")
        else:
            report.add("settings", "fail", "信令容器与 .env 不一致", "核对地址、设备密钥、TURN 密钥和车辆配置是否已生效。")
        if live.get("DEEPSEEK_API_KEY", "") != env.get("DEEPSEEK_API_KEY", ""):
            report.add("environment", "warn", "环境探测密钥配置未同步", "检查信令容器是否应用了最新的可选配置。")
        else:
            report.add("environment", "pass", "可选环境探测密钥" + ("已设置" if live.get("DEEPSEEK_API_KEY") else "未启用"))
    return True


def request(context, ip, path, upgrade=False, target=LOOPBACK):
    # Connect locally without hairpin NAT, but validate the public IP SAN and send the real Host.
    headers = ["GET %s HTTP/1.1" % path, "Host: " + ip]
    if upgrade:
        headers += ["Connection: Upgrade", "Upgrade: websocket", "Sec-WebSocket-Version: 13",
                    "Sec-WebSocket-Key: " + base64.b64encode(os.urandom(16)).decode("ascii")]
    else:
        headers.append("Connection: close")
    with socket.create_connection((target, 443), timeout=3) as tcp:
        with context.wrap_socket(tcp, server_hostname=ip) as tls:
            expiry = ssl.cert_time_to_seconds(tls.getpeercert()["notAfter"])
            tls.sendall(("\r\n".join(headers) + "\r\n\r\n").encode("ascii"))
            with http.client.HTTPResponse(tls) as response:
                response.begin()
                body = response.read(65537) if response.status == 200 else b""
                return expiry, response.status, body


def tcp_check(report, host, port):
    key = "tcp_%d" % port
    try:
        with socket.create_connection((host, port), timeout=2):
            report.add(key, "pass", "TCP %d 可连接" % port)
    except OSError:
        report.add(key, "fail", "TCP %d 连接失败" % port, "检查监听地址、端口占用与防火墙。")


def https_checks(report, ip, target=LOOPBACK):
    ctx = ssl.create_default_context()
    try:
        expiry, status, body = request(ctx, ip, "/healthz", target=target)
    except ssl.SSLCertVerificationError:
        report.add("tls", "fail", "证书验证失败", "检查 IP 证书、信任链、服务器时间和 Caddy 续签记录。")
        return
    except NETWORK_ERRORS:
        report.add("tls", "fail", "HTTPS 443 请求失败", "检查 443 监听、HTTPS 入口和证书签发进度。")
        return
    hours = int((expiry - time.time()) / 3600)
    report.add("tls", "warn" if hours < 24 else "pass", "443 证书可信且匹配公网 IP，剩余约 %d 小时" % hours,
               "确认自动续期正常。" if hours < 24 else None)
    if status == 200 and body.strip() == b"ok":
        report.add("health", "pass", "HTTPS /healthz 返回 ok")
    else:
        report.add("health", "fail", "信令健康接口未返回 ok", "检查 HTTPS 到 signaling:18128 的反向代理。")
    try:
        _, status, body = request(ctx, ip, "/p4-intercom/rtc/cars", target=target)
        cars = json.loads(body)["cars"]
        if (status != 200 or not isinstance(cars, list) or not cars
                or not all(isinstance(c, dict) and isinstance(c.get("online"), bool)
                           and isinstance(c.get("id"), str) and isinstance(c.get("name"), str) for c in cars)
                or not any(c["id"] == "default" for c in cars)):
            raise ValueError
        online = sum(c["online"] for c in cars)
        report.vehicles = dict(online=online, total=len(cars))
        report.add("cars", "pass", "车辆接口正常，%d/%d 辆在线" % (online, len(cars)))
    except NETWORK_ERRORS + (TypeError, KeyError):
        report.add("cars", "fail", "车辆接口请求失败或格式异常", "检查 /p4-intercom/rtc/cars 代理及信令版本。")
    # No bearer token or p4-v1 subprotocol. A real vehicle ID is never selected.
    for role, path in (("app", "browser?car=~probe"), ("device", "device")):
        try:
            _, code, _ = request(ctx, ip, "/p4-intercom/rtc/" + path, upgrade=True, target=target)
            if code != 403:
                raise ValueError
            report.add("wss_" + role, "pass", role + " 信令路由按预期拒绝无凭据升级请求")
        except NETWORK_ERRORS:
            report.add("wss_" + role, "fail", role + " 信令路由响应异常", "核对 WSS 路径、Upgrade 和 Connection 请求头。")


def stun_check(report, host):
    tcp_check(report, host, 3478)
    try:
        stun_binding(host)
        report.add("stun", "pass", "UDP 3478 收到有效 STUN 响应")
    except NETWORK_ERRORS:
        report.add("stun", "fail", "UDP 3478 未收到有效 STUN 响应", "核对 coturn 监听 IP、UDP 端口和服务状态。")
        return False
    return True


def turn_checks(report, env):
    host = env["TURN_LOCAL_IP"]
    if not stun_check(report, host):
        return
    try:
        address, port = turn_allocate(host, env["TURN_SECRET"])
        if address != env["PUBLIC_IP"] or not PORTS[0] <= port <= PORTS[1]:
            report.add("turn_relay", "fail", "TURN 返回了错误的中继地址或端口", "核对 external-ip 和中继端口 49180–49219。")
        else:
            report.add("turn_relay", "pass", "TURN 鉴权成功，公网映射匹配，已分配并释放 UDP %d" % port)
    except NETWORK_ERRORS:
        report.add("turn_relay", "fail", "TURN 临时分配或释放失败", "核对共享密钥、服务时间、中继地址、端口和配额。")


def input_clear():
    # Only describe simple ACCEPT policies. Never infer cloud or Docker forwarding rules.
    rules = command("iptables", "-S", "INPUT")
    if not rules or rules.splitlines()[0] != "-P INPUT ACCEPT":
        return False
    for line in rules.splitlines()[1:]:
        jump = re.fullmatch(r"-A INPUT -j ([\w-]+)", line)
        if not jump:
            return False
        chain = jump[1]
        sub = command("iptables", "-S", chain)
        if not sub or sub.splitlines()[0] != "-N " + chain:
            return False
        for rule in sub.splitlines()[1:]:
            port = re.search(r" --dport (\d+) -j (DROP|REJECT)( |$)", rule)
            if not port or "!" in rule or int(port[1]) in (80, 443, 3478) or PORTS[0] <= int(port[1]) <= PORTS[1]:
                return False
    return True


def diagnostics(report, containers):
    for name, item in containers.items():
        if not item:
            continue
        logs = command("docker", "logs", "--since", "10m", "--tail", "100", item["Id"])
        if logs is None:
            report.add("logs_" + name, "warn", name + " 最近日志不可读", "检查 Docker 日志驱动。")
            continue
        errors = [line for line in logs.splitlines()
                  if re.search(r'\b(fatal|panic|uncaught|eaddrinuse|out of memory|error)\b', line, re.I)]
        if name == "turn" and errors and all("TCP socket error: Connection reset by peer" in e for e in errors):
            report.add("logs_turn", "warn", "TURN 近 10 分钟抽样中有 %d 次对端重置 TCP 连接" % len(errors),
                       "单次重置无法确定来源。若频繁出现且画面中断，请核对客户端网络和 TURN 连接。")
            continue
        report.add("logs_" + name, "warn" if errors else "pass",
                   name + " 近 10 分钟日志抽样命中 %d 行错误关键词" % len(errors),
                   "检查对应服务日志，确认错误是否仍在持续。" if errors else None)
    try:
        disk = shutil.disk_usage(".")
        mem = dict(line.split(":", 1) for line in Path("/proc/meminfo").read_text().splitlines())
        available = int(mem["MemAvailable"].split()[0]) // 1024
        load = os.getloadavg()[0]
        cpus = os.cpu_count() or 1
        low = disk.free < 1024 ** 3 or available < 256 or load > 2 * cpus
        report.add("resources", "warn" if low else "pass",
                   "项目盘剩余 %.1f GiB，可用内存 %d MiB，1 分钟负载 %.2f（%d 核）" %
                   (disk.free / 1024 ** 3, available, load, cpus), "请检查资源占用。" if low else None)
    except (OSError, KeyError, ValueError, AttributeError):
        report.add("resources", "warn", "无法读取主机资源")
    if not input_clear():
        report.limits.append("主机防火墙的完整规则")
        report.add("firewall", "warn", "主机入站策略需要单独核实", "检查 TCP 80/443/3478、UDP 3478 和 49180–49219。")
    else:
        report.add("firewall", "pass", "iptables INPUT 默认允许，未发现阻断项目端口的规则")


def wait_ready(ip, seconds):
    # Poll only the lightweight health endpoint, never allocate repeatedly during startup.
    deadline = time.monotonic() + min(300, seconds)
    ctx = ssl.create_default_context()
    while time.monotonic() < deadline:
        try:
            _, status, body = request(ctx, ip, "/healthz")
            if status == 200 and body.strip() == b"ok":
                return
        except NETWORK_ERRORS:
            pass
        time.sleep(min(4, max(0, deadline - time.monotonic())))


def run(wait=0, expected_ip=None):
    report = Report()
    try:
        env = read_env()
        private = not (Path(".env").stat().st_mode & 0o077)
        report.add("env", "pass" if private else "warn", ".env 地址与密钥格式正确" if private else ".env 权限过宽",
                   None if private else "将 .env 权限收紧为 600。")
    except (OSError, ValueError):
        report.add("env", "fail", ".env 缺失或配置无效", "确认在部署目录执行，检查公网和本机 IPv4、两个独立的 64 位十六进制密钥。")
        return report
    if expected_ip and expected_ip != env["PUBLIC_IP"]:
        report.add("expected_ip", "fail", "外部探测地址与部署地址不一致", "核对目标主机、.env 和公网 IPv4。")
    if wait > 0:
        wait_ready(env["PUBLIC_IP"], wait)
    containers = deployment(report)
    if report.blocked:
        return report
    try:
        local = configuration(report, env, containers)
    except ValueError:
        report.add("settings", "fail", "车辆配置解析失败", "检查 P4_CARS 格式。")
        local = False
    tcp_check(report, LOOPBACK, 80)
    https_checks(report, env["PUBLIC_IP"])
    if local and containers.get("turn"):
        turn_checks(report, env)
    diagnostics(report, containers)
    return report


def main():
    parser = argparse.ArgumentParser(description="P4 云服务器本机自检，无需输入密钥。")
    parser.add_argument("--json", action="store_true", help="仅输出一份脱敏 JSON 报告")
    parser.add_argument("--wait", type=int, default=0, help="启动时允许重试的秒数，最多 300")
    parser.add_argument("--expect-ip", help="核对远程检查的公网地址")
    args = parser.parse_args()
    try:
        result = run(args.wait, args.expect_ip).result()
    except Exception:
        # Never include raw exceptions or values in a report shared with an AI.
        report = Report()
        report.blocked = True
        report.add("checker", "fail", "自检程序无法完成", "核对 Python、Docker 版本及部署文件是否完整。")
        result = report.result()
    if args.json:
        print(json.dumps(result, ensure_ascii=False))
    else:
        symbols = {"pass": "通过", "warn": "提醒", "fail": "失败", "error": "未完成"}
        print("服务器本机自检 · " + symbols[result["status"]])
        for item in result["checks"]:
            print("[%s] %s" % (symbols[item["status"]], item["message"]), item.get("hint", ""))
        print("尚未验证：" + "、".join(result["unverified"]))
    return {"fail": 1, "error": 2}.get(result["status"], 0)


if __name__ == "__main__":
    sys.exit(main())
