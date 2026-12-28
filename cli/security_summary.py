"""A bounded preview of saved security findings. No scanners run on the client."""
from urllib.parse import urlsplit

LEVELS = ("BLOCKER", "MAJOR", "MINOR", "INFO", "UNKNOWN")
GUARDDOG = {
    "COMPLETED": "검사 완료", "NO_CHANGES": "검사 대상 없음", "DISABLED": "검사 꺼짐",
    "PARTIAL": "일부 검사 미완료", "FAILED": "검사 실패", "MISSING": "검사 기록 없음",
}


def report_url(raw, anchor=None):
    if not isinstance(raw, str) or any(c.isspace() or ord(c) < 32 or c == "\\" for c in raw):
        return None
    try:
        url = urlsplit(raw)
        if not url.hostname or url.username is not None or url.port == 0:
            return None
        if url.scheme != "https" and not (url.scheme == "http" and url.hostname in {"localhost", "127.0.0.1", "::1"}):
            return None
        return url._replace(fragment=anchor).geturl() if anchor else raw
    except ValueError:
        return None


def security_summary(report):
    counts = dict.fromkeys(LEVELS, 0)
    issues = []
    excluded = ai = 0
    for finding in report.get("findings") or []:
        if finding.get("category") != "SECURITY":
            continue
        status = (finding.get("grounding") or {}).get("status")
        if status == "REFUTED":
            excluded += 1
            continue
        ai += status == "AI_ONLY"
        level = finding.get("severity")
        if level not in counts:
            level = "UNKNOWN"
        counts[level] += 1
        title = finding.get("title") or finding.get("ruleId") or "제목 없는 지적"
        if finding.get("ruleId") == "HARDCODED_SECRET":
            title = "코드에 비밀값 포함 의심"
        title = " ".join("".join(c if c.isprintable() else " " for c in title).split())
        issues.append({"severity": level, "title": title[:79] + "…" if len(title) > 80 else title,
                       "aiOnly": status == "AI_ONLY"})
    issues.sort(key=lambda item: LEVELS.index(item["severity"]))
    guard = (report.get("changeEvidence") or {}).get("guarddog") or {}
    status = guard.get("status")
    return {"total": len(issues), "bySeverity": counts, "aiOnly": ai, "refuted": excluded,
            "topFindings": issues[:2], "guarddogStatus": status if status in GUARDDOG else "MISSING",
            "requiresAttention": bool(guard.get("requiresAttention") or status in ("PARTIAL", "FAILED")),
            "securityUrl": report_url(report.get("reportUrl"), "security")}
