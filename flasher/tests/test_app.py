"""Window tests without connecting to hardware."""
from pathlib import Path
import sys
import tempfile
import time
import unittest
from unittest.mock import patch

import app


@unittest.skipUnless(sys.platform == "win32" and (app.ASSETS / "car.png").is_file(),
                     "Run build.py --prepare-only on Windows first")
class WindowTests(unittest.TestCase):
    def setUp(self):
        self.root = app.tk.Tk()
        self.root.withdraw()
        self.addCleanup(self.root.destroy)
        self.view = app.App(self.root, offline=True)
        self.refresh = self.view.refresh
        devices = patch("device.ports", return_value=[("COM4", "USB Serial (COM4)")])
        self.ports = devices.start()
        self.addCleanup(devices.stop)
        self.refresh()

    def test_empty_or_ambiguous_port_cannot_start(self):
        for ports in ([], [("COM9", "USB1"), ("COM10", "USB2")]):
            self.ports.return_value = ports
            self.refresh()
            self.view.start()
            self.assertFalse(self.view.busy)
            self.assertNotIn(self.view.port.get(), self.view.found)

    def test_import_mask_and_upgrade(self):
        view = self.view
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "config.local.h"
            path.write_text('#pragma once\n#define INTERCOM_HOST "1.1.1.1"\n#define DEVICE_KEY "'
                            + "A" * 64 + '"\n')
            with patch("app.filedialog.askopenfilename", return_value=str(path)):
                view.import_file()
        self.assertEqual(view.key.get(), "a" * 64)
        self.assertTrue(view.key_field["show"])
        view.toggle_key()
        self.assertFalse(view.key_field["show"])
        view.set_mode("upgrade")
        self.assertEqual(view.ip_field["state"], "disabled")
        self.assertTrue(view.key_field["show"])
        view.set_mode("config")
        self.assertEqual(view.key_field["state"], "normal")

    def test_worker_closes_over_config_and_only_starts_once(self):
        view = self.view
        view.host.set("8.8.8.8")
        view.key.set("a" * 64)
        with patch("device.flash", side_effect=lambda *args: args[-1](100, "OK")) as flash:
            view.start()
            self.assertTrue(view.busy)
            view.start()
            deadline = time.monotonic() + 2
            while view.mail.empty() and time.monotonic() < deadline:
                time.sleep(0.01)
            view.poll_worker()
            self.assertFalse(view.busy)
            self.assertEqual(flash.call_count, 1)
            self.assertEqual(flash.call_args.args[:4], ("COM4", "auto", "full", ("8.8.8.8", "a" * 64)))
            self.assertEqual(view.c.itemcget(view.percent, "text"), "100%")
