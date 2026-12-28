package com.prguard.query;

import com.prguard.analysis.Category;
import com.prguard.analysis.Finding;
import com.prguard.analysis.Severity;
import com.prguard.evidence.EvidencePlan;
import com.prguard.evidence.EvidenceTest;
import com.prguard.query.QueryRules.Issue;
import com.prguard.query.QueryRules.Result;
import com.prguard.query.QueryRules.Rule;
import com.prguard.query.QueryRules.Run;
import com.prguard.query.QueryTrace.Unit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 쿼리 리뷰: base 와 head 가 같은 테스트 · 같은 요청에서 실행한 SQL 을 짝지어 비교하고, 이번 PR 때문에 늘어난 것을 지적한다.
 *
 * <p>같은 조건이라고 믿을 수 없는 짝은 비교하지 않고 이유와 함께 센다. 측정하지 못한 것을 "문제 없음"으로 보이지 않기 위해서다.
 * 정확도를 확인하기 전이라 지적은 판정을 바꾸지 않는 MINOR · INFO 로만 남긴다.
 */
public final class QueryReview {

    private static final int MAX_FINDINGS = 10;
    private static final int MAX_LISTED = 20;

    private QueryReview() {
    }

    /**
     * 한쪽의 실행 결과.
     *
     * @param classes 돌린 테스트 클래스 (바깥 클래스 이름)
     * @param failed  실패한 테스트가 있는 클래스. 표시 이름(@DisplayName) 때문에 함수 단위로는 맞춰 볼 수 없다
     */
    public record Side(QueryTrace trace, Set<String> classes, Set<String> failed) {
    }

    /** 비교한 묶음 하나와 쿼리 수 */
    public record Row(String label, int base, int head) {
    }

    /**
     * @param recorded   양쪽 모두 SQL 기록이 있나. false 면 DB 를 쓰는 테스트가 없거나 예전 러너다
     * @param measured   비교한 묶음 수
     * @param unmeasured 비교하지 못한 이유별 묶음 수
     * @param rows       쿼리 수가 달라진 묶음 (많이 늘어난 것부터)
     */
    public record Report(boolean recorded, int measured, Map<String, Integer> unmeasured, List<Row> rows,
                         List<Finding> findings) {

        /** 보고서의 "분석 범위와 제한"에 남길 한 줄. 보고서 API 는 ": " 앞까지만 내보내므로 쓰지 않는다. 지적이 없을 때 "문제 없음"과 "측정 못 함"을 구분하게 한다 */
        public String note() {
            if (!recorded) {
                return "DB 쿼리 비교 안 함 (실행된 SQL 기록이 없음)";
            }
            String note = "DB 쿼리 비교 · 요청과 테스트 " + measured + "개를 비교함";
            if (unmeasured.isEmpty()) {
                return note;
            }
            return note + ", " + unmeasured.values().stream().mapToInt(Integer::intValue).sum() + "개는 측정하지 못함 ("
                    + String.join(", ", unmeasured.entrySet().stream()
                            .map(e -> e.getKey() + " " + e.getValue() + "개").toList()) + ")";
        }
    }

    /** 같은 문제(규칙 · 쿼리 · 실행한 함수)가 나온 묶음들. worst 는 가장 많이 늘어난 것 */
    private static final class Repeat {
        Issue worst;
        final String caller;
        /** PR Guard 가 채운 데이터에서만 나왔다 */
        boolean seeded = true;
        final List<String> where = new ArrayList<>();

        Repeat(String caller) {
            this.caller = caller;
        }
    }

    /**
     * @param changed      이번 PR 이 바꾼 메서드 (테스트 제외)
     * @param changedTests 이번 PR 이 바꾼 테스트 클래스. 알 수 없으면 null
     */
    public static Report review(Side base, Side head, List<EvidencePlan.Target> changed, Set<String> changedTests) {
        if (base.trace().isEmpty() && head.trace().isEmpty()) {
            return new Report(false, 0, Map.of(), List.of(), List.of());
        }
        Map<String, List<Unit>> before = group(base.trace());
        Map<String, List<Unit>> after = group(head.trace());
        Map<String, Integer> unmeasured = new LinkedHashMap<>();
        Map<String, Repeat> repeats = new LinkedHashMap<>();
        List<Row> rows = new ArrayList<>();
        List<Row> increases = new ArrayList<>();
        int measured = 0;

        for (Map.Entry<String, List<Unit>> e : after.entrySet()) {
            List<Unit> now = e.getValue();
            List<Unit> was = before.getOrDefault(e.getKey(), List.of());
            for (int i = 0; i < now.size(); i++) {
                Unit h = now.get(i);
                boolean probe = h.test() != null && EvidenceTest.isEvidence(h.test());
                // 관측 테스트는 양쪽에서 똑같이 도므로 base 에 없는 요청은 이번 PR 이 새로 만든 API 다
                boolean newTest = h.test() != null && !base.classes().contains(QueryTrace.outer(h.test()))
                        || probe && h.request() != null && was.isEmpty();
                Unit b = i < was.size() ? was.get(i) : null;
                String reason = newTest ? null : incomparable(h, b, was.size() == now.size(), base, head, changedTests);
                if (h.failed()) {
                    reason = "요청이 실패했거나 기록이 일부 빠짐";
                } else if (probe && h.status() != null && h.status() >= 400) {
                    // 값이 맞지 않아 앱의 조회까지 가지 못했다. 쿼리가 적다고 문제없는 것이 아니다
                    reason = "자동으로 만든 요청이 성공하지 못함";
                }
                if (reason != null) {
                    unmeasured.merge(reason, 1, Integer::sum);
                    continue;
                }
                Run baseRun = newTest ? Run.absent()
                        : Run.measured(b == null ? List.of() : base.trace().statements(b));
                Result result = QueryRules.compare(baseRun, Run.measured(head.trace().statements(h)));
                String label = label(h);
                boolean found = false;
                for (Issue issue : result.issues()) {
                    String caller = issue.sql() == null ? null : head.trace().caller(h, issue.sql());
                    // 새 테스트는 base 에서 돌려 보지 못했다. 이번 PR 이 새로 만든 코드가 실행한 것만 PR 탓이라고 할 수 있다
                    if (newTest && !added(caller, changed)) {
                        continue;
                    }
                    found = true;
                    if (issue.rule() == Rule.QUERY_INCREASE) {
                        increases.add(new Row(label, issue.base(), issue.head()));
                        continue;
                    }
                    Repeat repeat = repeats.computeIfAbsent(issue.rule() + "|" + issue.sql() + "|" + caller,
                            k -> new Repeat(caller));
                    repeat.seeded &= probe;
                    if (repeat.worst == null || growth(issue) > growth(repeat.worst)) {
                        repeat.worst = issue;
                        repeat.where.add(0, label);
                    } else {
                        repeat.where.add(label);
                    }
                }
                if (newTest && !found) {
                    unmeasured.merge(probe ? "새 API 라 비교할 base 기록이 없음" : "새 테스트라 비교할 base 기록이 없음", 1, Integer::sum);
                    continue;
                }
                measured++;
                if (result.base() != result.head()) {
                    rows.add(new Row(label, result.base(), result.head()));
                }
            }
        }

        Comparator<Row> mostGrown = Comparator.comparingInt((Row r) -> r.head() - r.base()).reversed();
        rows.sort(mostGrown);
        increases.sort(mostGrown);
        List<Finding> findings = new ArrayList<>(repeats.values().stream()
                .sorted(Comparator.comparingInt((Repeat r) -> growth(r.worst)).reversed())
                .limit(MAX_FINDINGS)
                .map(r -> repeated(r, changed))
                .toList());
        if (!increases.isEmpty()) {
            findings.add(increased(increases));
        }
        return new Report(true, measured, unmeasured, List.copyOf(rows.subList(0, Math.min(rows.size(), 50))),
                List.copyOf(findings));
    }

    /** 같은 조건에서 돌았다고 볼 수 없는 이유. 비교해도 되면 null */
    private static String incomparable(Unit head, Unit base, boolean sameCount, Side baseSide, Side headSide,
                                       Set<String> changedTests) {
        if (head.test() != null && !EvidenceTest.isEvidence(head.test())) {
            if (changedTests == null) {
                return "이번 PR 이 바꾼 테스트인지 알 수 없음";
            }
            if (changedTests.contains(QueryTrace.outer(head.test()))) {
                return "이번 PR 이 바꾼 테스트";
            }
        }
        if (head.request() == null) {
            // 요청이 아니면 끝까지 실행됐는지를 테스트 결과로만 알 수 있다
            String type = QueryTrace.outer(head.test());
            if (baseSide.failed().contains(type) || headSide.failed().contains(type)) {
                return "테스트가 실패함";
            }
            if (base == null && sameCount(baseSide, head)) {
                return null;
            }
        }
        if (base == null || !sameCount) {
            return "base 와 실행한 횟수가 다름";
        }
        if (base.failed()) {
            return "요청이 실패했거나 기록이 일부 빠짐";
        }
        if (base.status() != null && head.status() != null && !base.status().equals(head.status())) {
            return "응답 코드가 달라짐";
        }
        return null;
    }

    /** 요청 밖의 SQL 은 하나도 없으면 묶음이 남지 않는다. base 에 이 테스트의 묶음이 전혀 없으면 0 번 실행한 것이다 */
    private static boolean sameCount(Side base, Unit head) {
        return base.trace().units().stream()
                .noneMatch(u -> u.request() == null && head.test().equals(u.test()));
    }

    private static Map<String, List<Unit>> group(QueryTrace trace) {
        Map<String, List<Unit>> out = new LinkedHashMap<>();
        for (Unit u : trace.units()) {
            // 테스트도 요청도 모르면 짝지을 수 없다. 요청 밖에서 앱의 SQL 을 실행하지 않은 테스트는 볼 것이 없다
            if (u.request() == null && (u.test() == null || u.counts().isEmpty() && !u.failed())) {
                continue;
            }
            out.computeIfAbsent(u.test() + "|" + u.request(), k -> new ArrayList<>()).add(u);
        }
        return out;
    }

    // ── 지적 ─────────────────────────────────────────────────────────

    private static Finding repeated(Repeat r, List<EvidencePlan.Target> changed) {
        boolean read = r.worst.rule() == Rule.REPEATED_READ;
        String table = SqlNormalizer.normalize(r.worst.sql()).table();
        String what = (table == null ? "" : table + " ") + (read ? "조회" : "쓰기");
        EvidencePlan.Target target = target(r.caller, changed);
        String message = (read
                ? "같은 조회를 값만 바꿔 여러 번 실행합니다 (N+1 의심). 데이터가 늘면 쿼리도 같이 늘어날 수 있습니다. "
                        + "연관 데이터를 한 번에 가져오도록 join fetch · @EntityGraph · IN 조회를 검토해 주세요."
                : "같은 쓰기를 한 건씩 여러 번 실행합니다. 데이터가 늘면 쿼리도 같이 늘어날 수 있습니다. "
                        + "JDBC 배치나 여러 행을 한 번에 쓰는 쿼리를 검토해 주세요.");
        StringBuilder evidence = new StringBuilder("측정: ").append(r.where.get(0)).append(" 에서 ")
                .append(r.worst.base()).append("번 → ").append(r.worst.head()).append("번\n쿼리: ").append(cut(r.worst.sql()));
        if (r.caller != null) {
            evidence.append("\n실행한 곳: ").append(r.caller);
        }
        if (r.seeded) {
            evidence.append("\n조건: PR Guard 가 자동으로 만든 요청과 데이터");
        }
        List<String> others = r.where.stream().skip(1).distinct().filter(w -> !w.equals(r.where.get(0))).toList();
        if (!others.isEmpty()) {
            evidence.append("\n같은 문제: ").append(String.join(", ", others.stream().limit(MAX_LISTED).toList()));
        }
        return new Finding(read ? "EXEC_QUERY_REPEATED_READ" : "EXEC_QUERY_REPEATED_WRITE", Category.DATABASE, Severity.MINOR,
                target == null ? null : target.file(), target == null ? null : target.line(),
                brief(r.where.get(0)) + " 에서 " + what + "가 반복됨: " + r.worst.base() + "번 → " + r.worst.head() + "번", message, evidence.toString(),
                "query:" + r.worst.sql() + "|" + r.caller, Finding.TOOL);
    }

    private static Finding increased(List<Row> rows) {
        return new Finding("EXEC_QUERY_INCREASE", Category.DATABASE, Severity.INFO, null, null,
                "실행하는 쿼리가 늘어난 곳 " + rows.size() + "개",
                "같은 요청 · 테스트인데 이 PR 을 적용하면 쿼리를 더 많이 실행합니다. 필요한 쿼리인지 확인해 주세요.",
                String.join("\n", rows.stream().limit(MAX_LISTED)
                        .map(r -> r.label() + ": " + r.base() + "번 → " + r.head() + "번").toList()),
                "query-increase", Finding.TOOL);
    }

    private static int growth(Issue issue) {
        return issue.head() - issue.base();
    }

    private static boolean added(String caller, List<EvidencePlan.Target> changed) {
        EvidencePlan.Target target = target(caller, changed);
        return target != null && "ADDED".equals(target.kind());
    }

    /** 기록은 중첩 클래스를 $ 로, 인덱스는 . 으로 적는다 */
    private static EvidencePlan.Target target(String caller, List<EvidencePlan.Target> changed) {
        if (caller == null) {
            return null;
        }
        String want = caller.replace('$', '.');
        return changed.stream().filter(t -> t.traced().replace('$', '.').equals(want)).findFirst().orElse(null);
    }

    private static String label(Unit u) {
        if (u.request() != null) {
            return u.request();
        }
        return u.test().substring(u.test().substring(0, u.test().indexOf('#') + 1).lastIndexOf('.') + 1);
    }

    /** 보고서 목록과 채팅에는 제목만 보인다 */
    private static String brief(String label) {
        return label.length() > 80 ? label.substring(0, 80) + "…" : label;
    }

    private static String cut(String sql) {
        return sql.length() > 500 ? sql.substring(0, 500) + "…" : sql;
    }
}
