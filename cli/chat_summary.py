"""Render the completed PR review for an agent chat."""
from decimal import Decimal
from html import escape
import re
from urllib.parse import quote, urlsplit


SERVICE_NAMES = {
    "sqs": "SQS", "s3": "S3", "lambda": "Lambda", "secretsmanager": "Secrets Manager",
    "kms": "KMS", "sns": "SNS", "dynamodb": "DynamoDB", "kinesis": "Kinesis",
    "servicediscovery": "Cloud Map", "ce": "Cost Explorer", "ec2": "EC2", "rds": "RDS",
}
CATEGORIES = {"SECURITY": "보안", "DATABASE": "DB"}


def cell(text):
    # Findings and PR titles are untrusted. Keep them inside one plain-text cell.
    flat = escape(" ".join(str(text).split()), quote=False)
    return re.sub(r"([\\|`*_\[\]~])", r"\\\1", flat)


def money(value):
    places = max(2, -value.normalize().as_tuple().exponent) if 0 < abs(value) < Decimal(".01") else 2
    return f"{'−' if value < 0 else '+' if value > 0 else ''}${abs(value):,.{places}f}"


def report_link(url):
    if url and urlsplit(url).scheme in {"http", "https"} and urlsplit(url).netloc:
        return "[상세 보고서](" + quote(url, safe=":/?#=&%+@") + ")"
    return "상세 보고서 URL 미설정"


def chat_summary(report, title=None, current_sha=None):
    heading = f"PR #{report['prNumber']}" if report.get("prNumber") else "PR 분석 결과"
    lines = ["**" + heading + (" · " + cell(title) if title else "") + "**"]
    if current_sha and report.get("headSha") != current_sha:
        lines.append("이전 커밋의 리뷰입니다.")
    rows = []
    for finding in report.get("findings") or []:
        category = CATEGORIES.get(finding.get("category"))
        status = (finding.get("grounding") or {}).get("status")
        if category and status != "REFUTED":
            issue = finding.get("title") or finding.get("message") or finding.get("ruleId")
            qualifier = " (AI 추정)" if status == "AI_ONLY" else ""
            rows.append(f"| {category} | {cell(issue)}{qualifier} | — |")

    cost = report.get("costReview") or {}
    by_service = {}
    for item in cost.get("items") or []:
        by_service.setdefault(item["change"]["service"], []).append(item)

    total = Decimal(0)
    priced = False
    for service, items in by_service.items():
        changes, amounts, pending = [], [], []
        for item in items:
            r = item["change"]
            op = cell(r["operation"])
            changes.append(f"{op} {cell(r['unit'])} {r['before']:,} → {r['after']:,}")
            if item.get("monthlyDeltaUsd") is None:
                reason = (item.get("pricing") or {}).get("needed") or "과금 단위와 사용량 확인 필요"
                pending.append((op + " · " if len(items) > 1 else "") + cell(reason))
            else:
                amounts.append(Decimal(str(item["monthlyDeltaUsd"])))
        amount = []
        if amounts:
            subtotal = sum(amounts)
            total += subtotal
            priced = True
            amount.append(("산정분 " if pending else "") + money(subtotal))
        if pending:
            amount.append("산정 보류 · " + " / ".join(pending))
        label = cell(SERVICE_NAMES.get(service, service))
        rows.append(f"| AWS · {label} | {' / '.join(changes)} | {' / '.join(amount)} |")

    if rows:
        lines.extend(["", "| 구분 | 발견한 변경 | 예상 월 증액 |", "|---|---|---:|", *rows])
    else:
        lines.extend(["", "보고된 보안·DB 지적과 AWS 비용 변경 항목이 없습니다."])
    if by_service:
        basis = []
        if cost.get("monthlyRuns") and any(i.get("monthlyDeltaUsd") is not None and not i.get("recurring") for i in cost.get("items", [])):
            basis.append(f"월 {cost['monthlyRuns']:,}회 실행 가정")
        if priced:
            basis.append("산정된 월 증감액 **" + money(total) + "**")
        if basis:
            lines.extend(["", " · ".join(basis)])
    lines.extend(["", report_link(report.get("reportUrl"))])
    return "\n".join(lines)
