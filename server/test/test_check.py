import contextlib
import io
import json
from pathlib import Path
import ssl
import sys
import time
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import check
import check_remote


ENV = {"PUBLIC_IP": "8.8.8.8", "TURN_LOCAL_IP": "10.0.0.5",
       "TURN_SECRET": "a" * 64, "DEVICE_KEY": "b" * 64, "DEEPSEEK_API_KEY": "private-test"}
CARS = b'{"cars":[{"id":"default","name":"private-name","online":false}]}'
EXPIRY = time.time() + 200000


def response(ctx, ip, path, upgrade=False, target=None):
    if upgrade:
        if path not in ("/p4-intercom/rtc/browser?car=~probe", "/p4-intercom/rtc/device"):
            raise AssertionError("must not take over an operator or device session")
        return EXPIRY, 403, b""
    return EXPIRY, 200, {"/healthz": b"ok\n", "/p4-intercom/rtc/cars": CARS}[path]


class Checks(unittest.TestCase):
    @patch("check.input_clear", return_value=True)
    @patch("check.command", return_value="ERROR: session x: TCP socket error: Connection reset by peer private-ip")
    def test_turn_reset_is_anonymized_warning(self, cmd, rules):
        report = check.Report()
        check.diagnostics(report, {"turn": {"Id": "test"}})
        self.assertEqual(report.items[0]["status"], "warn")
        self.assertIn("对端重置", report.items[0]["message"])
        self.assertNotIn("private-ip", str(report.items))

    @patch("check.socket.socket")
    def test_runtime_secret_mismatch_is_an_error(self, sock):
        live = dict(ENV, TURN_HOST=ENV["PUBLIC_IP"], PUBLIC_ORIGIN="https://" + ENV["PUBLIC_IP"])
        for same in (True, False):
            if not same:
                live["TURN_SECRET"] = "c" * 64
            report = check.Report()
            item = {"Config": {"Env": [k + "=" + v for k, v in live.items()]}}
            self.assertTrue(check.configuration(report, ENV, {"signaling": item}))
            self.assertEqual(report.result()["status"], "pass" if same else "fail")
            self.assertNotIn(live["TURN_SECRET"], str(report.items))

    def test_env_is_literal_with_independent_keys(self):
        values = "\n".join(k + "=" + v for k, v in ENV.items())
        with patch.object(Path, "read_text", return_value=values + "\nP4_CARS='[]'\nOTHER=$(exit 1)"):
            self.assertEqual(check.read_env(), dict(ENV, P4_CARS="[]"))
        for bad in (values + "\nDEVICE_KEY=duplicate", values.replace("b" * 64, "a" * 64),
                    values.replace("8.8.8.8", "127.0.0.1"), values.replace("10.0.0.5", "0.0.0.0")):
            with patch.object(Path, "read_text", return_value=bad), self.assertRaises(ValueError):
                check.read_env()

    @patch("check.request", side_effect=response)
    def test_offline_is_not_deployment_failure(self, request):
        report = check.Report()
        check.https_checks(report, ENV["PUBLIC_IP"])
        self.assertEqual(report.result()["status"], "pass")
        self.assertEqual(report.vehicles, {"online": 0, "total": 1})
        self.assertNotIn("private-name", json.dumps(report.result()))
        self.assertEqual(request.call_count, 4)

    @patch("check.request", side_effect=ssl.SSLCertVerificationError("private"))
    def test_bad_certificate_stops_requests(self, request):
        report = check.Report()
        check.https_checks(report, ENV["PUBLIC_IP"])
        self.assertEqual(report.result()["status"], "fail")
        self.assertEqual(request.call_count, 1)

    @patch("check.request", side_effect=[(EXPIRY, 502, b""), (EXPIRY, 200, b'{"cars":[]}'),
                                         (EXPIRY, 404, b""), (EXPIRY, 101, b"")])
    def test_bad_proxy_and_unexpected_upgrade(self, request):
        report = check.Report()
        check.https_checks(report, ENV["PUBLIC_IP"])
        self.assertEqual([r["id"] for r in report.items if r["status"] == "fail"],
                         ["health", "cars", "wss_app", "wss_device"])

    @patch("check.command", side_effect=["24", "signaling\nhttps\nturn", "abc"])
    @patch("check.inspect_container", return_value={
        "State": {"Running": True, "Health": {"Status": "unhealthy"}},
        "Config": {"Labels": {"com.docker.compose.service": "signaling"}}})
    def test_missing_containers_and_unhealthy(self, inspect, cmd):
        report = check.Report()
        check.deployment(report)
        self.assertEqual(report.result()["counts"]["fail"], 3)
        inspect.assert_called_once_with("abc")

    @patch("check.command", side_effect=["24", "signaling\nhttps", ""])
    @patch("check.inspect_container", return_value={"State": {"Running": True}, "RestartCount": 0})
    def test_independent_turn_only_for_override(self, inspect, cmd):
        report = check.Report()
        check.deployment(report)
        inspect.assert_called_once_with("p4-webrtc-turn")
        self.assertEqual(report.items[-1]["status"], "pass")

    @patch("check.stun_check", return_value=True)
    def test_relay_mapping_checked(self, stun):
        for address, port, expected in (("10.0.0.5", 49180, "fail"), ("8.8.8.8", 49220, "fail"),
                                        ("8.8.8.8", 49219, "pass")):
            report = check.Report()
            with patch("check.turn_allocate", return_value=(address, port)):
                check.turn_checks(report, ENV)
            self.assertEqual(report.result()["status"], expected)

    def test_firewall_unrelated_blocks_and_ambiguous_rules(self):
        for rule, ok in [("--dport 22 -j REJECT", True), ("--dport 3478 -j DROP", False),
                         ("--dport 49219 -j DROP", False), ("-j OTHER", False)]:
            with patch("check.command", side_effect=["-P INPUT ACCEPT\n-A INPUT -j CLOUD",
                                                     "-N CLOUD\n-A CLOUD -p tcp " + rule]):
                self.assertEqual(check.input_clear(), ok)

    @patch("check.read_env", return_value=ENV)
    @patch("check.command", return_value=None)
    def test_missing_docker_is_incomplete(self, cmd, env):
        with patch.object(Path, "stat") as stat:
            stat.return_value.st_mode = 0o600
            self.assertEqual(check.run().result()["status"], "error")

    @patch("check.command", return_value="ERROR " + str(ENV))
    @patch("check.input_clear", return_value=True)
    def test_logs_do_not_leak_secrets(self, rules, cmd):
        report = check.Report()
        check.diagnostics(report, {"https": {"Id": "test"}})
        self.assertEqual(report.items[0]["status"], "warn")
        for value in ENV.values():
            self.assertNotIn(value, json.dumps(report.result()))

    @patch("check.run", side_effect=ValueError(str(ENV)))
    def test_json_error_does_not_leak_secrets(self, run):
        out = io.StringIO()
        with contextlib.redirect_stdout(out), patch.object(sys, "argv", ["check.py", "--json"]):
            self.assertEqual(check.main(), 2)
        self.assertEqual(json.loads(out.getvalue())["status"], "error")
        for value in ENV.values():
            self.assertNotIn(value, out.getvalue())

    @patch("check_remote.remote_report", side_effect=OSError)
    @patch("check.tcp_check")
    @patch("check.stun_check")
    @patch("check.request", side_effect=response)
    def test_external_results_remain_when_ssh_fails(self, request, stun, tcp, remote):
        data = check_remote.run("host", "/srv/car", ENV["PUBLIC_IP"])
        self.assertEqual(data["status"], "error")
        self.assertEqual(data["external_vehicles"]["online"], 0)
        self.assertTrue(all(call.kwargs["target"] == ENV["PUBLIC_IP"] for call in request.call_args_list))

    def test_ssh_does_not_accept_command_options(self):
        with self.assertRaises(ValueError):
            check_remote.remote_report("-F", "/srv/car", None, ENV["PUBLIC_IP"])


if __name__ == "__main__":
    unittest.main()
