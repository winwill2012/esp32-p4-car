"""Provision additional cars in the Linux Compose deployment created by setup.sh."""
import argparse
import datetime
import hashlib
import ipaddress
import json
import os
from pathlib import Path
import re
import secrets
import subprocess
import sys
import tempfile
import time
import unicodedata

ENV = Path(".env")
OUT = Path("setup-output/cars")
ID = re.compile(r"[a-z0-9][a-z0-9_-]{0,31}")
KEY = re.compile(r"[a-f0-9]{64}")
SETTINGS = ("PUBLIC_IP", "DEVICE_KEY", "TURN_SECRET", "P4_CARS")


class Problem(Exception):
    """Only fixed descriptions and backup paths may reach the terminal."""


class Arguments(argparse.ArgumentParser):
    def error(self, message):
        # argparse's default error handler may echo arbitrary arguments.
        raise Problem("参数有误。请用 --help 查看示例，--name、--count、--list 和 --export 不能混用。")


def valid_name(name):
    return (isinstance(name, str) and name.strip() and
            not any(unicodedata.category(c) in ("Cc", "Cs", "Zl", "Zp") for c in name)
            and len(name.strip().encode("utf-16-le")) <= 48)


def read_settings(raw):
    # Accept the single-line format produced by setup.sh. Never execute .env.
    values = {}
    for line in raw.decode("utf-8").splitlines():
        left, sep, value = line.partition("=")
        key = re.sub(r"^export\s+", "", left.strip())
        if key not in SETTINGS:
            continue
        if not sep or key in values or key != left:
            raise Problem(".env 中有重复或非标准配置项，请使用每行一个 KEY=value 的格式。")
        value = value.strip()
        if len(value) >= 2 and value[0] == value[-1] and value[0] in ("'", '"'):
            value = value[1:-1]
        values[key] = value
    try:
        host = ipaddress.IPv4Address(values.get("PUBLIC_IP", ""))
        cars = json.loads(values.get("P4_CARS") or "[]")
    except ValueError:
        raise Problem("请检查 .env 中的 PUBLIC_IP 和 P4_CARS 数组格式。") from None
    if (not host.is_global or host.is_multicast or str(host).startswith("192.0.0.")
            or not all(KEY.fullmatch(values.get(k, "")) for k in ("DEVICE_KEY", "TURN_SECRET"))
            or values["DEVICE_KEY"] == values["TURN_SECRET"] or not isinstance(cars, list)):
        raise Problem("请检查公网 IPv4、设备密钥、TURN 密钥和车辆数组，确保已完成初次部署。")
    default = dict(id="default", name="小车 1", key=values["DEVICE_KEY"])
    ids, keys = {"default"}, {default["key"], values["TURN_SECRET"]}
    for car in cars:
        if (not isinstance(car, dict) or not isinstance(car.get("id"), str)
                or not ID.fullmatch(car["id"]) or car["id"] in ids or not valid_name(car.get("name"))
                or not isinstance(car.get("key"), str) or not KEY.fullmatch(car["key"]) or car["key"] in keys):
            raise Problem("已有车辆的 ID、名称或密钥无效或重复。请先检查 P4_CARS。")
        ids.add(car["id"])
        keys.add(car["key"])
    return values, [default] + cars


def with_cars(raw, cars):
    # Single-quoted dotenv values avoid expansion. Escape apostrophes inside JSON.
    data = json.dumps(cars[1:], ensure_ascii=False, separators=(",", ":"), allow_nan=False)
    data = data.replace("'", r"\u0027").replace("$", r"\u0024")
    line = ("P4_CARS='" + data + "'").encode("utf-8")
    pattern = rb"(?m)^P4_CARS=[^\r\n]*"
    if re.search(pattern, raw):
        return re.sub(pattern, lambda _: line, raw)
    newline = b"\r\n" if b"\r\n" in raw else b"\n"
    return raw + (b"" if raw.endswith(b"\n") else newline) + line + newline


def plan(cars, names, custom_id, count):
    names = names or [None] * count
    if custom_id is not None and (not ID.fullmatch(custom_id) or len(names) != 1):
        raise Problem("自定义 ID 只能用于一辆车。请使用 1–32 位小写字母、数字、下划线或短横线，以字母或数字开头。")
    used = {car["id"] for car in cars}
    taken = {car["name"].strip() for car in cars}
    added = []
    n = 2
    for name in names:
        while f"car-{n}" in used or f"小车 {n}" in taken:
            n += 1
        ident = custom_id or f"car-{n}"
        if ident in used:
            raise Problem("该车辆 ID 已存在。如果要重新获取烧录配置，请使用 --export 车辆ID。")
        if name is None:
            name = f"小车 {n}"
        if not valid_name(name):
            raise Problem("车辆名称不能为空、含控制字符或超过 24 个 UTF-16 单元。")
        name = name.strip()
        if name in taken:
            raise Problem("车辆名称重复。请用 --list 核对，或使用 --export 车辆ID 重新导出。")
        used.add(ident)
        taken.add(name)
        added.append(dict(id=ident, name=name))
        n += 1
    return added


def header(host, car):
    return ('#pragma once\n#define INTERCOM_HOST "%s"\n#define DEVICE_KEY "%s"\n'
            % (host, car["key"])).encode("ascii")


def config_file(car):
    return OUT / car["id"] / "config.local.h"


def secure_folder(folder):
    for directory in (OUT.parent, OUT, folder):
        if directory.is_symlink():
            raise Problem("配置目录不能使用符号链接。")
        directory.mkdir(exist_ok=True, mode=0o700)
        directory.chmod(0o700)


def atomic(path, data, replace=False):
    fd, temp = tempfile.mkstemp(dir=path.parent, prefix=path.name + ".")
    try:
        with os.fdopen(fd, "wb") as file:
            file.write(data)
            file.flush()
            os.fsync(file.fileno())
        if replace:
            os.replace(temp, path)
        else:
            os.link(temp, path)  # Publish without overwriting a concurrent export.
    finally:
        Path(temp).unlink(missing_ok=True)


def compose(*args, timeout=10):
    # Config resolution and Node errors can contain credentials. Never echo them.
    try:
        proc = subprocess.run(["docker", "compose", *args], stdin=subprocess.DEVNULL,
                              stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, timeout=timeout)
    except (OSError, subprocess.TimeoutExpired):
        return None
    return proc.stdout if proc.returncode == 0 else None


# Probe the actual container and the native API. Do not open a viewer/device socket.
PROBE = r"""
(async () => {
  const get = async path => {
    const r = await fetch("http://127.0.0.1:18128" + path, {signal: AbortSignal.timeout(2500)});
    if (!r.ok) throw Error();
    return r;
  };
  if ((await (await get("/healthz")).text()).trim() !== "ok") throw Error();
  const {cars} = await (await get("/p4-intercom/rtc/cars")).json();
  const env = process.env;
  const keys = [env.DEVICE_KEY, ...JSON.parse(env.P4_CARS || "[]").map(c => c.key)];
  const digest = require("node:crypto").createHash("sha256").update(keys.join(":")).digest("hex");
  process.stdout.write(JSON.stringify({cars, digest, origin: env.PUBLIC_ORIGIN}));
})().catch(() => { process.exitCode = 1; });
"""


def probe(host, cars):
    raw = compose("exec", "-T", "signaling", "node", "-e", PROBE)
    try:
        result = json.loads(raw or b"{}")
        expected = hashlib.sha256(":".join(c["key"] for c in cars).encode("ascii")).hexdigest()
        live = result["cars"]
        if (result["digest"] != expected or result["origin"] != "https://" + host
                or len(live) != len(cars) or any(
                    a["id"] != b["id"] or a["name"] != b["name"].strip() or type(a["online"]) is not bool
                    for a, b in zip(live, cars))):
            return None
        return {c["id"]: c["online"] for c in live}
    except (ValueError, TypeError, KeyError):
        return None


def restart_and_verify(host, cars):
    if compose("up", "-d", "--no-deps", "--no-build", "signaling", timeout=90) is None:
        return None
    deadline = time.monotonic() + 30
    while True:
        online = probe(host, cars)
        if online is not None or time.monotonic() >= deadline:
            return online
        time.sleep(1)


def apply(raw, values, cars, added):
    host = values["PUBLIC_IP"]
    if probe(host, cars) is None:
        raise Problem("信令服务未就绪，或运行配置与 .env 不一致。请检查 Docker Compose 和部署目录。未改动配置。")
    for car in added:
        secure_folder(config_file(car).parent)
        if os.path.lexists(config_file(car)):
            raise Problem("新车的配置路径已有文件，请核对原文件或改用另一个 ID。")
        car["key"] = secrets.token_hex(32)
    updated = cars + added
    candidate = with_cars(raw, updated)
    if read_settings(candidate)[1] != updated:
        raise Problem("新配置回读不一致，已停止。")
    if ENV.read_bytes() != raw:
        raise Problem("操作期间配置已发生变化，请重新检查。")
    backup = Path(".env.before-add-" + datetime.datetime.now().strftime("%Y%m%d-%H%M%S-") + secrets.token_hex(4))
    atomic(backup, raw)
    created = []
    started = False
    try:
        atomic(ENV, candidate, replace=True)
        resolved = compose("config", "--format", "json")
        service = json.loads(resolved or b"{}")["services"]["signaling"]["environment"]
        if (json.loads(service["P4_CARS"]) != updated[1:] or service["DEVICE_KEY"] != values["DEVICE_KEY"]
                or service["TURN_SECRET"] != values["TURN_SECRET"] or service["PUBLIC_ORIGIN"] != "https://" + host):
            raise Problem("Compose 解析结果与配置不一致，请核对环境变量覆盖和服务版本。")
        started = True
        online = restart_and_verify(host, updated)
        if online is None:
            raise Problem("应用后信令服务或车辆列表校验失败。")
        for car in added:
            path = config_file(car)
            atomic(path, header(host, car))
            created.append(path)
        return online, str(backup)
    except (Exception, KeyboardInterrupt) as error:
        cause = str(error) if isinstance(error, Problem) else "无法应用 Compose 配置或导出文件。"
        for path in created:
            try:
                path.unlink(missing_ok=True)
            except OSError:
                cause += " 部分未生效的导出文件清理失败，请勿使用。"
        try:
            if ENV.read_bytes() != candidate:
                raise Problem("配置已被其他进程修改。")
            atomic(ENV, raw, replace=True)
            if started and restart_and_verify(host, cars) is None:
                raise Problem("恢复后的信令服务尚未就绪。")
        except (Exception, KeyboardInterrupt):
            raise Problem(f"{cause} 自动恢复未确认，请检查信令服务及备份 {backup}。") from None
        raise Problem(cause + " 已恢复原配置。") from None


def execute(args):
    if ENV.is_symlink() or not ENV.is_file():
        raise Problem("请在已部署的服务器目录运行，确认 .env 存在且不是符号链接。")
    raw = ENV.read_bytes()
    settings, cars = read_settings(raw)
    host = settings["PUBLIC_IP"]
    result = {"status": "ok", "cars": []}
    online = None
    if args.list:
        action, selected = "list", cars
        online = probe(host, cars)
    elif args.export is not None:
        action = "export"
        selected = [c for c in cars if c["id"] == args.export]
        if not selected:
            raise Problem("找不到该车辆 ID，请用 --list 查看已登记的车辆。")
        car = selected[0]
        path = config_file(car)
        secure_folder(path.parent)
        data = header(host, car)
        if path.is_symlink() or (path.exists() and path.read_bytes() != data):
            raise Problem("导出位置已有不同的文件，请先备份并移走原文件。")
        if not path.exists():
            atomic(path, data)
        path.chmod(0o600)
    else:
        if not 1 <= args.count <= 100 or len(args.name) > 100:
            raise Problem("每次可新增 1–100 辆小车。")
        selected = plan(cars, args.name, args.id, args.count)
        action = "dry-run" if args.dry_run else "add"
        if not args.dry_run:
            online, result["backup"] = apply(raw, settings, cars, selected)
    result["action"] = action
    for car in selected:
        row = {"id": car["id"], "name": car["name"].strip()}
        if online is not None:
            row["online"] = online[car["id"]]
        if action in ("add", "export"):
            row["config"] = str(config_file(car))
        result["cars"].append(row)
    return result


def main():
    import fcntl
    os.umask(0o077)
    parser = Arguments(prog="bash add-car.sh", allow_abbrev=False,
                       description="登记小车并导出烧录配置。应用变更会短暂中断所有小车的通讯，请先停车。",
                       epilog='例如 bash add-car.sh --name "越野车" --id rover')
    action = parser.add_mutually_exclusive_group()
    action.add_argument("--name", action="append", default=[], help="车辆名称，可重复传入以批量新增")
    action.add_argument("--count", type=int, help="自动编号新增的数量")
    action.add_argument("--list", action="store_true", help="列出车辆及可用的在线状态")
    action.add_argument("--export", metavar="ID", help="按 ID 导出已有车辆的烧录配置")
    parser.add_argument("--id", help="指定单辆新车的 ID")
    parser.add_argument("--dry-run", action="store_true", help="仅预览新增方案，不生成密钥或修改服务")
    parser.add_argument("--json", action="store_true", help="输出供 AI 处理的脱敏 JSON")
    try:
        args = parser.parse_args()
        if (args.list or args.export is not None) and (args.id is not None or args.dry_run):
            raise Problem("--id 和 --dry-run 仅适用于新增操作。")
        if not (args.name or args.count is not None or args.id is not None
                or args.list or args.export is not None or args.dry_run):
            if args.json or not sys.stdin.isatty():
                raise Problem("请用 --name 指定名称，或用 --count 指定数量。")
            name = input("应用时会短暂中断通讯，请先停车。输入小车名称（留空自动编号）后按回车新增：").strip()
            args.name = [name] if name else []
        if args.count is None:
            args.count = 1
        if (args.list or args.dry_run) and not Path(".setup.lock").exists():
            result = execute(args)
        else:
            with open(".setup.lock", "a") as lock:
                fcntl.flock(lock, fcntl.LOCK_EX)
                result = execute(args)
    except Problem as error:
        result = {"status": "error", "message": str(error)}
    except (OSError, ValueError, EOFError):
        result = {"status": "error", "message": "无法读取或写入部署文件，请检查目录权限、磁盘空间和 UTF-8 编码。"}
    if "--json" in sys.argv:
        print(json.dumps(result, ensure_ascii=False))
    elif result["status"] == "error":
        print(result["message"], file=sys.stderr)
    else:
        labels = {"list": "已登记车辆", "dry-run": "预览新增（不会写入）", "export": "已导出配置",
                  "add": "新增成功，信令服务已核对全部车辆和设备密钥"}
        print(labels[result["action"]])
        for row in result["cars"]:
            state = ("在线" if row["online"] else "离线") if "online" in row else ""
            print(row["id"], row["name"], state, row.get("config", ""))
        if result["action"] == "list" and "online" not in result["cars"][0]:
            print("未确认信令服务的实时状态，仅列出 .env 中登记的车辆。")
        if "backup" in result:
            print("原配置备份", result["backup"])
    return 0 if result["status"] == "ok" else 1


if __name__ == "__main__":
    sys.exit(main())
