#!/usr/bin/env python3
import os
import tempfile
import unittest
from unittest.mock import Mock, patch

import watchdog as wd


class HeartbeatAndAccessibilityTests(unittest.TestCase):
    def test_phone_heartbeat_tracking(self):
        state = {}
        state = wd.update_phone_heartbeat(state, {"phone_connected": True}, now_ts=1000)
        self.assertEqual(state["last_phone_heartbeat_at"], 1000)
        self.assertEqual(state["heartbeat_miss_count"], 0)
        self.assertFalse(wd.heartbeat_stale(state, 120, now_ts=1100))
        self.assertTrue(wd.heartbeat_stale(state, 120, now_ts=1121))
        state = wd.update_phone_heartbeat(state, {"phone_connected": False}, now_ts=1122)
        self.assertEqual(state["heartbeat_miss_count"], 1)
        self.assertEqual(state["last_phone_heartbeat_at"], 1000)

    def test_empty_ui_alert_after_threshold(self):
        state = {}
        alert = None
        for _ in range(2):
            state, alert = wd.update_accessibility_watch(state, {"ui_tree": []}, empty_threshold=3)
            self.assertIsNone(alert)
        state, alert = wd.update_accessibility_watch(state, {"elements": []}, empty_threshold=3)
        self.assertIsNotNone(alert)
        self.assertEqual(alert["kind"], "ACCESSIBILITY_EMPTY_UI")
        self.assertEqual(state["empty_ui_count"], 0)

    def test_accessibility_drop_alert(self):
        state = {}
        alert = None
        for _ in range(3):
            state, alert = wd.update_accessibility_watch(
                state, {"accessibility": False}, fail_threshold=3
            )
        self.assertEqual(alert["kind"], "ACCESSIBILITY_DROP")
        # Nested accessibility detail object must not count as a drop by itself.
        state, alert = wd.update_accessibility_watch(state, {"accessibility": {"service": "x"}, "elements": [{"id": "a"}]})
        self.assertIsNone(alert)
        self.assertEqual(state["accessibility_fail_count"], 0)

    def test_write_local_alert(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = os.path.join(tmp, "nested", "a.alert")
            ok = wd.write_local_alert(path, {"kind": "ACCESSIBILITY_DROP", "count": 3})
            self.assertTrue(ok)
            with open(path, encoding="utf-8") as f:
                line = f.read().strip()
            self.assertIn("ACCESSIBILITY_DROP", line)


class EndpointConfigTests(unittest.TestCase):
    def test_host_header_uses_explicit_value_or_local_relay(self):
        self.assertEqual("relay.example.invalid:8091", wd.RelayClient(
            "http://127.0.0.1:18787", "relay.example.invalid:8091", "unused").host)
        self.assertEqual("127.0.0.1:18787", wd.RelayClient(
            "http://127.0.0.1:18787", "", "unused").host)

    def test_origin_is_https_and_canonicalized(self):
        self.assertEqual("https://cloud.example.invalid:8091", wd.cloud_origin(
            " https://cloud.example.invalid:8091/ "))
        for bad in ("", None, "http://cloud.example.invalid",
                    "https://user@cloud.example.invalid", "https://cloud.example.invalid/tasks",
                    "https://cloud.example.invalid?query=1", "https://cloud.example.invalid#hash",
                    "https://cloud.example.invalid:0", "https://cloud.example.invalid:65536"):
            self.assertIsNone(wd.cloud_origin(bad))

    def test_unconfigured_cloud_does_not_open_connection_or_read_owner_key(self):
        logger = Mock()
        with patch("builtins.open") as key, patch.object(wd.urllib.request, "build_opener") as opener:
            self.assertEqual(1, wd.run_cloud_profile({"mode": "single_shot"}, logger))
        key.assert_not_called()
        opener.assert_not_called()
        logger.emit.assert_called_once_with("cloud_origin_missing_or_invalid")


if __name__ == "__main__":
    unittest.main()
