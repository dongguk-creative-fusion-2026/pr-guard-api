"""Local integration test. Requires built API jar, built Next app, CLI, Docker, requests."""
import argparse
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import secrets
import socket
import subprocess
import tempfile
import threading
import time
from urllib.parse import parse_qs, urlsplit

import requests


class GitHub(BaseHTTPRequestHandler):
    sha = "a" * 40

    def log_message(self, *args):
        pass

    def do_GET(self):
        path = urlsplit(self.path).path
        pull = {"number": 7, "state": "open", "title": "Change onboarding", "body": "Local fixture",
                "user": {"login": "member"}, "html_url": "https://github.com/fixture/app/pull/7",
                "head": {"sha": type(self).sha, "ref": "feature"}, "base": {"sha": "c" * 40, "ref": "main"}}
        payloads = {"/repos/fixture/app/pulls/7": pull, "/repos/fixture/app/pulls": [pull],
                    "/repos/fixture/app/pulls/7/files": [], "/repos/fixture/app/pulls/7/commits": [],
                    "/repos/fixture/app": {"name": "app", "owner": {"login": "fixture"}, "size": 9999999},
                    "/user": {"id": 42}}
        self.reply(payloads.get(path), 200 if path in payloads else 404)

    def do_POST(self):
        body = json.loads(self.rfile.read(int(self.headers.get("Content-Length", 0))))
        if self.path == "/login/oauth/access_token" and body.get("code") == "fixture" and body.get("code_verifier"):
            self.reply({"access_token": "local-fixture-token"}, 200)
        else:
            self.reply({}, 400)

    def reply(self, data, status):
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.end_headers()
        self.wfile.write(json.dumps(data).encode())


def free_port():
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


def ready(url, process):
    for _ in range(120):
        if process.poll() is not None:
            raise RuntimeError(f"process exited before {url} was ready")
        try:
            if requests.get(url, timeout=2).status_code < 500:
                return
        except requests.ConnectionError:
            pass
        time.sleep(0.5)
    raise RuntimeError(f"timeout waiting for {url}")


def check(args, tmp, stack):
    api_port, web_port = free_port(), free_port()
    api, web = f"http://127.0.0.1:{api_port}", f"http://127.0.0.1:{web_port}"
    github = ThreadingHTTPServer(("127.0.0.1", 0), GitHub)
    threading.Thread(target=github.serve_forever, daemon=True).start()
    stack.callback(github.server_close)
    stack.callback(github.shutdown)
    fixture = f"http://127.0.0.1:{github.server_port}"
    password, server_token = secrets.token_hex(20), secrets.token_hex(32)
    container = subprocess.check_output(["docker", "run", "--rm", "-d", "-p", "127.0.0.1::5432",
        "-e", "POSTGRES_PASSWORD=" + password, "-e", "POSTGRES_DB=prguard", "postgres:16-alpine"], text=True).strip()
    stack.callback(subprocess.run, ["docker", "stop", container], stdout=subprocess.DEVNULL)
    pgport = subprocess.check_output(["docker", "port", container, "5432/tcp"], text=True).strip().split(":")[-1]

    def sql(statement):
        return subprocess.check_output(["docker", "exec", container, "psql", "-v", "ON_ERROR_STOP=1",
                                        "-U", "postgres", "-d", "prguard", "-Atc", statement], text=True).strip()

    def start(command, env, cwd=None):
        log = stack.enter_context((tmp / f"{len(command)}-{env.get('PORT')}.log").open("w+", encoding="utf8"))
        proc = subprocess.Popen(command, env={**os.environ, **env}, cwd=cwd, stdout=log, stderr=subprocess.STDOUT)
        def stop():
            proc.terminate()
            try:
                proc.wait(6)
            except subprocess.TimeoutExpired:
                proc.kill()
                proc.wait()
        stack.callback(stop)
        return proc

    api_proc = start([args.java, "-jar", str(args.jar.resolve())], {
        "PGHOST": "127.0.0.1", "PGPORT": pgport, "PGUSER": "postgres", "PGPASSWORD": password,
        "PGDATABASE": "prguard", "PORT": str(api_port), "SERVER_ADDRESS": "127.0.0.1",
        "API_TOKEN": server_token, "WEB_URL": web, "PRGUARD_GITHUB_APIURL": fixture,
        "OPENAI_API_KEY": "", "GITHUB_TOKEN": "", "GITHUB_COMMENT_ENABLED": "false",
        "SONAR_ENABLED": "false", "GUARDDOG_ENABLED": "false"})
    ready(api + "/actuator/health", api_proc)
    sql("INSERT INTO projects(owner,name,html_url,default_branch,comment_enabled,exec_enabled) "
        "VALUES ('fixture','app','https://github.com/fixture/app','main',false,false);"
        "INSERT INTO agent_project_members VALUES (42,1)")
    # Redirect only GitHub OAuth calls in this test process to a loopback provider.
    preload = tmp / "oauth-fixture.cjs"
    preload.write_text("""
const original = globalThis.fetch;
globalThis.fetch = (input, init) => {
  const url = new URL(typeof input === 'string' ? input : input.url ?? input);
  if (url.hostname === 'github.com' || url.hostname === 'api.github.com') {
    return original(process.env.TEST_PROVIDER + url.pathname, init);
  }
  return original(input, init);
};
""", encoding="utf8")
    web_proc = start(["node", "--require", str(preload), "node_modules/next/dist/bin/next", "start",
                      "-p", str(web_port), "-H", "127.0.0.1"], {
        "PORT": str(web_port), "AGENT_WEB_URL": web, "API_BASE_URL": api, "API_TOKEN": server_token,
        "AGENT_GITHUB_CLIENT_ID": "fixture", "AGENT_GITHUB_CLIENT_SECRET": "fixture",
        "TEST_PROVIDER": fixture}, args.web.resolve())
    ready(web + "/agent/connect", web_proc)
    assert requests.get(web + "/").status_code == 401
    assert requests.post(api + "/api/agent-internal/approve", json={"userCode": "A"*16, "githubUserId": 42}).status_code == 401

    def cli(*command):
        launcher = ["pwsh", "-NoProfile", "-File"] if args.cli.suffix == ".ps1" else []
        p = subprocess.run([*launcher, str(args.cli.resolve()), *command, "--json"], capture_output=True, encoding="utf8",
                           env={**os.environ, "PRGUARD_API_URL": api}, timeout=45)
        return json.loads(p.stdout)

    link = "https://github.com/fixture/app/pull/7"
    assert cli("analyze", link)["code"] == "AUTH_REQUIRED"
    stack.callback(cli, "auth", "logout")
    pending = cli("auth", "login", "--no-browser")
    assert pending["status"] == "AUTH_PENDING" and "deviceCode" not in pending
    assert cli("auth", "login", "--no-browser")["userCode"] == pending["userCode"]
    browser = requests.Session()
    assert pending["userCode"] in browser.get(pending["verificationUrl"]).text
    start_url = web + "/agent/oauth/start"
    redirect = browser.post(start_url, data={"code": pending["userCode"]}, headers={"Origin": web}, allow_redirects=False)
    assert redirect.status_code == 303, redirect.status_code
    state = parse_qs(urlsplit(redirect.headers["Location"]).query)["state"][0]
    callback = web + "/agent/oauth/callback"
    assert browser.get(callback, params={"code": "fixture", "state": "bad"}).status_code == 400
    approved = browser.get(callback, params={"code": "fixture", "state": state})
    assert approved.ok, (approved.status_code, approved.text)
    assert cli("auth", "login") == {"status": "AUTHENTICATED"}
    assert cli("analyze", "https://example.org/fixture/app/pull/7")["code"] == "INVALID_PR_URL"
    assert cli("analyze", "https://github.com/fixture/missing/pull/7")["code"] == "PROJECT_NOT_CONNECTED"
    with ThreadPoolExecutor(max_workers=6) as pool:
        copies = list(pool.map(lambda _: cli("analyze", link), range(6)))
    ids = {r["analysisId"] for r in copies}
    assert len(ids) == 1, copies
    first = ids.pop()
    result = cli("result", str(first), "--wait", "20")
    assert result["status"] == "DONE", result
    assert cli("analyze", link)["analysisId"] == first
    assert result["headSha"][:7] in browser.get(result["reportUrl"]).text
    GitHub.sha = "b" * 40
    second = cli("analyze", link)
    assert second["analysisId"] != first and second["headSha"] == GitHub.sha
    assert cli("result", str(second["analysisId"]), "--wait", "20")["status"] == "DONE"
    assert sql("SELECT count(*) FROM reviews") == "2"
    sql("DELETE FROM agent_project_members")
    assert cli("analyze", link)["code"] == "FORBIDDEN"
    assert cli("result", str(first))["code"] == "FORBIDDEN"
    assert result["headSha"][:7] not in browser.get(result["reportUrl"]).text
    sql("INSERT INTO agent_project_members VALUES (42,1)")
    assert cli("auth", "logout")["status"] == "SIGNED_OUT"
    assert cli("result", str(first))["code"] == "AUTH_REQUIRED"
    assert result["headSha"][:7] not in browser.get(result["reportUrl"]).text
    pending = cli("auth", "login", "--no-browser")
    redirect = browser.post(start_url, data={"code": pending["userCode"]}, headers={"Origin": web}, allow_redirects=False)
    state = parse_qs(urlsplit(redirect.headers["Location"]).query)["state"][0]
    assert browser.get(callback, params={"error": "access_denied", "state": state}).ok
    assert cli("auth", "login", "--no-browser")["code"] == "AUTH_DENIED"
    print("PASS: browser approval, native credential store, 6 concurrent requests, completed review reuse, new head, report access, revocation, logout")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--java", default="java")
    for name in ("jar", "web", "cli"):
        parser.add_argument("--" + name, type=Path, required=True)
    with tempfile.TemporaryDirectory() as directory, ExitStack() as stack:
        try:
            check(parser.parse_args(), Path(directory), stack)
        except Exception:
            for path in Path(directory).glob("*.log"):
                print(path.read_text(errors="replace")[-3500:])
            raise
