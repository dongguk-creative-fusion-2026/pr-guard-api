"""Build a local Skill. The Windows CLI includes the official embeddable runtime."""
import argparse
import hashlib
import io
import json
import os
from pathlib import Path
import shlex
import shutil
import subprocess
import tempfile
from urllib.request import urlopen
from urllib.parse import urlsplit
from zipfile import ZipFile, ZIP_DEFLATED

CLI = Path(__file__).resolve().parent
# SHA-256 published on https://www.python.org/downloads/release/python-31312/
RUNTIMES = {"amd64": "76f238f606250c87c6beac75dccd35ee99070a13490555936abb6cb64ecce3d0",
            "arm64": "b034042d46e20de57dab22de1813d56bde286899d9d9991255a7c0e1f7efbfa0"}


def archive(source, target):
    with ZipFile(target, "w", ZIP_DEFLATED) as out:
        for file in sorted(source.rglob("*")):
            if file.is_file():
                out.write(file, file.relative_to(source))


def build(args, tmp):
    target = args.target
    skill = tmp / "skill" / "prguard"
    shutil.copytree(CLI.parent / "skills" / "prguard", skill)
    payload = tmp / "payload"
    payload.mkdir()
    if target.startswith("windows/"):
        arch = target.split("/")[1]
        url = f"https://www.python.org/ftp/python/3.13.12/python-3.13.12-embed-{arch}.zip"
        with urlopen(url, timeout=60) as response:
            runtime = response.read()
        if hashlib.sha256(runtime).hexdigest() != RUNTIMES[arch]:
            raise ValueError("Python runtime checksum mismatch")
        with ZipFile(io.BytesIO(runtime)) as files:
            files.extractall(payload)
        (payload / "prguard.ps1").write_text('& "$PSScriptRoot/python.exe" "$PSScriptRoot/prguard.py" @args\nexit $LASTEXITCODE\n')
    for name in ["prguard.py", "chat_summary.py", "security_summary.py", "terminal_summary.py", "credentials.py", "sqs_cost.py", "aws_usage.py", "aws-request-prices.json"]:
        shutil.copyfile(CLI / name, payload / name)
    shutil.copyfile(CLI.parent / "runner" / "sqs_capture.py", payload / "sqs_capture.py")
    shutil.copyfile(CLI.parent / "runner" / "aws_capture.py", payload / "aws_capture.py")
    engine = CLI / "costengine"
    platforms = ("linux/amd64", "linux/arm64", "darwin/amd64", "darwin/arm64") if target == "posix" else (target,)
    for platform in platforms:
        system, arch = platform.split("/")
        name = f"cost-engine-{system}-{arch}" + (".exe" if system == "windows" else "")
        subprocess.run(["go", "build", "-trimpath", "-buildvcs=false", "-mod=readonly",
                        "-o", str((payload / name).resolve()), "."], cwd=engine, check=True,
                       env={**os.environ, "GOOS": system, "GOARCH": arch, "CGO_ENABLED": "0"})
    for notice in engine.glob("CloudCostTree-*.txt"):
        shutil.copyfile(notice, payload / notice.name)
    goroot = subprocess.check_output(["go", "env", "GOROOT"], text=True).strip()
    shutil.copyfile(Path(goroot) / "LICENSE", payload / "Go-LICENSE.txt")
    args.output.mkdir(parents=True, exist_ok=True)
    package = tmp / ("prguard-" + target.replace("/", "-") + ".zip")
    archive(payload, package)
    digest = hashlib.sha256(package.read_bytes()).hexdigest()
    if args.download_url:
        shutil.copyfile(package, args.output / package.name)
    else:
        (skill / "assets").mkdir()
        shutil.copyfile(package, skill / "assets" / "cli.zip")
    metadata = {"target": target, "sha256": digest, "url": args.download_url or ""}
    (skill / "manifest.json").write_text(json.dumps(metadata), encoding="utf8")
    (skill / "manifest.sh").write_text("".join(f"{k}={shlex.quote(v)}\n" for k, v in metadata.items()),
                                       encoding="utf8", newline="\n")
    dest = args.output / ("prguard-skill-" + target.replace("/", "-") + ".zip")
    archive(skill.parent, dest)
    print(dest.resolve())


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--target", default="windows/amd64", choices=["windows/amd64", "windows/arm64", "posix"])
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--download-url", help="Trusted HTTPS address of the CLI zip; omit for offline Windows install.")
    args = parser.parse_args()
    if args.download_url and urlsplit(args.download_url).scheme != "https":
        parser.error("--download-url requires HTTPS")
    with tempfile.TemporaryDirectory() as tmp:
        build(args, Path(tmp))
