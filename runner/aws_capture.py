"""Loopback fixtures for S3 Standard objects and Lambda Invoke."""
from contextlib import contextmanager
from hashlib import md5
from http.server import BaseHTTPRequestHandler, HTTPServer
import json
from io import BytesIO
from threading import Thread
from urllib.parse import parse_qs, unquote, urlsplit


def read_chunks(stream, limit):
    payload = bytearray()
    while True:
        line = stream.readline(2048)
        if not line.endswith(b"\r\n"):
            raise ValueError("invalid chunk header")
        size = int(line.split(b";", 1)[0].strip(), 16)
        if size < 0 or size > limit - len(payload):
            raise ValueError("object exceeds fixture limit")
        if size == 0:
            return bytes(payload)
        data = stream.read(size)
        if len(data) != size or stream.read(2) != b"\r\n":
            raise ValueError("incomplete chunk")
        payload.extend(data)


def empty_usage():
    return dict(s3Put=0, s3Get=0, s3Head=0, s3UploadedBytes=0, s3NewObjectBytes=0,
                lambdaSync=0, lambdaAsync=0, lambdaRequestUnits=0)


@contextmanager
def aws_endpoint(service, usage, fixture):
    objects = {key: value.encode("utf8") for key, value in fixture.get("s3Objects", {}).items()}
    existing = set(objects)
    errors = []

    class Handler(BaseHTTPRequestHandler):
        timeout = 5

        def log_message(self, *args):
            pass

        def handle_request(self):
            try:
                target = urlsplit(self.path)
                key = unquote(target.path.lstrip("/"))
                query = parse_qs(target.query, keep_blank_values=True)
                length = int(self.headers.get("Content-Length", 0))
                limit = 32 * 1024 ** 2
                if not 0 <= length <= limit:
                    raise ValueError("fixture payload exceeds 32 MiB")
                body = (read_chunks(self.rfile, limit) if self.headers.get("Transfer-Encoding", "").lower() == "chunked"
                        else self.rfile.read(length))
                if "aws-chunked" in self.headers.get("Content-Encoding", "").lower():
                    body = read_chunks(BytesIO(body), limit)
                    if len(body) != int(self.headers.get("x-amz-decoded-content-length", -1)):
                        raise ValueError("S3 decoded content length mismatch")
                result, status, headers = b"", 200, {}
                if service == "s3":
                    if (set(query) - {"x-id"} or not key.partition("/")[2]
                            or self.headers.get("x-amz-storage-class", "STANDARD") != "STANDARD"
                            or self.headers.get("x-amz-copy-source") or self.headers.get("Range")):
                        raise ValueError("expected a path-style, single-part Standard object operation")
                    if self.command == "PUT":
                        if sum(map(len, objects.values())) - len(objects.get(key, b"")) + len(body) > 64 * 1024**2:
                            raise ValueError("S3 fixture exceeds 64 MiB")
                        if key not in existing:
                            usage["s3NewObjectBytes"] += len(body) - len(objects.get(key, b""))
                        objects[key] = body
                        usage["s3Put"] += 1
                        usage["s3UploadedBytes"] += len(body)
                    elif self.command in {"GET", "HEAD"}:
                        if key not in objects:
                            raise ValueError("S3 object absent from scenario fixture")
                        usage["s3Get" if self.command == "GET" else "s3Head"] += 1
                        result = objects[key]
                    else:
                        raise ValueError("unsupported S3 operation")
                    headers["ETag"] = '"' + md5(objects[key]).hexdigest() + '"'
                else:
                    parts = target.path.strip("/").split("/")
                    if self.command != "POST" or len(parts) != 4 or parts[:2] != ["2015-03-31", "functions"] or parts[3] != "invocations":
                        raise ValueError("expected Lambda Invoke")
                    mode = self.headers.get("X-Amz-Invocation-Type", "RequestResponse")
                    if mode == "Event" and length <= 1048576:
                        usage["lambdaAsync"] += 1
                        usage["lambdaRequestUnits"] += 1 + (max(0, length - 262144) + 65535) // 65536
                        status = 202
                    elif mode == "RequestResponse" and length <= 6 * 1048576:
                        usage["lambdaSync"] += 1
                        usage["lambdaRequestUnits"] += 1
                        value = fixture.get("lambdaResponses", {}).get(unquote(parts[2]), {})
                        result = json.dumps(value).encode()
                    else:
                        raise ValueError("unsupported Lambda invocation mode or payload size")
                self.send_response(status)
                for name, value in headers.items():
                    self.send_header(name, value)
                self.send_header("Content-Length", str(len(result)))
                self.end_headers()
                if self.command != "HEAD":
                    self.wfile.write(result)
            except (ValueError, OSError) as exc:
                errors.append(str(exc))
                self.send_error(400)

        do_PUT = do_GET = do_HEAD = do_POST = do_DELETE = do_PATCH = handle_request

    with HTTPServer(("127.0.0.1", 0), Handler) as server:
        thread = Thread(target=server.serve_forever, kwargs={"poll_interval": 0.05}, daemon=True)
        thread.start()
        try:
            yield f"http://127.0.0.1:{server.server_port}"
        finally:
            server.shutdown()
            thread.join()
        if errors:
            raise ValueError(f"{service} capture incomplete: {errors[0]}")
