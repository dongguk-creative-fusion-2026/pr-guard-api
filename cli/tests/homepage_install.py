"""Windows local browser-to-MSI acceptance test. Requires a clean PR Guard profile."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import subprocess
from urllib.request import urlopen

from playwright.sync_api import sync_playwright


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--homepage", required=True)
    parser.add_argument("--package", type=Path, required=True)
    parser.add_argument("--artifacts", type=Path, required=True)
    args = parser.parse_args()
    local = Path(os.environ["LOCALAPPDATA"]) / "PRGuard"
    codex = Path(os.environ.get("CODEX_HOME") or Path.home() / ".codex")
    skill = codex / "skills" / "prguard" / "SKILL.md"
    launcher = local / "Desktop" / "prguard.ps1"
    assert not (skill.exists() or launcher.exists() or (local / "bin").exists()), "Start with a clean profile"
    args.artifacts.mkdir(parents=True, exist_ok=True)
    with sync_playwright() as playwright:
        browser = playwright.chromium.launch(channel="chrome")
        page = browser.new_page(accept_downloads=True)
        page.goto(args.homepage)
        with page.expect_download() as received:
            page.get_by_role("link", name="Codex에 연결", exact=True).click()
        download = received.value
        assert download.suggested_filename == "PRGuard-Codex-Setup.msi"
        downloaded = (args.artifacts / download.suggested_filename).resolve()
        download.save_as(downloaded)
        browser.close()
    digest = hashlib.sha256(downloaded.read_bytes()).hexdigest()
    assert digest == hashlib.sha256(args.package.read_bytes()).hexdigest()
    log = (args.artifacts / "windows-installer.log").resolve()
    subprocess.run(["msiexec.exe", "/i", str(downloaded), "/passive", "/norestart", "/L*v", str(log)], check=True)
    assert skill.is_file() and launcher.is_file()
    subprocess.run(["pwsh", "-NoProfile", "-File", str(launcher), "--help"], check=True)
    origin = launcher.with_name("api-origin.txt").read_text().strip()
    with urlopen(origin + "/actuator/health", timeout=10) as response:
        assert json.load(response)["status"] == "UP"
    evidence = {"cleanBefore": True, "homepage": args.homepage, "download": download.url, "sha256": digest,
                "skill": str(skill), "cli": str(launcher), "api": origin, "health": "UP"}
    (args.artifacts / "install.json").write_text(json.dumps(evidence, indent=2), encoding="utf8")
    print(json.dumps(evidence))


if __name__ == "__main__":
    main()
