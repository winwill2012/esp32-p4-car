from pathlib import Path
import shutil
import stat
import subprocess
import sys
import tempfile
import unittest


SERVER = Path(__file__).resolve().parents[1]
PUBLIC = "8.8.8.8"  # Only used as text in generated files. No network calls.
LOCAL = "10.0.0.5"


@unittest.skipUnless(sys.platform.startswith("linux") and shutil.which("bash"), "Linux Bash required")
class TestSetup(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        for script in ("setup.sh", "check.sh"):
            shutil.copyfile(SERVER / script, self.root / script)
        docker = self.root / "docker"
        docker.write_text("""#!/bin/sh
echo "$*" >> calls
case "$*" in
    'compose version') exit 0 ;;
    'compose up -d --build') exit "$DEPLOY_RC" ;;
    *) exit 99 ;;
esac
""")
        docker.chmod(0o700)
        (self.root / "check.py").write_text("""import os, sys
with open("calls", "a") as calls:
    print("check", *sys.argv[1:], file=calls)
print("diagnosis")
sys.exit(int(os.environ["CHECK_RC"]))
""")

    def deploy(self, deploy=0, check=0):
        env = {"PATH": f"{self.root}:/usr/bin:/bin", "DEPLOY_RC": str(deploy), "CHECK_RC": str(check)}
        result = subprocess.run(["bash", "setup.sh", PUBLIC, LOCAL], cwd=self.root, env=env,
                                capture_output=True, text=True, timeout=10, stdin=subprocess.DEVNULL)
        self.assertIn("diagnosis", result.stdout, result.stderr)
        self.assertEqual((self.root / "calls").read_text().splitlines()[-3:], [
            "compose version", "compose up -d --build", "check" if deploy else "check --wait 90"])
        return result

    def test_setup_and_redeploy(self):
        self.assertEqual(self.deploy().returncode, 0)
        settings = self.root / ".env"
        initial = dict(line.split("=", 1) for line in settings.read_text().splitlines())
        for name in ("DEVICE_KEY", "TURN_SECRET"):
            self.assertRegex(initial[name], r"^[0-9a-f]{64}$")
        self.assertNotEqual(initial["DEVICE_KEY"], initial["TURN_SECRET"])
        initial["P4_CARS"] = """'[{"id":"second","name":"Car 2","key":"%s"}]'""" % ("a" * 64)
        initial["DEEPSEEK_API_KEY"] = "test-not-a-real-key"
        settings.write_text("".join(f"{key}={value}\n" for key, value in initial.items()))
        result = self.deploy()
        self.assertEqual(result.returncode, 0)
        self.assertEqual(dict(line.split("=", 1) for line in settings.read_text().splitlines()), initial)
        for key in ("DEVICE_KEY", "TURN_SECRET", "P4_CARS", "DEEPSEEK_API_KEY"):
            self.assertNotIn(initial[key], result.stdout + result.stderr)
        output = self.root / "setup-output"
        header, link = output / "config.local.h", output / "android-link.txt"
        self.assertIn(initial["DEVICE_KEY"], header.read_text())
        self.assertEqual(link.read_text().strip(), f"https://{PUBLIC}")
        self.assertEqual(stat.S_IMODE(output.stat().st_mode), 0o700)
        for path in (settings, header, link):
            self.assertEqual(stat.S_IMODE(path.stat().st_mode), 0o600)

    def test_deploy_failure_is_not_masked_by_check(self):
        self.assertEqual(self.deploy(deploy=1).returncode, 1)

    def test_successful_deploy_returns_check_status(self):
        self.assertEqual(self.deploy(check=2).returncode, 2)


if __name__ == "__main__":
    unittest.main()
