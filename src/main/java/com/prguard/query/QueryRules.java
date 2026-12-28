package com.prguard.query;

import com.prguard.query.SqlNormalizer.Kind;
import com.prguard.query.SqlNormalizer.Query;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 같은 요청이 base 와 head 에서 실행한 SQL 을 비교해, 이번 PR 때문에 늘어난 쿼리를 찾는다.
 * 테이블 · API 이름과 상관없이 쿼리의 모양과 횟수만 본다. base 와 head 는 같은 데이터로 실행했다고 가정한다.
 */
public final class QueryRules {

    /** 한 요청에서 같은 쿼리가 이만큼 실행되면 반복으로 본다 */
    static final int REPEATED = 5;

    /** ABSENT = 이 요청이 아직 없던 쪽 (PR 이 새로 만든 API), FAILED = 실행하지 못해 알 수 없음 */
    public enum State { MEASURED, ABSENT, FAILED }

    /** 요청 하나를 한쪽에서 실행한 기록. sql 은 DB 로 보낸 순서대로, JDBC 배치 한 번은 한 문장으로 센다 */
    public record Run(State state, List<String> sql) {

        public Run {
            sql = List.copyOf(sql);
        }

        public static Run measured(List<String> sql) {
            return new Run(State.MEASURED, sql);
        }

        public static Run absent() {
            return new Run(State.ABSENT, List.of());
        }

        public static Run failed() {
            return new Run(State.FAILED, List.of());
        }
    }

    /** REPEATED_READ 는 N+1 의심, REPEATED_WRITE 는 한 건씩 쓰기, QUERY_INCREASE 는 반복으로 설명되지 않는 증가 */
    public enum Rule { REPEATED_READ, REPEATED_WRITE, QUERY_INCREASE }

    /**
     * @param sql  반복된 쿼리 (정규화). QUERY_INCREASE 면 null
     * @param base PR 전 횟수. QUERY_INCREASE 면 요청 전체의 쿼리 수
     * @param head PR 후 횟수
     */
    public record Issue(Rule rule, String sql, int base, int head) {
    }

    /**
     * @param measured false 면 비교하지 못한 것이다. issues 가 비어 있어도 "문제 없음"으로 보이면 안 된다
     * @param base     PR 전 쿼리 수 (트랜잭션 · 세션 명령 제외)
     * @param head     PR 후 쿼리 수
     */
    public record Result(boolean measured, int base, int head, List<Issue> issues) {
    }

    private QueryRules() {
    }

    public static Result compare(Run base, Run head) {
        if (base.state() == State.FAILED || head.state() != State.MEASURED) {
            return new Result(false, 0, 0, List.of());
        }
        Map<Query, Integer> before = count(base.sql());
        Map<Query, Integer> after = count(head.sql());
        int baseTotal = total(before);
        int headTotal = total(after);

        List<Issue> issues = new ArrayList<>();
        int explained = 0;
        Set<Query> matched = new HashSet<>();
        for (Map.Entry<Query, Integer> e : after.entrySet()) {
            Query query = e.getKey();
            int now = e.getValue();
            if (now < REPEATED) {
                continue;
            }
            int was = before.containsKey(query) ? before.get(query) : replaced(query, before, after, matched);
            // 원래 반복되던 쿼리는 뚜렷하게 늘었을 때만 이번 PR 탓으로 본다
            if (was >= REPEATED && now - was < REPEATED) {
                continue;
            }
            issues.add(new Issue(query.write() ? Rule.REPEATED_WRITE : Rule.REPEATED_READ, query.sql(), was, now));
            explained += now - was;
        }
        issues.sort(Comparator.comparingInt((Issue i) -> i.head() - i.base()).reversed());
        if (base.state() == State.MEASURED && headTotal - baseTotal > explained) {
            issues.add(new Issue(Rule.QUERY_INCREASE, null, baseTotal, headTotal));
        }
        return new Result(true, baseTotal, headTotal, List.copyOf(issues));
    }

    /**
     * head 에만 있는 쿼리가 base 쿼리를 고친 것이면 그 횟수. 컬럼 하나만 추가해도 모양이 달라지므로, 사라진 쿼리 중
     * 종류와 테이블이 같은 것을 짝으로 본다 (한 번씩만). 없으면 0.
     */
    private static int replaced(Query query, Map<Query, Integer> before, Map<Query, Integer> after, Set<Query> matched) {
        if (query.table() == null) {
            return 0;
        }
        Query old = before.keySet().stream()
                .filter(q -> !after.containsKey(q) && !matched.contains(q))
                .filter(q -> q.kind() == query.kind() && query.table().equals(q.table()))
                .max(Comparator.comparingInt(before::get))
                .orElse(null);
        if (old == null) {
            return 0;
        }
        matched.add(old);
        return before.get(old);
    }

    private static Map<Query, Integer> count(List<String> sql) {
        Map<Query, Integer> out = new LinkedHashMap<>();
        for (String s : sql) {
            Query query = SqlNormalizer.normalize(s);
            if (query.kind() != Kind.OTHER) {
                out.merge(query, 1, Integer::sum);
            }
        }
        return out;
    }

    private static int total(Map<Query, Integer> counts) {
        return counts.values().stream().mapToInt(Integer::intValue).sum();
    }
}
