"""Terminal-only rendering. JSON and agent chat never contain ANSI sequences."""
import os
import shutil
import sys
from unicodedata import combining, east_asian_width

from security_summary import GUARDDOG, LEVELS, active_security, report_url, security_summary

COLORS = {
    "mint": "102;231;196", "muted": "158;174;197", "line": "68;83;100",
    "BLOCKER": "255;137;148", "MAJOR": "255;194;107", "MINOR": "125;190;255",
    "INFO": "182;170;255", "UNKNOWN": "188;197;214",
}
VERDICTS = {"MERGEABLE": ("머지 가능", "mint"), "NEEDS_CHANGES": ("수정 후 머지", "MAJOR"),
            "NOT_RECOMMENDED": ("머지 비권장", "BLOCKER")}


def clean(value):
    """Keep untrusted fields on one line, including in terminals that support OSC."""
    return " ".join("".join(c for c in str(value) if c.isprintable() or c.isspace()).split())


def clip(value, width):
    text = clean(value)
    used = 0
    for index, char in enumerate(text):
        used += 0 if combining(char) else 2 if east_asian_width(char) in "WF" else 1
        if used > width:
            return text[:max(0, index - 1)] + "…"
    return text


def color_enabled():
    if "NO_COLOR" in os.environ or os.getenv("TERM") == "dumb":
        return False
    if os.getenv("FORCE_COLOR") not in (None, "", "0"):
        return True
    supported = os.name != "nt" or os.getenv("WT_SESSION") or os.getenv("TERM_PROGRAM")
    return bool(sys.stdout.isatty() and supported)


def terminal_summary(report, title=None, current_sha=None):
    width = max(30, min(shutil.get_terminal_size().columns, 82))
    color = color_enabled()

    def paint(text, tone=None, bold=False):
        if not color:
            return text
        ink = "38;2;" + COLORS[tone] if tone else "39"
        return "\033[" + ("1;" if bold else "") + ink + "m" + text + "\033[0m"

    security = security_summary(report)
    header = paint("◆ PR GUARD", "mint", True)
    if report.get("prNumber"):
        header += paint("   /   ", "line") + paint("PR #" + clean(report["prNumber"]), bold=True)
    sha = report.get("headSha")
    if sha:
        header += paint("   " + clean(sha)[:12], "muted")
    lines = [header]
    if title:
        lines.append(paint(clip(title, width), bold=True))
    if current_sha and current_sha != sha:
        lines.append(paint("이전 커밋의 리뷰입니다.", "MAJOR"))
    verdict = VERDICTS.get(report.get("verdict"))
    if verdict:
        lines.append(paint("전체 판정  ", "muted") + paint(verdict[0], verdict[1], True))
    divider = paint("─" * (width - 1), "line")
    lines.extend([divider, paint("보안 지적 " + str(security["total"]) + "건", bold=True)])
    totals = security["bySeverity"]
    stats = [paint(f"{key} {totals[key]}", key if totals[key] else "muted", bool(totals[key]))
             for key in LEVELS if totals[key] or (width >= 50 and key != "UNKNOWN")]
    if stats:
        lines.append("   ".join(stats))
    for issue, finding in zip(security["topFindings"], active_security(report)):
        level = issue["severity"]
        label = issue["title"] + (" (AI 추정)" if issue["aiOnly"] else "")
        lines.extend(["", paint("▌ " + level, level, True) + "  " + clip(label, width - len(level) - 5)])
        if finding.get("file"):
            name = clean(finding["file"]).replace("\\", "/").rsplit("/", 1)[-1]
            line = ":" + clean(finding["line"]) if finding.get("line") else ""
            lines.append(paint("  " + clip(name + line, width - 3), "muted"))
    if security["total"] > 2:
        lines.append(paint(f"  외 {security['total'] - 2}건 · 보안 상세에서 확인", "muted"))
    if security["aiOnly"] or security["refuted"]:
        lines.append(f"AI 추정 {security['aiOnly']}건 포함 · 판정 제외 {security['refuted']}건")
    guard = security["guarddogStatus"]
    attention = security["requiresAttention"] or guard in {"FAILED", "PARTIAL"}
    lines.extend(["", paint("GuardDog  ", "muted") + paint(GUARDDOG[guard], "MAJOR" if attention else None)
                  + (" · 의존성 검증 확인 필요" if attention else "")])
    db = sum(f.get("category") == "DATABASE" and (f.get("grounding") or {}).get("status") != "REFUTED"
             for f in report.get("findings") or [])
    cost = (report.get("costReview") or {}).get("items") or []
    if db or cost:
        lines.append("   ·   ".join(x for x in [f"DB 지적 {db}건" if db else "",
                                               f"AWS 비용 항목 {len(cost)}건" if cost else ""] if x))
    lines.append(divider)
    for label, link in [("보안 상세", security["securityUrl"]), ("전체 보고서", report_url(report.get("reportUrl")))]:
        if link and link.isprintable():
            lines.append(paint(label + ("  " if label == "보안 상세" else ""), "mint") + "  " + link)
    if lines[-1] == divider:
        lines.append("상세 보고서 URL 미설정")
    return "\n".join(lines)
