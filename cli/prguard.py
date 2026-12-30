import argparse
import json
import os
from pathlib import Path
import sys
import re
import subprocess
import time
from urllib.error import HTTPError, URLError
from urllib.parse import urlsplit, urlencode
from urllib.request import build_opener, HTTPRedirectHandler, Request
import webbrowser

import sqs_cost
from chat_summary import chat_summary
from security_summary import security_summary
from terminal_summary import terminal_summary


class Failure(Exception):
    def __init__(self, code, message):
        super().__init__(message)
        self.code = code


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def checked_url(raw):
    url = urlsplit(raw)
    local = url.scheme == "http" and url.hostname in {"localhost", "127.0.0.1", "::1"}
    if not url.hostname or url.username is not None or url.password is not None or not (local or url.scheme == "https"):
        raise Failure("INVALID_URL", "HTTPS 또는 로컬 서버 주소가 필요합니다.")
    return url


class Client:
    def __init__(self, origin):
        from credentials import Credentials
        url = checked_url(origin)
        if url.path not in {"", "/"} or url.query or url.fragment:
            raise Failure("INVALID_URL", "API 서버의 기본 주소를 설정하세요.")
        self.origin = url.scheme + "://" + url.netloc
        self.store = Credentials(self.origin)
        self.http = build_opener(NoRedirect())

    def credential(self, operation, *args):
        try:
            return getattr(self.store, operation)(*args)
        except OSError as exc:
            raise Failure("CREDENTIAL_STORE_UNAVAILABLE", "운영체제 자격 증명 저장소에 접근할 수 없습니다.") from exc

    def request(self, method, path, data=None, authenticated=False):
        headers = {"Content-Type": "application/json"}
        if authenticated:
            token = self.credential("get", "access")
            if not token:
                raise Failure("AUTH_REQUIRED", "로그인이 필요합니다.")
            headers["Authorization"] = "Bearer " + token
        req = Request(self.origin + "/api/v1/" + path, headers=headers, method=method,
                      data=json.dumps(data).encode() if data is not None else None)
        try:
            with self.http.open(req, timeout=20) as response:
                return {} if response.status == 204 else json.load(response)
        except HTTPError as exc:
            try:
                body = json.load(exc)
            except (ValueError, UnicodeError):
                body = {}
            code = body.get("code", "HTTP_ERROR")
            if authenticated and code == "AUTH_REQUIRED":
                self.credential("delete", "access")
            raise Failure(code, body.get("message", f"HTTP {exc.code}")) from exc
        except (URLError, TimeoutError) as exc:
            raise Failure("UNREACHABLE", "PR Guard 서버에 연결할 수 없습니다.") from exc

    def login(self, open_browser):
        if self.credential("get", "access"):
            return {"status": "AUTHENTICATED"}
        pending = json.loads(self.credential("get", "pending") or "{}")
        opened = False
        if pending and pending["expiresAt"] <= time.time():
            self.credential("delete", "pending")
            raise Failure("AUTH_EXPIRED", "승인 시간이 지났습니다. 로그인을 다시 시작하세요.")
        if not pending:
            pending = self.request("POST", "auth/device")
            checked_url(pending["verificationUrl"])
            pending["expiresAt"] = time.time() + pending["expiresIn"]
            self.credential("set", "pending", json.dumps(pending))
            if open_browser:
                opened = webbrowser.open(pending["verificationUrl"])
        else:
            try:
                session = self.request("POST", "auth/token", {"deviceCode": pending["deviceCode"]})
            except Failure as exc:
                if exc.code != "AUTH_PENDING":
                    if exc.code in {"AUTH_EXPIRED", "AUTH_DENIED"}:
                        self.credential("delete", "pending")
                    raise
            else:
                self.credential("set", "access", session["accessToken"])
                self.credential("delete", "pending")
                return {"status": "AUTHENTICATED"}
        return {"status": "AUTH_PENDING", "userCode": pending["userCode"], "verificationUrl": pending["verificationUrl"],
                "browserOpened": opened, "pollAfterSeconds": 5}

    def logout(self):
        if self.credential("get", "access"):
            try:
                self.request("DELETE", "auth/session", authenticated=True)
            except Failure as exc:
                if exc.code != "AUTH_REQUIRED":
                    raise
        self.credential("delete", "access")
        self.credential("delete", "pending")
        return {"status": "SIGNED_OUT"}

    def result(self, analysis_id, wait):
        deadline = time.monotonic() + wait
        while True:
            report = self.analysis_request("GET", f"analyses/{analysis_id}")
            if report["status"] not in {"PENDING", "RUNNING"} or time.monotonic() + 2 > deadline:
                return report
            time.sleep(2)

    def analysis_request(self, method, path, data=None):
        try:
            return self.request(method, path, data)
        except Failure as exc:
            if exc.code != "AUTH_REQUIRED":
                raise
        return self.request(method, path, data, authenticated=True)


def repositories():
    try:
        result = subprocess.run(["git", "remote", "-v"], capture_output=True, timeout=5, check=True)
    except FileNotFoundError:
        return "GIT_NOT_FOUND", []
    except (subprocess.SubprocessError, OSError):
        return "UNAVAILABLE", []
    names = set()
    for line in result.stdout.decode("utf8", errors="replace").splitlines():
        fields = line.split()
        if len(fields) != 3 or fields[2] != "(fetch)":
            continue
        match = re.fullmatch(r"(?:https://github\.com/|git@github\.com:|ssh://git@github\.com/)"
                             r"([a-zA-Z0-9-]+/[a-zA-Z0-9._-]+?)(?:\.git)?/?", fields[1])
        if match:
            names.add(match.group(1).lower())
    return "OK", sorted(names)


def repository(explicit):
    if explicit:
        return explicit
    _, names = repositories()
    if len(names) != 1:
        raise Failure("REPOSITORY_REQUIRED", "저장소를 선택하거나 PR 링크를 입력하세요.")
    return names[0]


def pull_url(value, explicit):
    if value.isascii() and value.isdigit():
        return f"https://github.com/{repository(explicit)}/pull/{value}"
    return value


def doctor(client):
    git, names = repositories()
    checks = {"git": git, "repositories": names}
    try:
        checks["sessionStored"] = bool(client.credential("get", "access"))
        checks["credentialStore"] = "OK"
    except Failure as exc:
        checks["sessionStored"] = None
        checks["credentialStore"] = exc.code
    try:
        checks["projects"] = client.analysis_request("GET", "analyses/projects")
        checks["api"] = "OK"
    except Failure as exc:
        checks["api"] = exc.code
    return checks

def cost_table(report):
    from decimal import Decimal
    review = report.get("costReview") or {}
    runs = review.get("monthlyRuns")
    basis = f" (요청 비용 · 월 {runs:,}회 가정)" if runs and any(not i.get("recurring") and i.get("monthlyDeltaUsd") is not None for i in review.get("items", [])) else ""
    lines = [f"| 서비스 | 변경 전 → 변경 후 | 예상 월 증액{basis} |", "|---|---|---:|"]
    labels = {"sqs": "SQS", "s3": "S3", "lambda": "Lambda", "secretsmanager": "Secrets Manager",
              "kms": "KMS", "sns": "SNS", "dynamodb": "DynamoDB"}
    for item in review.get("items", []):
        row = item["change"]
        delta = item["monthlyDeltaUsd"]
        amount = "산정 보류"
        if delta is not None:
            value = Decimal(str(delta))
            precision = max(2, -value.normalize().as_tuple().exponent) if abs(value) < 0.01 else 2
            amount = f"{'+' if value >= 0 else '−'}${abs(value):,.{precision}f}"
        service = labels.get(row["service"], row["service"])
        lines.append(f"| {service} | `{row['operation']}` {row['unit']} "
                     f"{row['before']:,} → {row['after']:,} | {amount} |")
    if report.get("reportUrl"):
        lines.extend(["", f"[상세 보고서]({report['reportUrl']})"])
    return "\n".join(lines)


def main():
    common = argparse.ArgumentParser(add_help=False)
    common.add_argument("--json", action="store_true", help="JSON으로 응답합니다 (기본 출력 형식).")
    example = "prguard analyze https://github.com/dongguk-creative-fusion-2026/pr-guard-sandbox/pull/25 --json"
    parser = argparse.ArgumentParser(
        prog="prguard", parents=[common], description="GitHub PR을 분석하고 변경 근거를 확인합니다.",
        formatter_class=argparse.RawDescriptionHelpFormatter,
        epilog=f"사용 예\n  {example}\n  prguard result 1 --wait 20 --json\n\n"
               "공개 샌드박스는 로그인 없이 사용할 수 있습니다. 각 명령에 --help를 붙이면 상세 사용법을 볼 수 있습니다.")
    commands = parser.add_subparsers(dest="command", required=True)
    sqs_cost.add_parser(commands, common)
    auth = commands.add_parser("auth", parents=[common], help="로그인과 로그아웃").add_subparsers(dest="action", required=True)
    login = auth.add_parser("login", parents=[common], help="GitHub 계정 연결",
                            description="브라우저에서 승인한 뒤 같은 명령을 다시 실행하면 연결을 완료합니다.")
    login.add_argument("--no-browser", action="store_true", help="브라우저를 열지 않고 승인 URL과 코드를 출력합니다.")
    auth.add_parser("logout", parents=[common], help="현재 연결 해제", description="서버 세션과 로컬 로그인 정보를 제거합니다.")
    analyze = commands.add_parser("analyze", parents=[common], help="PR 링크로 분석 요청",
                                  formatter_class=argparse.RawDescriptionHelpFormatter,
                                  description="현재 커밋의 기존 리뷰를 반환하거나 새 분석을 시작합니다.",
                                  epilog=example)
    analyze.add_argument("url", metavar="PR_URL", help="연결된 저장소의 열린 GitHub PR 주소 또는 번호")
    review = commands.add_parser("review", parents=[common], help="기존 PR 리뷰 조회 (분석을 시작하지 않음)")
    review.add_argument("url", metavar="PR_URL", help="연결된 저장소의 GitHub PR 주소 또는 번호")
    sqs_cost.pricing_options(analyze)
    result = commands.add_parser("result", parents=[common], help="분석 ID로 진행 상태와 결과 조회",
                                 description="DONE이면 판정과 근거를 반환합니다. PENDING 또는 RUNNING이면 같은 ID로 다시 조회하세요.")
    result.add_argument("id", type=int, metavar="ANALYSIS_ID", help="analyze 응답의 analysisId")
    sqs_cost.pricing_options(result)
    result.add_argument("--wait", type=int, default=0, metavar="SECONDS", help="조회 시 기다릴 시간 (0~60초, 기본 0초)")
    commands.add_parser("doctor", parents=[common], help="Git, 서버 연결과 로그인 상태 확인")
    commands.add_parser("projects", parents=[common], help="접근 가능한 프로젝트 목록")
    pulls = commands.add_parser("pulls", parents=[common], help="열린 PR 목록")
    pulls.add_argument("--repo", help="소유자/저장소")
    invariant = commands.add_parser("invariant", help="불변식 검증").add_subparsers(dest="operation", required=True)
    for operation, description in [
        ("status", "최근 결과 조회"), ("suggest", "코드와 테스트를 AI에 보내 검토용 후보 제안"),
        ("run", "샌드박스 게시글 작성자 ID 보존 검증 실행")
    ]:
        command = invariant.add_parser(operation, parents=[common], help=description, description=description)
        command.add_argument("url", metavar="PR_URL_OR_NUMBER")
        command.add_argument("--repo", help="소유자/저장소")
        if operation == "run":
            command.add_argument("--head", required=True, help="확인한 PR 커밋 SHA")
            command.add_argument("--rule", required=True, choices=["post-author-preserved-on-update"])
    for command in (review, analyze):
        command.add_argument("--repo", help="PR 번호 사용 시 소유자/저장소 지정")

    for command in (review, analyze, result):
        output = command.add_mutually_exclusive_group()
        output.add_argument("--chat", action="store_true", help="완료된 리뷰를 채팅용 마크다운으로 출력합니다.")
        output.add_argument("--pretty", action="store_true", help="보안 요약과 보고서 링크를 터미널용으로 출력합니다.")
    args = parser.parse_args()
    try:
        if args.command == "cost":
            print(json.dumps(sqs_cost.compare(args)))
            return 0
        origin_file = Path(__file__).with_name("api-origin.txt")
        default = origin_file.read_text(encoding="utf8").strip() if origin_file.is_file() else "http://localhost:8080"
        client = Client(os.environ.get("PRGUARD_API_URL", default))
        if args.command == "auth":
            data = client.login(not args.no_browser) if args.action == "login" else client.logout()
        elif args.command == "doctor":
            data = doctor(client)
        elif args.command == "projects":
            data = client.analysis_request("GET", "analyses/projects")
        elif args.command == "pulls":
            query = urlencode({"repository": repository(args.repo)})
            data = client.analysis_request("GET", "analyses/pulls?" + query)
        elif args.command == "invariant":
            payload = {"prUrl": pull_url(args.url, args.repo)}
            path = "analyses/invariants/" + args.operation
            if args.operation == "status":
                data = client.analysis_request("GET", path + "?" + urlencode(payload))
            else:
                if args.operation == "run":
                    payload.update(ruleId=args.rule, headSha=args.head)
                data = client.request("POST", path, payload, authenticated=True)
        elif args.command == "analyze":
            rate = sqs_cost.validate_pricing(args)
            data = client.analysis_request("POST", "analyses", {"prUrl": pull_url(args.url, args.repo)})
        elif args.command == "review":
            data = client.analysis_request("GET", "analyses/lookup?" + urlencode({"prUrl": pull_url(args.url, args.repo)}))
        else:
            if args.id <= 0 or not 0 <= args.wait <= 60:
                raise Failure("INVALID_ARGUMENT", "양수 ID와 0~60초 대기 시간을 지정하세요.")
            rate = sqs_cost.validate_pricing(args)
            data = client.result(args.id, args.wait)
        if args.command in {"result", "analyze"}:
            cost = data.get("sqsCost")
            if cost and cost.get("status") == "MEASURED" and args.monthly_runs is not None:
                cost["projection"] = sqs_cost.project(args, rate, cost["base"]["sample"]["requestUnits"],
                                                      cost["head"]["sample"]["requestUnits"])
            if cost and cost.get("status") in {"MEASURED", "NO_SENDS_OBSERVED"}:
                data["awsCost"] = sqs_cost.comparison(cost["base"]["sample"], cost["head"]["sample"], args,
                                                       cost.get("projection"))
            elif cost:
                data["awsCost"] = {"status": cost["status"]}
    except Failure as exc:
        print(json.dumps({"code": exc.code, "message": exc.args[0]}))
        if exc.code in {"AUTH_REQUIRED", "AUTH_DENIED", "AUTH_EXPIRED", "FORBIDDEN"}:
            return 3
        if exc.code in {"INVALID_ARGUMENT", "INVALID_PR_URL", "REPOSITORY_REQUIRED"}:
            return 2
        if exc.code in {"INVARIANT_DISABLED", "INVARIANT_ADAPTER_MISMATCH", "INVARIANT_NOT_EXECUTABLE"}:
            return 5
        return 4
    except (OSError, ValueError, KeyError, TypeError):
        print(json.dumps({"code": "CLI_ERROR", "message": "서버 응답 또는 로컬 설정을 확인하세요."}))
        return 4
    if args.command in {"review", "analyze", "result"}:
        review = data.get("review") if args.command == "review" else data
        if review and review.get("status") == "DONE":
            review["securitySummary"] = security_summary(review)
            review["costSummaryMarkdown"] = cost_table(review)
            review["chatSummaryMarkdown"] = chat_summary(review, data.get("title"), data.get("currentHeadSha"))
            if args.pretty and not args.json:
                print(terminal_summary(review, data.get("title"), data.get("currentHeadSha")))
                return 0
            if args.chat and not args.json:
                print(review["chatSummaryMarkdown"])
                return 0
        elif (args.pretty or args.chat) and not args.json:
            if not review:
                print("저장된 리뷰가 없습니다.")
            else:
                state = {"PENDING": "분석 대기", "RUNNING": "분석 중", "FAILED": "분석 실패",
                         "SUPERSEDED": "새 커밋으로 대체됨"}.get(review.get("status"), "상태 미확인")
                print(f"{state} · 분석 번호 {review.get('analysisId', '미확인')}")
            return 0
    print(json.dumps(data))
    return 0


if __name__ == "__main__":
    if not sys.stdout.isatty():
        sys.stdout.reconfigure(encoding="utf-8")
    sys.exit(main())
