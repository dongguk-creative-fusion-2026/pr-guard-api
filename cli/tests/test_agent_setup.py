import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest
from unittest.mock import patch


SHELL = shutil.which("pwsh")
AGENT = Path(__file__).resolve().parents[2] / "skills/prguard/scripts/agent.ps1"


@unittest.skipUnless(SHELL, "PowerShell 7 is required")
class AgentSetupTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        shutil.copyfile(AGENT, self.root / "agent.ps1")
        (self.root / "install.ps1").write_text(
            "param([string]$InstallRoot)\nJoin-Path $PSScriptRoot 'cli.ps1'\n", encoding="utf8")
        (self.root / "cli.ps1").write_text(
            "@{args=@($args); api=$env:PRGUARD_API_URL} | ConvertTo-Json -Compress\nexit 0\n", encoding="utf8")

    def run_agent(self, *args):
        env = os.environ.copy()
        env.pop("PRGUARD_API_URL", None)
        return subprocess.run([SHELL, "-NoProfile", "-File", str(self.root / "agent.ps1"),
                               "-InstallRoot", str(self.root / "workspace"), *args],
                              env=env, capture_output=True, encoding="utf-8", errors="replace", timeout=30)

    def test_default_doctor_and_origin(self):
        result = self.run_agent("-ApiUrl", "http://localhost:8080")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(json.loads(result.stdout), {"args": ["doctor", "--json"], "api": "http://localhost:8080"})

    def test_review_is_read_only(self):
        url = "https://github.com/example/repo/pull/1"
        result = self.run_agent("-Action", "review", "-Arguments", url)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(json.loads(result.stdout)["args"], ["review", url, "--json"])

    def test_rejects_nonlocal_http(self):
        result = self.run_agent("-ApiUrl", "http://example.com")
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("HTTPS origin", result.stderr)

    def test_desktop_installation_without_zip_installer(self):
        (self.root / "install.ps1").unlink()
        desktop = self.root / "PRGuard" / "Desktop"
        desktop.mkdir(parents=True)
        shutil.copyfile(self.root / "cli.ps1", desktop / "prguard.ps1")
        with patch.dict(os.environ, {"LOCALAPPDATA": str(self.root)}):
            result = self.run_agent()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(json.loads(result.stdout)["args"], ["doctor", "--json"])


if __name__ == "__main__":
    unittest.main()
