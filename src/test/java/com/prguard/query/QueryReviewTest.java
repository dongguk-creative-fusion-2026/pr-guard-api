package com.prguard.query;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.prguard.analysis.Finding;
import com.prguard.analysis.Severity;
import com.prguard.evidence.EvidencePlan;
import com.prguard.query.QueryReview.Report;
import com.prguard.query.QueryReview.Row;
import com.prguard.query.QueryReview.Side;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class QueryReviewTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String TEST = "a.PostTest#list";
    private static final String LIST = "select * from comments where post_id = 1";
    private static final String USER = "select * from users where id = 7";
    private static final String CALLER = "a.CommentResponse#from";

    /** SqlRecorder 형식의 기록을 만든다 */
    private static final class Recording {
        private final List<Object> units = new ArrayList<>();
        private final List<String> sql = new ArrayList<>();
        private final List<String> methods = new ArrayList<>();

        /** @param runs SQL, 실행한 함수, 횟수 의 되풀이 */
        Recording unit(String test, String request, Integer status, boolean failed, Object... runs) {
            List<Integer> ids = new ArrayList<>();
            List<Integer> at = new ArrayList<>();
            for (int i = 0; i < runs.length; i += 3) {
                sql.add((String) runs[i]);
                methods.add((String) runs[i + 1]);
                for (int n = 0; n < (int) runs[i + 2]; n++) {
                    ids.add(sql.size() - 1);
                    at.add(methods.size() - 1);
                }
            }
            Map<String, Object> unit = new java.util.HashMap<>(Map.of("failed", failed, "truncated", false, "sql", ids, "at", at));
            unit.put("test", test);
            unit.put("request", request);
            unit.put("status", status);
            units.add(unit);
            return this;
        }

        Recording get(String request, Object... runs) {
            return unit(TEST, request, 200, false, runs);
        }

        /** 저장했다가 읽은 것까지 거친다 */
        QueryTrace trace() {
            try {
                byte[] raw = MAPPER.writeValueAsBytes(Map.of("sql", sql, "methods", methods, "units", units));
                return QueryTrace.fromJson(MAPPER.writeValueAsString(QueryTrace.merge(List.of(raw), MAPPER)), MAPPER);
            } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                throw new IllegalStateException(e);
            }
        }

        Side side() {
            return new Side(trace(), Set.of("a.PostTest"), Set.of());
        }
    }

    private static Recording rec() {
        return new Recording();
    }

    private static Report review(Recording base, Recording head) {
        return QueryReview.review(base.side(), head.side(), List.of(), Set.of());
    }

    private static EvidencePlan.Target target(String kind) {
        return new EvidencePlan.Target("a.CommentResponse#from(Comment)", CALLER, kind, "src/main/java/a/CommentResponse.java", 12);
    }

    @Test
    void review_newRepeat_isReportedWithNumbersAndPlace() {
        Report report = QueryReview.review(rec().get("GET /c", LIST, "a.S#list", 1).side(),
                rec().get("GET /c", LIST, "a.S#list", 1, USER, CALLER, 10).side(), List.of(target("MODIFIED")), Set.of());

        assertThat(report.measured()).isEqualTo(1);
        assertThat(report.unmeasured()).isEmpty();
        assertThat(report.rows()).containsExactly(new Row("GET /c", 1, 11));
        assertThat(report.findings()).hasSize(1);
        Finding f = report.findings().get(0);
        assertThat(f.ruleId()).isEqualTo("EXEC_QUERY_REPEATED_READ");
        assertThat(f.severity()).isEqualTo(Severity.MINOR);
        assertThat(f.title()).isEqualTo("GET /c 에서 users 조회가 반복됨: 0번 → 10번");
        assertThat(f.file()).isEqualTo("src/main/java/a/CommentResponse.java");
        assertThat(f.line()).isEqualTo(12);
        assertThat(f.evidence()).contains("GET /c 에서 0번 → 10번", "select * from users where id = ?", CALLER);
    }

    @Test
    void review_callerNotChangedByPr_hasNoLineButNamesTheCaller() {
        Finding f = review(rec().get("GET /c"), rec().get("GET /c", USER, CALLER, 10)).findings().get(0);

        assertThat(f.file()).isNull();
        assertThat(f.evidence()).contains("실행한 곳: " + CALLER);
    }

    @Test
    void review_sameProblemInManyRequests_isOneFindingWithTheWorstNumbers() {
        Report report = review(rec().get("GET /a").get("GET /b"),
                rec().get("GET /a", USER, CALLER, 6).get("GET /b", USER, CALLER, 20));

        assertThat(report.measured()).isEqualTo(2);
        assertThat(report.findings()).hasSize(1);
        assertThat(report.findings().get(0).evidence()).contains("GET /b 에서 0번 → 20번", "같은 문제: GET /a");
    }

    @Test
    void review_smallIncreases_areOneInfoFinding() {
        Report report = review(rec().get("GET /a", LIST, CALLER, 1).get("GET /b", LIST, CALLER, 1),
                rec().get("GET /a", LIST, CALLER, 2).get("GET /b", LIST, CALLER, 3));

        assertThat(report.findings()).hasSize(1);
        assertThat(report.findings().get(0).severity()).isEqualTo(Severity.INFO);
        assertThat(report.findings().get(0).evidence()).isEqualTo("GET /b: 1번 → 3번\nGET /a: 1번 → 2번");
    }

    @Test
    void review_changedTest_isNotMeasured() {
        Report report = QueryReview.review(rec().get("GET /c", USER, CALLER, 1).side(),
                rec().get("GET /c", USER, CALLER, 100).side(), List.of(), Set.of("a.PostTest"));

        assertThat(report.measured()).isZero();
        assertThat(report.findings()).isEmpty();
        assertThat(report.unmeasured()).containsExactly(Map.entry("이번 PR 이 바꾼 테스트", 1));
    }

    @Test
    void review_unknownChangedTests_measuresOnlyPrGuardProbes() {
        Recording base = rec().get("GET /c").unit("a.PrGuardProbeHttp1Test#probe", "GET /p", 200, false);
        Recording head = rec().get("GET /c", USER, CALLER, 9)
                .unit("a.PrGuardProbeHttp1Test#probe", "GET /p", 200, false, USER, CALLER, 9);
        Set<String> classes = Set.of("a.PostTest", "a.PrGuardProbeHttp1Test");

        Report report = QueryReview.review(new Side(base.trace(), classes, Set.of()),
                new Side(head.trace(), classes, Set.of()), List.of(), null);

        assertThat(report.measured()).isEqualTo(1);
        assertThat(report.findings()).hasSize(1);
        assertThat(report.findings().get(0).evidence()).contains("GET /p").doesNotContain("GET /c");
    }

    @Test
    void review_failedOrDifferentResponses_areNotMeasured() {
        Report report = review(
                rec().unit(TEST, "GET /baseFails", 500, true).unit(TEST, "GET /headFails", 200, false)
                        .unit(TEST, "GET /was404", 404, false).get("GET /twice"),
                rec().unit(TEST, "GET /baseFails", 200, false, USER, CALLER, 9)
                        .unit(TEST, "GET /headFails", 500, true, USER, CALLER, 9)
                        .unit(TEST, "GET /was404", 200, false, USER, CALLER, 9)
                        .get("GET /twice", USER, CALLER, 9).get("GET /twice", USER, CALLER, 9));

        assertThat(report.measured()).isZero();
        assertThat(report.findings()).isEmpty();
        assertThat(report.unmeasured()).containsOnly(Map.entry("요청이 실패했거나 기록이 일부 빠짐", 2),
                Map.entry("응답 코드가 달라짐", 1), Map.entry("base 와 실행한 횟수가 다름", 2));
    }

    @Test
    void review_newTest_blamesOnlyCodeAddedByThePr() {
        Side base = new Side(rec().get("GET /x").trace(), Set.of("a.OtherTest"), Set.of());
        Side head = rec().get("GET /c", USER, CALLER, 10).side();

        assertThat(QueryReview.review(base, head, List.of(target("ADDED")), Set.of()).findings()).hasSize(1);
        Report existing = QueryReview.review(base, head, List.of(target("MODIFIED")), Set.of());
        assertThat(existing.findings()).isEmpty();
        assertThat(existing.measured()).isZero();
        assertThat(existing.unmeasured()).containsExactly(Map.entry("새 테스트라 비교할 base 기록이 없음", 1));
    }

    @Test
    void review_serviceTestWithoutRequest_isMeasuredUnlessItFailed() {
        Recording base = rec();
        Recording head = rec().unit(TEST, null, null, false, USER, "a.S#list", 10);

        Report report = QueryReview.review(base.side(), head.side(), List.of(), Set.of());
        assertThat(report.findings()).hasSize(1);
        assertThat(report.findings().get(0).evidence()).contains("PostTest#list 에서 0번 → 10번");

        Report failed = QueryReview.review(base.side(), new Side(head.trace(), Set.of("a.PostTest"), Set.of("a.PostTest")),
                List.of(), Set.of());
        assertThat(failed.findings()).isEmpty();
        assertThat(failed.unmeasured()).containsExactly(Map.entry("테스트가 실패함", 1));
    }

    @Test
    void review_sqlRunByTheTestItself_isIgnored() {
        Report report = review(rec().get("GET /c"),
                rec().unit(TEST, null, null, false, "insert into users values (1)", "a.PostTest$Data#insert", 50).get("GET /c"));

        assertThat(report.measured()).isEqualTo(1);
        assertThat(report.findings()).isEmpty();
    }

    @Test
    void review_generatedRequest_thatFailsOnBothSides_isNotMeasured() {
        String probe = "a.PrGuardProbeQueryTest#queries";
        Report report = QueryReview.review(rec().unit(probe, "GET /c", 400, false).side(),
                rec().unit(probe, "GET /c", 400, false).side(), List.of(), Set.of());

        assertThat(report.measured()).isZero();
        assertThat(report.unmeasured()).containsEntry("자동으로 만든 요청이 성공하지 못함", 1);
    }

    @Test
    void review_newApi_blamesOnlyCodeAddedByThePr() {
        String probe = "a.PrGuardProbeQueryTest#queries";
        Side base = new Side(rec().unit(probe, "GET /old", 200, false, LIST, "a.S#list", 1).trace(),
                Set.of("a.PrGuardProbeQueryTest"), Set.of());
        Side head = new Side(rec().unit(probe, "GET /old", 200, false, LIST, "a.S#list", 1)
                .unit(probe, "GET /new", 200, false, USER, CALLER, 10).trace(), Set.of("a.PrGuardProbeQueryTest"), Set.of());

        Report added = QueryReview.review(base, head, List.of(target("ADDED")), Set.of());
        assertThat(added.findings()).singleElement()
                .satisfies(f -> assertThat(f.evidence()).contains("GET /new", "자동으로 만든 요청과 데이터"));
        Report existing = QueryReview.review(base, head, List.of(target("MODIFIED")), Set.of());
        assertThat(existing.findings()).isEmpty();
        assertThat(existing.unmeasured()).containsEntry("새 API 라 비교할 base 기록이 없음", 1);
    }

    @Test
    void review_noRecording_isNotRecorded() {
        assertThat(review(rec(), rec()).recorded()).isFalse();
    }

    @Test
    void merge_brokenOrHostileInput_isSkipped() {
        byte[] bad = "{\"sql\":[\"select 1\"],\"units\":[{\"test\":\"a.T#x\",\"sql\":[0,5,-1,\"z\"],\"at\":[99]},3,{}]}"
                .getBytes(StandardCharsets.UTF_8);

        QueryTrace trace = QueryTrace.merge(List.of("not json".getBytes(StandardCharsets.UTF_8), bad, new byte[0]), MAPPER);

        assertThat(trace.sql()).containsExactly("select ?");
        assertThat(trace.units().get(0).counts()).hasSize(1);
        assertThat(trace.units().get(0).counts().get(0)).containsExactly(0, -1, 1);
    }

    @Test
    void merge_storesNoValuesAndRereadsTheSame() {
        QueryTrace trace = rec().get("GET /c", "select * from users where email = 'secret@a.b'", CALLER, 1).trace();

        assertThat(trace.sql()).containsExactly("select * from users where email = ?");
        assertThat(SqlNormalizer.normalize(trace.sql().get(0)).sql()).isEqualTo(trace.sql().get(0));
    }

    @Test
    void 보고서에_DB_최적화로_남기고_잰_범위를_적는다() {
        Side base = rec().get("GET /posts", LIST, CALLER, 1).get("GET /bad", LIST, CALLER, 1).side();
        Side head = rec().get("GET /posts", LIST, CALLER, 1, USER, CALLER, 20)
                .unit(TEST, "GET /bad", 500, true, LIST, CALLER, 1).side();

        Report report = QueryReview.review(base, head, List.of(), Set.of());

        assertThat(report.findings()).isNotEmpty()
                .allMatch(f -> f.category() == com.prguard.analysis.Category.DATABASE);
        assertThat(report.note()).isEqualTo(
                "DB 쿼리 비교 · 요청과 테스트 1개를 비교함, 1개는 측정하지 못함 (요청이 실패했거나 기록이 일부 빠짐 1개)");
        assertThat(QueryReview.review(rec().side(), rec().side(), List.of(), Set.of()).note())
                .contains("비교 안 함").doesNotContain(": ");
    }
}
