"""Start a loopback-only dev stack or check a public sandbox PR end to end."""
import argparse
import json
import os
from pathlib import Path
import secrets
import subprocess
import sys
import time
from urllib.error import HTTPError, URLError
from urllib.request import Request, urlopen

ROOT = Path(__file__).resolve().parents[1]
CONFIG = ROOT / ".env.security-local"
API = "http://127.0.0.1:18081"
WEB = "http://127.0.0.1:3000"
REPO = "dongguk-creative-fusion-2026/pr-guard-sandbox"


def config():
    if not CONFIG.exists():
        with os.fdopen(os.open(CONFIG, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), "w") as out:
            for key in ("PRGUARD_LOCAL_TOKEN", "PRGUARD_DB_PASSWORD"):
                print(key, secrets.token_hex(32), sep="=", file=out)
    return dict(line.split("=", 1) for line in CONFIG.read_text().splitlines())


def compose(*args):
    subprocess.run(["docker", "compose", "--env-file", str(CONFIG), "-f", "compose.security.yaml", *args],
                   cwd=ROOT, env={**os.environ, **config()}, check=True)


def register():
    url = API + "/api/projects"
    headers = {"X-Api-Token": config()["PRGUARD_LOCAL_TOKEN"], "Content-Type": "application/json"}
    for _ in range(90):
        try:
            with urlopen(Request(url, headers=headers), timeout=5) as response:
                projects = json.load(response)
            break
        except HTTPError:
            raise
        except (URLError, TimeoutError, ConnectionError):
            time.sleep(2)
    else:
        raise SystemExit("API 시작 실패. security_local.py logs 로 확인하세요.")
    if not any(p["owner"] + "/" + p["name"] == REPO for p in projects):
        body = json.dumps({"url": "https://github.com/" + REPO}).encode()
        with urlopen(Request(url, body, headers), timeout=30) as response:
            print("등록 완료", json.load(response)["htmlUrl"])


def cli(*args):
    proc = subprocess.run([sys.executable, str(ROOT / "cli/prguard.py"), *args],
                          env={**os.environ, "PRGUARD_API_URL": API}, capture_output=True, encoding="utf8")
    if proc.returncode:
        raise SystemExit(proc.stdout or proc.stderr)
    return proc.stdout.strip()


def check(number):
    if not number or number <= 0:
        raise SystemExit("열린 샌드박스 PR 번호를 지정하세요.")
    url = f"https://github.com/{REPO}/pull/{number}"
    report = json.loads(cli("analyze", url, "--json"))
    rid = str(report["analysisId"])
    for _ in range(15):
        if report["status"] not in {"RUNNING", "PENDING"}:
            break
        print("분석 대기", rid, flush=True)
        report = json.loads(cli("result", rid, "--wait", "20", "--json"))
    if report["status"] != "DONE":
        raise SystemExit(f"분석 {rid} · {report['status']}")
    lookup = json.loads(cli("review", url, "--json"))
    review = lookup.get("review")
    if not review or str(review["analysisId"]) != rid or review["headSha"] != lookup["currentHeadSha"]:
        raise SystemExit("분석 후 PR 또는 리뷰가 바뀌었습니다. 최신 결과를 확인하세요.")
    summary = review["securitySummary"]
    link = WEB + "/agent/reports/" + rid
    chat = cli("review", url, "--chat")
    print(chat)
    if summary["securityUrl"] != link + "#security" or chat != review["chatSummaryMarkdown"]:
        raise SystemExit("CLI 요약 또는 보고서 주소 불일치")
    for _ in range(90):
        try:
            with urlopen(link, timeout=45) as response:
                html = response.read().decode()
            break
        except HTTPError:
            raise
        except (URLError, TimeoutError, ConnectionError):
            time.sleep(2)
    else:
        raise SystemExit("웹 서버가 준비되지 않았습니다. security_local.py logs 로 확인하세요.")
    html = html.replace("<!-- -->", "")
    required = ['id="security"', review["headSha"][:12], f"보안 지적 {summary['total']}건",
                'data-status="' + summary["guarddogStatus"] + '"']
    if not all(value in html for value in required):
        raise SystemExit("웹 보고서에서 커밋, 보안 집계 또는 GuardDog 상태가 일치하지 않습니다.")
    print("CLI와 웹 보고서 일치", summary["securityUrl"])


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=["up", "check", "logs", "down"])
    parser.add_argument("pr", type=int, nargs="?")
    args = parser.parse_args()
    if args.action == "up":
        if not (ROOT.parent / "pr-guard-web/src/app/agent/reports/[id]/SecurityReport.tsx").is_file():
            raise SystemExit("같은 상위 폴더에 pr-guard-web의 feat/security-report 브랜치가 필요합니다.")
        compose("up", "--build", "-d")
        register()
        print("API", API, "웹", WEB, "· npm 설치 후 준비됩니다.")
    elif args.action == "check":
        check(args.pr)
    elif args.action == "logs":
        compose("logs", "--tail", "100")
    else:
        compose("down")


if __name__ == "__main__":
    try:
        main()
    except (OSError, subprocess.CalledProcessError) as error:
        raise SystemExit(str(error)) from error
