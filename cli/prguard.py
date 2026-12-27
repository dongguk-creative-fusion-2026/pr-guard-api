import argparse
import json
import os
from pathlib import Path
import sys
import time
from urllib.error import HTTPError, URLError
from urllib.parse import urlsplit
from urllib.request import build_opener, HTTPRedirectHandler, Request
import webbrowser

from credentials import Credentials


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
        url = checked_url(origin)
        if url.path not in {"", "/"} or url.query or url.fragment:
            raise Failure("INVALID_URL", "API 서버의 기본 주소를 설정하세요.")
        self.origin = url.scheme + "://" + url.netloc
        self.store = Credentials(self.origin)
        self.http = build_opener(NoRedirect())

    def request(self, method, path, data=None, authenticated=False):
        headers = {"Content-Type": "application/json"}
        if authenticated:
            token = self.store.get("access")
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
                self.store.delete("access")
            raise Failure(code, body.get("message", f"HTTP {exc.code}")) from exc
        except (URLError, TimeoutError) as exc:
            raise Failure("UNREACHABLE", "PR Guard 서버에 연결할 수 없습니다.") from exc

    def login(self, open_browser):
        if self.store.get("access"):
            return {"status": "AUTHENTICATED"}
        pending = json.loads(self.store.get("pending") or "{}")
        opened = False
        if pending and pending["expiresAt"] <= time.time():
            self.store.delete("pending")
            raise Failure("AUTH_EXPIRED", "승인 시간이 지났습니다. 로그인을 다시 시작하세요.")
        if not pending:
            pending = self.request("POST", "auth/device")
            checked_url(pending["verificationUrl"])
            pending["expiresAt"] = time.time() + pending["expiresIn"]
            self.store.set("pending", json.dumps(pending))
            if open_browser:
                opened = webbrowser.open(pending["verificationUrl"])
        else:
            try:
                session = self.request("POST", "auth/token", {"deviceCode": pending["deviceCode"]})
            except Failure as exc:
                if exc.code != "AUTH_PENDING":
                    if exc.code in {"AUTH_EXPIRED", "AUTH_DENIED"}:
                        self.store.delete("pending")
                    raise
            else:
                self.store.set("access", session["accessToken"])
                self.store.delete("pending")
                return {"status": "AUTHENTICATED"}
        return {"status": "AUTH_PENDING", "userCode": pending["userCode"], "verificationUrl": pending["verificationUrl"],
                "browserOpened": opened, "pollAfterSeconds": 5}

    def logout(self):
        if self.store.get("access"):
            try:
                self.request("DELETE", "auth/session", authenticated=True)
            except Failure as exc:
                if exc.code != "AUTH_REQUIRED":
                    raise
        self.store.delete("access")
        self.store.delete("pending")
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


def main():
    parser = argparse.ArgumentParser(prog="prguard")
    commands = parser.add_subparsers(dest="command", required=True)
    auth = commands.add_parser("auth").add_subparsers(dest="action", required=True)
    auth.add_parser("login").add_argument("--no-browser", action="store_true")
    auth.add_parser("logout")
    commands.add_parser("analyze").add_argument("url")
    result = commands.add_parser("result")
    result.add_argument("id", type=int)
    result.add_argument("--wait", type=int, default=0)
    args = parser.parse_args([arg for arg in sys.argv[1:] if arg != "--json"])
    try:
        origin_file = Path(__file__).with_name("api-origin.txt")
        default = origin_file.read_text(encoding="utf8").strip() if origin_file.is_file() else "http://localhost:8080"
        client = Client(os.environ.get("PRGUARD_API_URL", default))
        if args.command == "auth":
            data = client.login(not args.no_browser) if args.action == "login" else client.logout()
        elif args.command == "analyze":
            data = client.analysis_request("POST", "analyses", {"prUrl": args.url})
        else:
            if args.id <= 0 or not 0 <= args.wait <= 60:
                raise Failure("INVALID_ARGUMENT", "양수 ID와 0~60초 대기 시간을 지정하세요.")
            data = client.result(args.id, args.wait)
    except (Failure, OSError, ValueError) as exc:
        print(json.dumps({"code": getattr(exc, "code", "CLI_ERROR"), "message": str(exc)}))
        return 1
    print(json.dumps(data))
    return 0


if __name__ == "__main__":
    sys.exit(main())
