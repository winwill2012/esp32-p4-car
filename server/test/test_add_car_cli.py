"""Read-only planning and private exports against isolated, synthetic deployments."""
import json
from pathlib import Path
import shutil
import stat
import subprocess
import sys
import tempfile
import unittest


SERVER = Path(__file__).resolve().parents[1]
DEFAULT = ("default", "小车 1")
EXTRA = dict(id="car-2", name="越野车", key="c" * 64)
SETTINGS = (f"PUBLIC_IP=8.8.8.8\nTURN_LOCAL_IP=10.0.0.5\nDEVICE_KEY={'a' * 64}\n"
            f"TURN_SECRET={'b' * 64}\nDEEPSEEK_API_KEY=synthetic-test-secret\n")


@unittest.skipUnless(sys.platform.startswith("linux") and shutil.which("bash"), "Linux Bash required")
class AddCarCliTests(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        for name in ("add-car.sh", "add_car.py"):
            shutil.copyfile(SERVER / name, self.root / name)
        docker = self.root / "docker"
        # --list may query the running service. Simulate it being unavailable.
        docker.write_text("""#!/bin/sh
if [ "$1 $2 $3 $4 $5" = "compose exec -T signaling node" ]; then
    touch probe-called
else
    touch docker-called
fi
exit 99
""")
        docker.chmod(0o700)
        self.settings = self.root / ".env"
        self.settings.write_text(SETTINGS)
        self.settings.chmod(0o600)

    def set_cars(self, cars):
        raw = json.dumps(cars, ensure_ascii=False) if not isinstance(cars, str) else cars
        self.settings.write_text(SETTINGS + f"P4_CARS='{raw}'\n", encoding="utf-8")

    def cli(self, *args, error=False):
        before = self.settings.read_bytes(), self.settings.stat().st_mtime_ns
        result = subprocess.run(
            ["bash", "add-car.sh", *args, "--json"], cwd=self.root, capture_output=True,
            encoding="utf-8", timeout=10, stdin=subprocess.DEVNULL,
            env={"PATH": f"{self.root}:/usr/bin:/bin", "HOME": str(self.root), "LC_ALL": "C.UTF-8"})
        self.assertFalse((self.root / "docker-called").exists())
        if "--list" not in args:
            self.assertFalse((self.root / "probe-called").exists())
        self.assertEqual((self.settings.read_bytes(), self.settings.stat().st_mtime_ns), before)
        self.assertNotRegex(result.stdout + result.stderr, r"(?i)[0-9a-f]{64}|synthetic-test-secret|traceback")
        self.assertEqual(result.returncode != 0, error, result.stdout + result.stderr)
        report = json.loads(result.stdout)
        self.assertEqual(report["status"], "error" if error else "ok", report)
        if "--export" not in args or error:
            self.assertFalse(list(self.root.rglob("config.local.h")))
        if not error:
            for car in report["cars"]:
                self.assertNotIn("key", car)
            return report["cars"]

    def check_cars(self, expected, *args):
        self.assertEqual([(c["id"], c["name"]) for c in self.cli(*args)], expected)

    def test_list_default_and_extra(self):
        self.check_cars([DEFAULT], "--list")
        self.set_cars([EXTRA])
        self.check_cars([DEFAULT, ("car-2", "越野车")], "--list")

    def test_export_existing_only(self):
        self.set_cars([EXTRA])
        car, = self.cli("--export", "car-2")
        self.assertEqual(car["id"], "car-2")
        self.assertEqual(car["config"], "setup-output/cars/car-2/config.local.h")
        header = self.root / car["config"]
        self.assertEqual(stat.S_IMODE(header.stat().st_mode), 0o600)
        for folder in tuple(header.parents)[:3]:
            self.assertEqual(stat.S_IMODE(folder.stat().st_mode), 0o700)
        self.assertIn('#define INTERCOM_HOST "8.8.8.8"', header.read_text())
        self.assertIn(f'#define DEVICE_KEY "{EXTRA["key"]}"', header.read_text())
        self.assertNotIn("a" * 64, header.read_text())

    def test_export_default(self):
        car, = self.cli("--export", "default")
        self.assertEqual(car["config"], "setup-output/cars/default/config.local.h")
        self.assertIn('#define DEVICE_KEY "' + "a" * 64 + '"', (self.root / car["config"]).read_text())

    def test_export_refuses_redirected_folder(self):
        other = self.root / "other"
        other.mkdir()
        (self.root / "setup-output").symlink_to(other, target_is_directory=True)
        self.cli("--export", "default", error=True)
        self.assertEqual(list(other.iterdir()), [])

    def test_preview_batch(self):
        self.check_cars([("car-2", "小车 2"), ("car-3", "小车 3")], "--dry-run", "--count", "2")
        self.set_cars([EXTRA])
        self.check_cars([("car-3", "红车"), ("car-4", "蓝车")],
                        "--dry-run", "--name", "红车", "--name", "蓝车")

    def test_preview_exact_limits(self):
        name = "🚗" * 12  # 24 UTF-16 code units in the signaling service.
        car_id = "a" * 32
        self.check_cars([(car_id, name)], "--dry-run", "--id", car_id, "--name", name)

    def test_reject_bad_requests(self):
        self.set_cars([EXTRA])
        for args in (("--id", "default"), ("--id", "car-2"), ("--id", "../escape"),
                     ("--id", "UPPER"), ("--id", "a" * 33), ("--name", " "),
                     ("--name", "🚗" * 12 + "x"), ("--name", "越野车"), ("--name", "小车 1"),
                     ("--name", "重复", "--name", "重复"), ("--count", "0"),
                     ("--id", "one", "--name", "A", "--name", "B")):
            with self.subTest(args=args):
                self.cli("--dry-run", *args, error=True)
        for target in ("unknown", "../escape"):
            with self.subTest(target=target):
                self.cli("--export", target, error=True)

    def test_invalid_invocations_do_not_register_a_car(self):
        for args in ((), ("--count", "abc"), ("--name", "test", "--count", "3"),
                     ("--list", "--name", "test"), ("--wrong-option", "synthetic-test-secret")):
            with self.subTest(args=args):
                self.cli(*args, error=True)

    def test_reject_invalid_existing_settings(self):
        cases = {
            "invalid json": "[",
            "not an array": {},
            "default id": [dict(EXTRA, id="default")],
            "default key": [dict(EXTRA, key="a" * 64)],
            "invalid key": [dict(EXTRA, key="not-a-key")],
            "long name": [dict(EXTRA, name="🚗" * 13)],
            "duplicate id": [EXTRA, dict(EXTRA, key="d" * 64, name="A")],
            "duplicate key": [EXTRA, dict(EXTRA, id="car-3", name="B")],
        }
        for case, cars in cases.items():
            with self.subTest(case=case):
                self.set_cars(cars)
                self.cli("--dry-run", error=True)
