"""Exercise the flashing sequence without opening any serial ports."""

import unittest
from unittest.mock import Mock, patch

import device
from provision import make_partition


CONFIG = ("1.1.1.1", "abcd0123" * 8)
IMAGES = {0x2000: b"boot", 0x8000: b"part", 0xD00000: b"app"}
NVS = 0x10000


class DeviceTests(unittest.TestCase):
    def setUp(self):
        self.tool = device.esptool
        for name in ("detect_chip", "run_stub", "attach_flash", "detect_flash_size",
                     "read_flash", "verify_flash", "write_flash", "reset_chip"):
            self.enterContext(patch.object(self.tool, name, autospec=True))
        self.load = self.enterContext(patch.object(device, "load_images", return_value=IMAGES.copy()))
        self.rom = self.tool.detect_chip.return_value.__enter__.return_value
        self.rom.CHIP_NAME = "ESP32-P4"
        self.rom.IMAGE_CHIP_ID = 18
        self.rom.secure_download_mode = False
        self.rom.get_secure_boot_enabled.return_value = False
        self.rom.get_flash_encryption_enabled.return_value = False
        self.rom.get_chip_revision.return_value = 301
        self.stub = self.tool.run_stub.return_value
        self.tool.detect_flash_size.return_value = "16MB"
        self.partition = make_partition(*CONFIG)
        self.flash = {0x8000: b"part", NVS: self.partition}
        self.tool.read_flash.side_effect = lambda esp, address, size, **kw: self.flash[address][:size]
        self.emit = Mock()

    def run_flash(self, mode="full", board="auto", config=CONFIG, port="COM4"):
        device.flash(port, board, mode, config, self.emit)

    def check_writes(self, expected):
        self.tool.write_flash.assert_called_once_with(
            self.stub, sorted(expected.items()), flash_mode="dio", flash_freq="80m",
            flash_size="16MB", compress=True)
        self.assertEqual(self.tool.verify_flash.call_args.args, (self.stub, sorted(expected.items())))
        self.tool.reset_chip.assert_called_once()
        self.assertIs(self.tool.reset_chip.call_args.args[0], self.stub)
        self.assertEqual(self.emit.call_args.args[0], 100)
        self.assertNotIn(CONFIG[1], str(self.emit.call_args_list))

    def check_rejected(self, *args, **kwargs):
        with self.assertRaises(device.FlashError) as raised:
            self.run_flash(*args, **kwargs)
        self.tool.write_flash.assert_not_called()
        self.assertNotIn(CONFIG[1], str(raised.exception) + str(self.emit.call_args_list))

    def test_full_auto_v32(self):
        self.run_flash()
        self.load.assert_called_once_with("v3.2")
        call = self.tool.detect_chip.call_args
        self.assertEqual(call.args[0] if call.args else call.kwargs["port"], "COM4")
        self.tool.run_stub.assert_called_once_with(self.rom)
        self.tool.attach_flash.assert_called_once_with(self.stub)
        self.check_writes({**IMAGES, NVS: self.partition})

    def test_config_checks_existing_firmware_before_writing_only_nvs(self):
        self.rom.get_chip_revision.return_value = 1
        self.run_flash("config", "v1.2")
        self.load.assert_called_once_with("v1.2")
        self.assertEqual(self.tool.read_flash.call_args.args[1:3], (0x8000, len(b"part")))
        self.assertEqual(self.tool.verify_flash.call_args_list[0].args, (self.stub, [(0xD00000, b"app")]))
        self.check_writes({NVS: self.partition})

    def test_upgrade_auto_v12_preserves_previous_configuration(self):
        self.rom.get_chip_revision.return_value = 100
        self.run_flash("upgrade", config=None)
        self.load.assert_called_once_with("v1.2")
        self.assertEqual([c.args[1:3] for c in self.tool.read_flash.call_args_list],
                         [(0x8000, len(b"part")), (NVS, 0x4000)])
        self.check_writes(IMAGES)

    def test_invalid_inputs_do_not_connect(self):
        for args in (dict(port=""), dict(port="socket://example.invalid:123"),
                     dict(board="unknown"), dict(mode="bad"), dict(config=None),
                     dict(config=("127.0.0.1", CONFIG[1])), dict(config=(CONFIG[0], "bad"))):
            with self.subTest(fields=list(args)):
                self.check_rejected(**args)
        self.tool.detect_chip.assert_not_called()

    def test_incompatible_boards(self):
        self.check_rejected(board="v1.2")
        for revision in (0, 200, 300, 400):
            with self.subTest(revision=revision):
                self.rom.get_chip_revision.return_value = revision
                self.check_rejected()
        self.rom.get_chip_revision.return_value = 301
        self.rom.CHIP_NAME = "ESP32-S3"
        self.check_rejected()

    def test_protected_targets(self):
        for flag in (self.rom.get_secure_boot_enabled, self.rom.get_flash_encryption_enabled):
            flag.return_value = True
            self.check_rejected()
            flag.return_value = False
        self.rom.secure_download_mode = True
        self.check_rejected()

    def test_insufficient_flash(self):
        self.tool.detect_flash_size.return_value = "8MB"
        self.check_rejected()

    def test_incompatible_partition_table(self):
        self.flash[0x8000] = b"old!"
        self.check_rejected("config")
        self.check_rejected("upgrade", config=None)

    def test_failed_app_verification_does_not_leak_or_write(self):
        self.tool.verify_flash.side_effect = RuntimeError(CONFIG[1])
        self.check_rejected("config")
        self.tool.verify_flash.assert_called_once()

    def test_upgrade_rejects_empty_config(self):
        self.flash[NVS] = b"\xff" * 0x4000
        self.check_rejected("upgrade", config=None)

    def test_post_write_failure_never_reports_success(self):
        previous = device.EspLog.instance
        self.tool.verify_flash.side_effect = RuntimeError(CONFIG[1])
        with self.assertRaises(device.FlashError) as raised:
            self.run_flash()
        self.tool.write_flash.assert_called_once()
        self.tool.reset_chip.assert_not_called()
        self.assertNotIn(100, [c.args[0] for c in self.emit.call_args_list])
        self.assertNotIn(CONFIG[1], str(raised.exception) + str(self.emit.call_args_list))
        self.assertIs(device.EspLog.instance, previous)
