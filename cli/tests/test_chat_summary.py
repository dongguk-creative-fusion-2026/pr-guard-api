import json
import os
from pathlib import Path
import subprocess
import sys
import threading
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

CLI = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(CLI))
from chat_summary import chat_summary


def item(service, operation, delta, reason=None):
    return {"change": {"service": service, "operation": operation, "unit": "호출 위치",
                       "before": 0, "after": 1}, "monthlyDeltaUsd": delta, "pricing": {"needed": reason}}


class ChatSummaryTest(unittest.TestCase):
    def setUp(self):
        self.report = {
            "status": "DONE", "prNumber": 42, "headSha": "head",
            "reportUrl": "https://example.org/agent/reports/17",
            "findings": [{"category": "SECURITY", "title": "이메일 원문이 로그에 기록됨"},
                         {"category": "DATABASE", "title": "주문 20건에 배송 쿼리 20회 추가"}],
            "costReview": {"monthlyRuns": 1000000, "items": [
                item("secretsmanager", "GetSecretValue", 5), item("servicediscovery", "DiscoverInstances", 1),
                item("kinesis", "PutRecord", None, "스트림 모드와 레코드 크기 필요")]},
        }

    def test_actual_cli_commands_and_skill_contract(self):
        report = self.report

        class Handler(BaseHTTPRequestHandler):
            def do_GET(self):
                if "/lookup?" in self.path:
                    body = {"review": report, "currentHeadSha": "head", "title": "주문 처리 변경"}
                else:
                    body = report
                self.send_response(200)
                self.end_headers()
                self.wfile.write(json.dumps(body).encode())

            def do_POST(self):
                self.do_GET()

            def log_message(self, *args):
                pass

        with ThreadingHTTPServer(("127.0.0.1", 0), Handler) as server:
            thread = threading.Thread(target=server.serve_forever, daemon=True)
            thread.start()
            try:
                env = {**os.environ, "PRGUARD_API_URL": f"http://127.0.0.1:{server.server_port}", "PYTHONUTF8": "1"}
                for cmd, arg in [("analyze", "https://github.com/owner/repo/pull/42"),
                                 ("review", "https://github.com/owner/repo/pull/42"), ("result", "17")]:
                    with self.subTest(cmd=cmd):
                        base = [sys.executable, str(CLI/"prguard.py"), cmd, arg]
                        def run(flag):
                            return subprocess.check_output([*base, flag], env=env, text=True, encoding="utf8").strip()
                        data = json.loads(run("--json"))
                        if cmd == "review":
                            data = data["review"]
                        chat = run("--chat")
                        pretty = run("--pretty")
                        self.assertIn("보안 지적 1건", pretty)
                        self.assertIn("DB 지적 1건", pretty)
                        self.assertIn("AWS 비용 항목 3건", pretty)
                        self.assertIn("reports/17#security", pretty)
                        self.assertEqual(data["securitySummary"]["total"], 1)
                        self.assertEqual(data["securitySummary"]["securityUrl"], report["reportUrl"] + "#security")
                        self.assertEqual(chat, data["chatSummaryMarkdown"])
                        self.assertIn("| 보안 | 이메일 원문이 로그에 기록됨 |", chat)
                        self.assertIn("| DB | 주문 20건에 배송 쿼리 20회 추가 |", chat)
                        self.assertRegex(chat, r"AWS · Cloud Map[^\n]+\+\$1.00")
                        self.assertRegex(chat, r"AWS · Kinesis[^\n]+산정 보류 · 스트림 모드와 레코드 크기 필요")
                        self.assertIn("**+$6.00**", chat)
                        self.assertEqual(chat.splitlines()[-1], "[상세 보고서](https://example.org/agent/reports/17)")
            finally:
                server.shutdown()
                thread.join()

    def test_partial_service_subtotal_and_signed_total(self):
        self.report["costReview"]["items"] = [
            item("s3", "PutObject", -3), item("s3", "GetObject", 1), item("s3", "Storage", None, "보관 기간 필요")]
        chat = chat_summary(self.report)
        self.assertEqual(chat.count("| AWS · S3"), 1)
        self.assertIn("산정분 −$2.00 / 산정 보류 · Storage · 보관 기간 필요", chat)
        self.assertIn("**−$2.00**", chat)

    def test_pending_only_is_not_zero_and_untrusted_title_is_one_cell(self):
        self.report["costReview"]["items"] = [item("kinesis", "PutRecord", None)]
        self.report["findings"] = [{"category":"DATABASE", "title":"쿼리 | 변경\n추가", "grounding":{"status":"AI_ONLY"}},
                                   {"category":"SECURITY", "title":"반증된 지적", "grounding":{"status":"REFUTED"}}]
        chat = chat_summary(self.report, current_sha="new")
        self.assertIn("이전 커밋", chat)
        self.assertIn(r"쿼리 \| 변경 추가 (AI 추정)", chat)
        self.assertNotIn("반증된 지적", chat)
        self.assertNotIn("$0.00", chat)
