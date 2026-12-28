"""Run a PR-link cost review through Spring, PostgreSQL, two Docker jobs and the CLI.

Requires Docker Desktop, Git, JDK 21, requests, a built API jar and runner image.
GitHub metadata and Git objects come from a local fixture. No GitHub/AWS writes.
"""
import argparse
from contextlib import ExitStack
from http.server import ThreadingHTTPServer
import json
import os
from pathlib import Path
import secrets
import shutil
import subprocess
import sys
import tempfile
import threading
import time
from uuid import uuid4

from desktop_flow import GitHub, SANDBOX, free_port, ready

ROOT = Path(__file__).resolve().parents[2]
URL = f"https://github.com/{SANDBOX}"


def run(*cmd, cwd=None, env=None):
    return subprocess.check_output(cmd, cwd=cwd, env=env, text=True, encoding="utf8").strip()


def fixture(tmp, static_only=False):
    repo = tmp / "app"
    repo.mkdir()
    git = lambda *args: run("git", "-c", "user.name=Cost test", "-c", "user.email=test@localhost",
                            "-c", "commit.gpgSign=false", *args, cwd=repo)
    git("init", "-q", "-b", "main")
    shutil.copytree(ROOT / "gradle" / "wrapper", repo / "gradle" / "wrapper")
    shutil.copy(ROOT / "gradlew", repo)
    (repo / "settings.gradle").write_text("rootProject.name='sqs-order'\n")
    (repo / "build.gradle").write_text("""
plugins { id 'application' }
repositories { mavenCentral() }
dependencies {
    implementation 'software.amazon.awssdk:sqs:2.31.77'
    implementation 'software.amazon.awssdk:s3:2.31.77'
    implementation 'software.amazon.awssdk:lambda:2.31.77'
    testImplementation 'junit:junit:4.13.2'
}
application { mainClass = 'OrderPublisher' }
""")
    scenario = repo / ".prguard/aws-cost-scenario"
    if not static_only:
        scenario.mkdir(parents=True)
        (scenario / "run.sh").write_text("exec bash ./gradlew -q --offline --no-daemon run\n", newline="\n")
    src = repo / "src/main/java"
    src.mkdir(parents=True)
    test = repo / "src/test/java"
    test.mkdir(parents=True)
    (test / "PublisherTest.java").write_text("""
import org.junit.Test;
import static org.junit.Assert.assertFalse;
public class PublisherTest {
    @Test public void orderHasBody() { assertFalse(OrderPublisher.body().isEmpty()); }
}
""")
    publisher = """
import java.net.URI;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.core.SdkBytes;
public class OrderPublisher {
    static String body() { return "x".repeat(SIZE); }
    public static void main(String[] args) {
        try (var client = SqsClient.builder()
                .endpointOverride(URI.create(System.getenv("AWS_ENDPOINT_URL_SQS"))).build()) {
            client.sendMessage(b -> b.queueUrl(System.getenv("PRGUARD_SQS_QUEUE_URL")).messageBody(body()));
        }
        try (var s3 = S3Client.builder().forcePathStyle(true)
                     .endpointOverride(URI.create(System.getenv("AWS_ENDPOINT_URL_S3"))).build();
             var functions = LambdaClient.builder()
                     .endpointOverride(URI.create(System.getenv("AWS_ENDPOINT_URL_LAMBDA"))).build()) {
            for (int i = 0; i < (body().length() > 65536 ? 2 : 1); i++) {
                String key = "order-" + i;
                s3.putObject(b -> b.bucket("orders").key(key), RequestBody.fromString(body()));
                functions.invoke(b -> b.functionName("notify").payload(SdkBytes.fromUtf8String("{}")));
            }
        }
    }
}
"""
    for size in (65536, 65537):
        (src / "OrderPublisher.java").write_text(publisher.replace("SIZE", str(size)))
        if size == 65537:
            (repo / "secrets.py").write_text("import boto3\nsecrets = boto3.client('secretsmanager')\n"
                                           "def load():\n    return secrets.get_secret_value(SecretId='orders')\n")
            if static_only:
                with (repo / "secrets.py").open("a", encoding="utf8") as out:
                    out.write("def discover():\n    return boto3.client('servicediscovery').discover_instances(**params)\n"
                              "def publish():\n    return boto3.client('kinesis').put_record(**event)\n")
        git("add", ".")
        git("commit", "-qm", f"Send {size} bytes")
        if size == 65536:
            base = git("rev-parse", "HEAD")
            git("checkout", "-qb", "feature")
    head = git("rev-parse", "HEAD")
    git("update-ref", "refs/pull/7/head", head)
    run("git", "clone", "-q", "--mirror", str(repo), str(tmp / "app.git"))
    return base, head


def verify(args, tmp, stack):
    base, head = fixture(tmp, args.static_only)
    api_port, git_port = free_port(), free_port()
    api = f"http://127.0.0.1:{api_port}"
    class Metadata(GitHub):
        def do_GET(self):
            prefix = "/repos/" + SANDBOX
            pull = {"number": 7, "state": "open", "title": "Expand order payload", "body": "",
                    "user": {"login": "fixture"}, "html_url": URL + "/pull/7",
                    "head": {"sha": head, "ref": "feature"}, "base": {"sha": base, "ref": "main"}}
            values = {prefix: {"name": SANDBOX.split("/")[1], "owner": {"login": SANDBOX.split("/")[0]},
                               "private": False, "size": 32, "default_branch": "main"},
                      prefix + "/pulls": [pull], prefix + "/pulls/7": pull,
                      prefix + "/pulls/7/commits": [], prefix + "/pulls/7/files": [
                          {"filename": "src/main/java/OrderPublisher.java", "status": "modified",
                           "additions": 1, "deletions": 1, "patch": "@@ -4 +4 @@\n-65536\n+65537"},
                          {"filename": "secrets.py", "status": "added", "additions": 4, "deletions": 0}]}
            key = self.path.split("?")[0]
            self.reply(values.get(key, {}), 200 if key in values else 404)

    github = ThreadingHTTPServer(("127.0.0.1", 0), Metadata)
    threading.Thread(target=github.serve_forever, daemon=True).start()
    stack.callback(github.server_close)
    stack.callback(github.shutdown)

    def start(cmd, env=None):
        proc = subprocess.Popen(cmd, env=env)
        def stop():
            proc.terminate()
            try:
                proc.wait(timeout=10)
            except subprocess.TimeoutExpired:
                proc.kill()
                proc.wait()
        stack.callback(stop)
        return proc

    daemon = Path(run("git", "--exec-path")) / ("git-daemon.exe" if os.name == "nt" else "git-daemon")
    start([str(daemon), "--listen=127.0.0.1", f"--port={git_port}", "--export-all", f"--base-path={tmp}", str(tmp)])
    # Both runner jobs fetch from an immutable mirror baked into this test-only image.
    ctx = tmp / "docker"
    ctx.mkdir()
    shutil.copytree(tmp / "app.git", ctx / "fixture.git")
    (ctx / "Dockerfile").write_text(f"FROM {args.image}\nCOPY --chown=1000:1000 fixture.git /opt/fixture.git\n"
                                    f"ENV GIT_CONFIG_COUNT=1 GIT_CONFIG_KEY_0=url.file:///opt/fixture.git.insteadOf GIT_CONFIG_VALUE_0={URL}.git\n")
    image = "prguard-sqs-fixture:" + uuid4().hex[:12]
    run("docker", "build", "-q", "-t", image, str(ctx))
    stack.callback(subprocess.run, ["docker", "image", "rm", image], stdout=subprocess.DEVNULL)
    password = secrets.token_hex(16)
    pg = run("docker", "run", "--rm", "-d", "-p", "127.0.0.1::5432", "-e", "POSTGRES_DB=prguard",
             "-e", "POSTGRES_PASSWORD=" + password, "postgres:16-alpine")
    stack.callback(subprocess.run, ["docker", "stop", pg], stdout=subprocess.DEVNULL)
    pgport = run("docker", "port", pg, "5432/tcp").split(":")[-1]
    env = {**os.environ, "PORT": str(api_port), "PGHOST": "127.0.0.1", "PGPORT": pgport, "PGUSER": "postgres",
           "PGDATABASE": "prguard", "PGPASSWORD": password, "API_TOKEN": secrets.token_hex(20),
           "PRGUARD_AGENT_PUBLICSANDBOX": "true", "PRGUARD_GITHUB_APIURL": f"http://127.0.0.1:{github.server_port}",
           "WORKSPACE_DIR": str(tmp / "work"), "GIT_CONFIG_COUNT": "1",
           "GIT_CONFIG_KEY_0": f"url.git://127.0.0.1:{git_port}/app.git.insteadOf", "GIT_CONFIG_VALUE_0": URL + ".git",
           "EXEC_IMAGE": image, "EXEC_RUNNER": "docker", "EXEC_CALLBACK_URL": f"http://host.docker.internal:{api_port}",
           "EXEC_TEST_SELECTION": "off", "EXEC_MUTATION": "false", "EVIDENCE_ENABLED": "false",
           "SEMGREP_ENABLED": "false", "SONAR_ENABLED": "false", "GITHUB_COMMENT_ENABLED": "false",
           "OPENAI_API_KEY": "", "GITHUB_TOKEN": "", "POLL_INTERVAL": "PT24H"}
    proc = start([args.java, "-jar", str(args.jar.resolve())], env)
    ready(api + "/actuator/health", proc)
    run("docker", "exec", pg, "psql", "-U", "postgres", "-d", "prguard", "-v", "ON_ERROR_STOP=1", "-c",
        "SELECT setval('test_runs_id_seq', 100000 + (random()*10000000)::int); "
        "INSERT INTO projects(owner,name,html_url,default_branch,comment_enabled,exec_enabled) "
        f"VALUES ('{SANDBOX.split('/')[0]}','{SANDBOX.split('/')[1]}','{URL}','main',false,{str(not args.static_only).lower()})")
    def cli(*cmd):
        return json.loads(run(sys.executable, str(ROOT / "cli/prguard.py"), *cmd, "--json",
                              env={**os.environ, "PRGUARD_API_URL": api}))
    report = cli("analyze", URL + "/pull/7")
    deadline = time.monotonic() + 900
    while report["status"] in ("PENDING", "RUNNING") and time.monotonic() < deadline:
        report = cli("result", str(report["analysisId"]), "--wait", "20", "--monthly-runs", "1000000",
                     "--region", "ap-northeast-2", "--offline-prices")
    assert report["status"] == "DONE", report
    row = next(i for i in report["costReview"]["items"] if i["change"]["service"] == "secretsmanager")
    assert row["monthlyDeltaUsd"] == 5 and row["change"]["evidence"] == ["head secrets.py:4"]
    assert "[상세 보고서](" + report["reportUrl"] + ")" in report["costSummaryMarkdown"]
    print(report["costSummaryMarkdown"], flush=True)
    if args.static_only:
        assert len(report["costReview"]["items"]) == 3
        items = {i["change"]["service"]: i for i in report["costReview"]["items"]}
        assert items["servicediscovery"]["monthlyDeltaUsd"] == 1
        assert "AWSCloudMap" in items["servicediscovery"]["pricing"]["url"]
        assert items["kinesis"]["monthlyDeltaUsd"] is None
        assert "레코드별 크기" in items["kinesis"]["pricing"]["needed"]
        chat = report["chatSummaryMarkdown"]
        assert chat.startswith("**PR #7")
        assert any("AWS · Cloud Map" in line and "+$1.00" in line for line in chat.splitlines())
        assert any("AWS · Kinesis" in line and "레코드별 크기" in line for line in chat.splitlines())
        assert chat.splitlines()[-1] == "[상세 보고서](" + report["reportUrl"] + ")"
        if args.output:
            args.output.write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf8")
        return
    cost = report.get("sqsCost") or {}
    print(json.dumps(cost, indent=2), flush=True)
    assert report["headSha"] == head and cost.get("status") == "MEASURED", report
    assert cost["base"]["sha"] == base and cost["head"]["sha"] == head
    assert cost["base"]["sample"]["payloadBytes"] == 65536
    assert cost["head"]["sample"]["payloadBytes"] == 65537
    assert cost["deltaUnitsPerScenario"] == 1 and cost["projection"]["monthlyDeltaUSD"] == "0.40"
    assert cost["projection"]["engine"] == "CloudCostTree"
    assert cost["projection"]["engineVersion"] == "v0.2.50"
    aws = report["awsCost"]
    assert aws["services"]["S3"]["perScenario"]["s3Put"] == {"base": 1, "head": 2, "delta": 1}
    assert aws["services"]["Lambda"]["perScenario"]["lambdaSync"] == {"base": 1, "head": 2, "delta": 1}
    from decimal import Decimal
    assert Decimal(aws["monthlyDeltaUSDForCoveredCharges"]) == Decimal("5.10")
    print(json.dumps(aws, indent=2), flush=True)
    if args.output:
        args.output.write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf8")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--static-only", action="store_true", help="Verify a PR with no registered scenario or test execution")
    parser.add_argument("--output", type=Path, help="Save the verified CLI result")
    parser.add_argument("--java", default="java")
    parser.add_argument("--jar", type=Path, default=ROOT / "build/libs/app.jar")
    parser.add_argument("--image", default="prguard-sqs-runner:verify")
    with tempfile.TemporaryDirectory() as tmp, ExitStack() as stack:
        verify(parser.parse_args(), Path(tmp), stack)
