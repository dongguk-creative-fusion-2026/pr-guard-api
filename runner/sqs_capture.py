"""Measure standard SQS SendMessage requests at a loopback endpoint."""
import argparse
import base64
from collections import Counter
from contextlib import contextmanager
from hashlib import md5
from http.server import BaseHTTPRequestHandler, HTTPServer
import json
import os
from pathlib import Path
import signal
import subprocess
import sys
from threading import Thread
from uuid import uuid4
from aws_capture import aws_endpoint, empty_usage


CHUNK = 65536


def message_size_and_digest(message):
    body = message["MessageBody"].encode("utf-8")
    if not body:
        raise ValueError("empty MessageBody")
    size = len(body)
    attributes = message.get("MessageAttributes", {})
    digest = md5()
    for name in sorted(attributes):
        attr = attributes[name]
        kind = attr["DataType"]
        logical = kind.split(".")[0]
        if logical not in {"Binary", "Number", "String"}:
            raise ValueError("invalid attribute type")
        binary = logical == "Binary"
        value = (base64.b64decode(attr["BinaryValue"], validate=True) if binary
                 else attr["StringValue"].encode("utf-8"))
        for part in (name.encode("utf-8"), kind.encode("utf-8"), value):
            size += len(part)
        # SQS attribute checksum uses length prefixes and a transport type byte.
        for part in (name.encode("utf-8"), kind.encode("utf-8")):
            digest.update(len(part).to_bytes(4, "big") + part)
        digest.update(bytes([2 if binary else 1]) + len(value).to_bytes(4, "big") + value)
    if size > 1048576:
        raise ValueError("message exceeds 1 MiB")
    reply = {"MessageId": str(uuid4()), "MD5OfMessageBody": md5(body).hexdigest()}
    if attributes:
        reply["MD5OfMessageAttributes"] = digest.hexdigest()
    return size, reply


@contextmanager
def recorder():
    sizes = Counter()
    errors = []

    class Handler(BaseHTTPRequestHandler):
        timeout = 5

        def log_message(self, *args):
            pass

        def do_POST(self):
            try:
                if self.headers.get("X-Amz-Target") != "AmazonSQS.SendMessage":
                    raise ValueError("only SQS JSON SendMessage is supported")
                length = int(self.headers.get("Content-Length", 0))
                if not 0 < length <= 8 * 1048576:
                    raise ValueError("invalid request size")
                message = json.loads(self.rfile.read(length))
                if message.get("MessageGroupId") or message.get("QueueUrl", "").endswith(".fifo"):
                    raise ValueError("only standard queues without message groups are supported")
                size, reply = message_size_and_digest(message)
                sizes[size] += 1
                status = 200
            except (AttributeError, KeyError, TypeError, ValueError) as exc:
                errors.append(str(exc))
                reply = {"__type": "UnsupportedOperation", "message": "Unsupported SQS cost sample"}
                status = 400
            data = json.dumps(reply).encode()
            self.send_response(status)
            self.send_header("Content-Type", "application/x-amz-json-1.0")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)

    with HTTPServer(("127.0.0.1", 0), Handler) as server:
        thread = Thread(target=server.serve_forever, kwargs={"poll_interval": 0.05}, daemon=True)
        thread.start()
        try:
            yield f"http://127.0.0.1:{server.server_port}", sizes
        finally:
            server.shutdown()
            thread.join()
        if errors:
            raise ValueError(errors[0])


def summarize(sizes):
    return {"sendCalls": sum(sizes.values()),
            "payloadBytes": sum(size * count for size, count in sizes.items()),
            "requestUnits": sum(((size + CHUNK - 1) // CHUNK) * count for size, count in sizes.items()),
            "payloadHistogram": [{"bytes": size, "calls": sizes[size]} for size in sorted(sizes)]}


def scenario_path(directory):
    generic = ".prguard/aws-cost-scenario"
    return generic if (Path(directory) / generic / "run.sh").is_file() else ".prguard/sqs-scenario"


def capture(directory, command, timeout=180):
    usage = empty_usage()
    config = Path(directory) / scenario_path(directory) / "fixtures.json"
    fixture = json.loads(config.read_text(encoding="utf8")) if config.is_file() else {}
    if (not isinstance(fixture, dict) or not isinstance(fixture.get("lambdaResponses", {}), dict)
            or not isinstance(fixture.get("s3Objects", {}), dict)
            or not all(isinstance(v, str) for v in fixture.get("s3Objects", {}).values())):
        raise ValueError("fixtures.json must contain s3Objects (UTF-8 strings) and/or lambdaResponses (JSON)")
    with recorder() as (endpoint, sizes), aws_endpoint("s3", usage, fixture) as s3, aws_endpoint("lambda", usage, fixture) as fn:
        env = {key: value for key, value in os.environ.items()
               if not key.startswith("AWS_") and key not in {"RUN_TOKEN", "CALLBACK_URL", "JAVA_TOOL_OPTIONS"}}
        env.update(AWS_ACCESS_KEY_ID="scenario", AWS_SECRET_ACCESS_KEY="scenario",
                   AWS_REGION="us-east-1", AWS_DEFAULT_REGION="us-east-1",
                   AWS_EC2_METADATA_DISABLED="true", AWS_ENDPOINT_URL_SQS=endpoint,
                   PRGUARD_SQS_QUEUE_URL=endpoint + "/000000000000/scenario",
                   AWS_ENDPOINT_URL_S3=s3, AWS_ENDPOINT_URL_LAMBDA=fn)
        # Keep stdout exclusively for the final machine-readable report.
        with subprocess.Popen(command, cwd=directory, env=env, stdout=sys.stderr,
                              start_new_session=os.name == "posix") as process:
            try:
                code = process.wait(timeout=timeout)
            except (subprocess.TimeoutExpired, KeyboardInterrupt) as exc:
                if os.name == "posix":
                    try:
                        os.killpg(process.pid, signal.SIGKILL)
                    except ProcessLookupError:
                        pass
                else:
                    subprocess.run(["taskkill", "/PID", str(process.pid), "/T", "/F"],
                                   stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
                    process.kill()
                if isinstance(exc, KeyboardInterrupt):
                    raise
                raise ValueError(f"scenario timed out after {timeout}s") from exc
        if code:
            raise ValueError(f"scenario exited with code {code}")
    return {**summarize(sizes), "awsUsage": usage}


def runner_sample(repo):
    scenario = scenario_path(repo)
    tree = subprocess.check_output(["git", "-C", str(repo), "rev-parse", "HEAD:" + scenario],
                                   text=True).strip()
    try:
        measured = capture(repo, ["bash", scenario + "/run.sh"])
        return {"status": "CAPTURED", "scenarioTree": tree, "sendCalls": measured["sendCalls"],
                "payloadBytes": measured["payloadBytes"], "requestUnits": measured["requestUnits"],
                "awsUsage": measured["awsUsage"]}
    except (OSError, ValueError):
        return {"status": "SCENARIO_FAILED", "scenarioTree": tree}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("repo", type=Path)
    print(json.dumps(runner_sample(parser.parse_args().repo)))
