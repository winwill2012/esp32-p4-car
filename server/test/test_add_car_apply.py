"""Exercise provisioning transactions with a synthetic Compose project."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import shutil
import stat
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import add_car as tool


SERVER = Path(__file__).resolve().parents[1]


class TransactionTests(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.addCleanup(os.chdir, os.getcwd())
        os.chdir(tmp.name)
        first = dict(id="car-2", name="原有车", key="c" * 64)
        self.original = ("# keep this comment\r\nPUBLIC_IP=8.8.8.8\r\nDEVICE_KEY=" + "a" * 64 +
                         "\r\nTURN_SECRET=" + "b" * 64 + "\r\nTURN_LOCAL_IP=10.0.0.2\r\n"
                         "P4_CARS='" + json.dumps([first]) + "'\r\n"
                         "CUSTOM_SETTING=keep\r\nDEEPSEEK_API_KEY=keep-secret").encode()
        tool.ENV.write_bytes(self.original)
        self.old_env, self.original_cars = tool.read_settings(self.original)
        self.live = self.original_cars
        self.up = 0
        self.fault = None
        mock = patch.object(tool, "compose", side_effect=self.docker)
        mock.start()
        self.addCleanup(mock.stop)

    def docker(self, *args, **kw):
        env, cars = tool.read_settings(tool.ENV.read_bytes())
        if args == ("config", "--format", "json"):
            env["PUBLIC_ORIGIN"] = "https://" + env["PUBLIC_IP"]
            if self.fault == "override":
                env["P4_CARS"] = "[]"
            return json.dumps({"services": {"signaling": {"environment": env}}}).encode()
        if args == ("up", "-d", "--no-deps", "--no-build", "signaling"):
            self.up += 1
            self.live = cars
            if self.fault == "both" or (self.fault == "start" and self.up == 1):
                return None
            return b""
        self.assertEqual(args, ("exec", "-T", "signaling", "node", "-e", tool.PROBE))
        digest = hashlib.sha256(":".join(c["key"] for c in self.live).encode()).hexdigest()
        live = [dict(id=c["id"], name=c["name"], online=(c["id"] == "default")) for c in self.live]
        if self.fault == "bad_keys" and self.up == 1:
            digest = "wrong"
        if self.fault == "stale" and self.up == 1:
            live.pop()
        return json.dumps({"cars": live, "digest": digest, "origin": "https://8.8.8.8"}).encode()

    def add(self, *names):
        return tool.execute(argparse.Namespace(list=False, export=None, count=1, name=names,
                                               id=None, dry_run=False))

    def test_batch_keeps_existing_cars_and_exports_independent_headers(self):
        result = self.add("登山车", "O'Brien $HOME")
        self.assertEqual(self.up, 1)
        self.assertEqual(len(self.live), 4)
        self.assertEqual(self.live[:2], self.original_cars)
        self.assertEqual(self.live[3]["name"], "O'Brien $HOME")
        self.assertEqual(len({c["key"] for c in self.live}), 4)
        self.assertEqual([c["id"] for c in result["cars"]], ["car-3", "car-4"])
        self.assertEqual(Path(result["backup"]).read_bytes(), self.original)
        self.assertEqual(tool.ENV.read_bytes().split(b"P4_CARS=")[0], self.original.split(b"P4_CARS=")[0])
        self.assertTrue(tool.ENV.read_bytes().endswith(b"\r\nCUSTOM_SETTING=keep\r\nDEEPSEEK_API_KEY=keep-secret"))
        if sys.platform == "linux":
            for path in (Path(result["backup"]), tool.ENV):
                self.assertEqual(stat.S_IMODE(path.stat().st_mode), 0o600)
        for car, row in zip(self.live[2:], result["cars"]):
            text = Path(row["config"]).read_text()
            self.assertEqual(text, '#pragma once\n#define INTERCOM_HOST "8.8.8.8"\n'
                             f'#define DEVICE_KEY "{car["key"]}"\n')
            self.assertNotIn(car["key"], str(result))
        self.assertNotIn("keep-secret", str(result))
        with self.assertRaises(tool.Problem):
            self.add("登山车")
        self.assertEqual(self.up, 1)

    def test_first_add_without_cars_entry(self):
        raw = self.original.split(b"P4_CARS=")[0].rstrip()
        tool.ENV.write_bytes(raw)
        self.live = tool.read_settings(raw)[1]
        result = self.add("新车")
        self.assertEqual(result["cars"][0]["id"], "car-2")
        self.assertTrue(tool.ENV.read_bytes().startswith(raw + b"\r\nP4_CARS='["))

    @unittest.skipUnless(shutil.which("node") and (SERVER / "node_modules/ws").exists(),
                         "Node.js and the server dependencies required")
    def test_probe_against_local_signaling_service(self):
        self.add("测试车")
        env, cars = tool.read_settings(tool.ENV.read_bytes())
        # Run the real service on a random loopback port. Never contact a deployed car.
        fixture = """
const { Server } = require("node:http");
const listen = Server.prototype.listen;
Server.prototype.listen = function () {
  return listen.call(this, 0, "127.0.0.1", async () => {
    const get = globalThis.fetch;
    globalThis.fetch = (url, opts) => get(url.replace(":18128", ":" + this.address().port), opts);
    await """ + tool.PROBE + """
    this.close();
    this.closeAllConnections();
  });
};
import(process.argv[1]);
"""
        child_env = dict(os.environ, **env, PUBLIC_ORIGIN="https://" + env["PUBLIC_IP"],
                         TURN_HOST=env["PUBLIC_IP"])
        result = subprocess.run(["node", "-e", fixture, (SERVER / "webrtc.mjs").as_uri()],
                                env=child_env, capture_output=True, timeout=10)
        self.assertEqual(result.returncode, 0)
        self.assertNotIn(cars[2]["key"].encode(), result.stdout + result.stderr)
        with patch.object(tool, "compose", return_value=result.stdout):
            self.assertEqual(tool.probe(env["PUBLIC_IP"], cars),
                             {"default": False, "car-2": False, "car-3": False})

    def test_file_conflict_prevents_changes(self):
        path = tool.OUT / "car-3" / "config.local.h"
        path.parent.mkdir(parents=True)
        path.write_bytes(b"untouched")
        with self.assertRaises(tool.Problem):
            self.add("红车")
        self.assertEqual(path.read_bytes(), b"untouched")
        self.assertEqual(tool.ENV.read_bytes(), self.original)
        self.assertEqual(self.up, 0)

    def test_mismatch_does_not_replace_running_service(self):
        self.live = self.live[:1]
        with self.assertRaisesRegex(tool.Problem, "未改动"):
            self.add("红车")
        self.assertEqual(tool.ENV.read_bytes(), self.original)
        self.assertEqual(self.up, 0)

    def test_compose_override_fails_before_restart(self):
        self.fault = "override"
        with self.assertRaisesRegex(tool.Problem, "已恢复"):
            self.add("新车")
        self.assertEqual(self.up, 0)
        self.assertEqual(tool.ENV.read_bytes(), self.original)

    def test_failed_restart_restores_original(self):
        self.fault = "start"
        with self.assertRaisesRegex(tool.Problem, "已恢复"):
            self.add("新车")
        self.assertEqual(self.up, 2)
        self.assertEqual(tool.ENV.read_bytes(), self.original)
        self.assertEqual(self.live, self.original_cars)
        self.assertFalse(list(tool.OUT.rglob("*.h")))

    def test_bad_live_state_rolls_back(self):
        for fault in ("stale", "bad_keys"):
            self.up, self.fault = 0, fault
            with self.subTest(fault=fault), patch.object(tool.time, "monotonic", side_effect=[0, 35, 36]):
                with self.assertRaisesRegex(tool.Problem, "已恢复"):
                    self.add("新车")
                self.assertEqual(self.up, 2)
                self.assertEqual(tool.ENV.read_bytes(), self.original)
                self.assertEqual(self.live, self.original_cars)

    def test_failed_rollback_is_not_reported_as_restored(self):
        self.fault = "both"
        with self.assertRaisesRegex(tool.Problem, "自动恢复未确认.*.env.before-add"):
            self.add("新车")
        self.assertEqual(tool.ENV.read_bytes(), self.original)
        self.assertEqual(self.up, 2)

    def test_failed_second_export_removes_first_export(self):
        atomic = tool.atomic

        def error(path, data, **kwargs):
            if path.parent.name == "car-4":
                raise OSError("private")
            return atomic(path, data, **kwargs)

        with patch.object(tool, "atomic", side_effect=error), self.assertRaisesRegex(tool.Problem, "已恢复"):
            self.add("红车", "蓝车")
        self.assertEqual(self.live, self.original_cars)
        self.assertFalse(list(tool.OUT.rglob("*.h")))
