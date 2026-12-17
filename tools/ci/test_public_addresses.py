from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

import scan_public_addresses as scanner


class PublicAddressGateTests(unittest.TestCase):
    fixture_ip = ".".join(("93", "184", "216", "34"))
    tailnet = ".".join(("test-host", "demo-tailnet", "ts", "net"))

    def test_flags_private_style_endpoints_without_showing_values(self):
        results = list(scanner.findings("sample.txt", [
            f"api_origin = 'https://mika.{self.fixture_ip}.sslip.io:8091'",
            f"https://api.{self.fixture_ip.replace('.', '-')}.nip.io/login",
            f'host="{self.tailnet.upper()}"',
            f'private_ip = "{self.fixture_ip}"',
            self.fixture_ip,
        ]))
        self.assertIn((1, "IP-derived DNS hostname"), results)
        self.assertIn((2, "IP-derived DNS hostname"), results)
        self.assertIn((3, "Tailscale hostname"), results)
        self.assertIn((4, "routable IPv4 literal"), results)
        self.assertIn((5, "routable IPv4 literal"), results)
        self.assertNotIn(self.fixture_ip, str(results))
        self.assertNotIn(self.tailnet, str(results))

    def test_explicitly_permits_localhost_and_rfc_examples(self):
        self.assertEqual([], list(scanner.findings("sample.txt", [
            "http://127.0.0.1:18787",
            "https://203.0.113.7:8091",
            "https://mika.192.0.2.8.sslip.io",
            "https://198.51.100.2",
            "https://direct.example.invalid",
            "MIKA_CLOUD_DIRECT_ORIGIN",
            "sdk_version=v1.2.3.4",
        ])))

    def test_scanner_rejects_untracked_and_ignores_local_properties(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            subprocess.run(["git", "init", "-q", str(root)], check=True)
            (root / ".gitignore").write_text("local.properties\n", encoding="utf-8")
            (root / "local.properties").write_text(f"cloud_origin=https://{self.tailnet}\n", encoding="utf-8")
            args = [sys.executable, "-B", str(Path(scanner.__file__).resolve()), "--root", tmp]
            clean = subprocess.run(args, check=True, capture_output=True, text=True)
            self.assertIn("PASS:", clean.stdout)
            (root / ".hidden-ci.yml").write_text(f"ORIGIN=https://{self.tailnet}\n", encoding="utf-8")
            dirty = subprocess.run(args, capture_output=True, text=True)
            self.assertEqual(1, dirty.returncode)
            self.assertIn(".hidden-ci.yml:1: Tailscale hostname", dirty.stdout)
            self.assertNotIn(self.tailnet, dirty.stdout)


if __name__ == "__main__":
    unittest.main()
