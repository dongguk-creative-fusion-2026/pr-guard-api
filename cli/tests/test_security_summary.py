import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from chat_summary import chat_summary
from security_summary import security_summary


def issue(level, title, status=None, **extra):
    return dict(category="SECURITY", severity=level, title=title, grounding={"status": status}, **extra)


class SecuritySummaryTest(unittest.TestCase):
    def test_limits_preview_without_losing_counts_or_changing_original(self):
        findings = [issue("INFO", "마지막"), issue("BLOCKER", "반증", "REFUTED"),
                    issue("MAJOR", "검토 | 필요", "AI_ONLY"), issue("BLOCKER", "먼저"),
                    issue(None, "예전 항목"), {"category": "DATABASE", "title": "DB"}]
        report = {"findings": findings, "reportUrl": "http://localhost:3000/agent/reports/7#old"}
        summary = security_summary(report)
        self.assertEqual((summary["total"], summary["aiOnly"], summary["refuted"]), (4, 1, 1))
        self.assertEqual(summary["bySeverity"], {"BLOCKER": 1, "MAJOR": 1, "INFO": 1, "MINOR": 0, "UNKNOWN": 1})
        self.assertEqual([i["title"] for i in summary["topFindings"]], ["먼저", "검토 | 필요"])
        self.assertEqual(findings[0]["title"], "마지막")
        text = chat_summary(report)
        self.assertIn("보안 지적 4건", text)
        self.assertIn(r"검토 \| 필요 (AI 추정)", text)
        self.assertIn("reports/7#security)", text)
        for label in ("반증", "마지막", "예전 항목"):
            self.assertNotIn(label, text)

    def test_guarddog_is_independent_of_finding_count(self):
        for status, label in [("PARTIAL", "일부 검사 미완료"), ("FAILED", "검사 실패"),
                              ("NO_CHANGES", "검사 대상 없음"), ("COMPLETED", "검사 완료"),
                              ("DISABLED", "검사 꺼짐"), (None, "검사 기록 없음")]:
            with self.subTest(status=status):
                report = {"changeEvidence": {"guarddog": {"status": status} if status else None}}
                text = chat_summary(report)
                self.assertIn("보안 지적 0건", text)
                self.assertIn("GuardDog " + label, text)
                self.assertEqual("확인 필요" in text, status in {"PARTIAL", "FAILED"})
                self.assertNotIn("안전", text)

    def test_untrusted_text_and_missing_or_invalid_links(self):
        for url in (None, "javascript:alert(1)", "https://user:pass@host", "https://[", "https://host\nbad"):
            report = {"reportUrl": url, "findings": [
                issue("MAJOR", "secret", ruleId="HARDCODED_SECRET", evidence="secret"),
                issue("INFO", "\x1b[31m<script>" + "x" * 200)]}
            text = chat_summary(report)
            self.assertIn("URL 미설정", text)
            self.assertIn("…", text)
            for fragment in ("secret", "\x1b", "<script>", "](http"):
                self.assertNotIn(fragment, text)

    def test_chat_does_not_claim_results_before_completion(self):
        from contextlib import redirect_stdout
        from io import StringIO
        from unittest.mock import patch
        import prguard
        for status, label in [(None, "저장된 리뷰가 없습니다"), ("PENDING", "분석 대기"),
                              ("RUNNING", "분석 중"), ("FAILED", "분석 실패"), ("SUPERSEDED", "대체됨")]:
            data = {"review": {"analysisId": 17, "status": status} if status else None}
            stream = StringIO()
            with self.subTest(status=status), patch.object(prguard.Client, "analysis_request", return_value=data), \
                 patch.object(sys, "argv", ["prguard", "review", "https://github.com/owner/repo/pull/1", "--chat"]), \
                 redirect_stdout(stream):
                self.assertEqual(prguard.main(), 0)
                self.assertIn(label, stream.getvalue())
                self.assertNotIn("보안 지적", stream.getvalue())
