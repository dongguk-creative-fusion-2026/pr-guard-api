package com.prguard.query;

import static org.assertj.core.api.Assertions.assertThat;

import com.prguard.query.QueryRules.Issue;
import com.prguard.query.QueryRules.Result;
import com.prguard.query.QueryRules.Rule;
import com.prguard.query.QueryRules.Run;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class QueryRulesTest {

    private static final String LIST = "select id, author_id from comments where post_id = 1";
    private static final String USER = "select id, nickname from users where id = ?";

    /** format 의 %d 에 1..n 을 넣은 쿼리 n 개 */
    private static List<String> times(int n, String format) {
        return IntStream.rangeClosed(1, n).mapToObj(i -> format.replace("%d", String.valueOf(i))).toList();
    }

    @SafeVarargs
    private static Run run(List<String>... parts) {
        List<String> all = new ArrayList<>();
        for (List<String> p : parts) {
            all.addAll(p);
        }
        return Run.measured(all);
    }

    @Test
    void compare_joinReplacedByPerRowSelect_isRepeatedReadOnly() {
        Run base = run(List.of("select c.id, u.nickname from comments c join users u on u.id = c.author_id"));
        Run head = run(List.of(LIST), times(10, "select id, nickname from users where id = %d"));

        Result result = QueryRules.compare(base, head);

        assertThat(result.measured()).isTrue();
        assertThat(result.base()).isEqualTo(1);
        assertThat(result.head()).isEqualTo(11);
        assertThat(result.issues()).containsExactly(new Issue(Rule.REPEATED_READ, USER, 0, 10));
    }

    @Test
    void compare_otherTables_followTheSameRule() {
        Result result = QueryRules.compare(run(times(1, "select * from orders")),
                run(times(1, "select * from orders"), times(8, "select * from order_items where order_id = %d")));

        assertThat(result.issues()).containsExactly(
                new Issue(Rule.REPEATED_READ, "select * from order_items where order_id = ?", 0, 8));
    }

    @Test
    void compare_rowByRowInsert_isRepeatedWrite() {
        Result result = QueryRules.compare(run(List.of("insert into tags (name) values ('a'), ('b')")),
                run(times(6, "insert into tags (name) values ('t%d')")));

        assertThat(result.issues()).containsExactly(
                new Issue(Rule.REPEATED_WRITE, "insert into tags(name) values (?)", 1, 6));
    }

    @Test
    void compare_repeatAlreadyInBase_isNotReported() {
        Run same = run(List.of(LIST), times(10, "select id, nickname from users where id = %d"));

        assertThat(QueryRules.compare(same, same).issues()).isEmpty();
    }

    @Test
    void compare_existingRepeatWithOneMoreColumn_isNotReported() {
        Result result = QueryRules.compare(run(times(10, "select id, nickname from users where id = %d")),
                run(times(10, "select id, nickname, bio from users where id = %d")));

        assertThat(result.issues()).isEmpty();
    }

    @Test
    void compare_oneOldRepeat_excusesOnlyOneNewRepeat() {
        Result result = QueryRules.compare(run(times(10, "select id from users where id = %d")),
                run(times(10, "select id, bio from users where id = %d"),
                        times(10, "select role from users where id = %d")));

        assertThat(result.issues()).containsExactly(
                new Issue(Rule.REPEATED_READ, "select role from users where id = ?", 0, 10));
    }

    @Test
    void compare_existingRepeatGrowsClearly_isReported() {
        Result result = QueryRules.compare(run(times(10, "select id, nickname from users where id = %d")),
                run(times(20, "select id, nickname from users where id = %d")));

        assertThat(result.issues()).containsExactly(new Issue(Rule.REPEATED_READ, USER, 10, 20));
    }

    @Test
    void compare_repeatThreshold() {
        Run base = run(List.of(LIST));

        assertThat(QueryRules.compare(base, run(List.of(LIST), times(4, "select id from users where id = %d"))).issues())
                .containsExactly(new Issue(Rule.QUERY_INCREASE, null, 1, 5));
        assertThat(QueryRules.compare(base, run(List.of(LIST), times(5, "select id from users where id = %d"))).issues())
                .extracting(Issue::rule).containsExactly(Rule.REPEATED_READ);
    }

    @Test
    void compare_repeatAndUnrelatedIncrease_areBothReported() {
        Result result = QueryRules.compare(run(List.of(LIST)), run(List.of(LIST, "select count(*) from posts"),
                times(10, "select id, nickname from users where id = %d")));

        assertThat(result.issues()).extracting(Issue::rule)
                .containsExactly(Rule.REPEATED_READ, Rule.QUERY_INCREASE);
    }

    @Test
    void compare_fewerQueries_hasNoIssue() {
        assertThat(QueryRules.compare(run(times(10, "select id from users where id = %d")), run(List.of(LIST))).issues())
                .isEmpty();
    }

    @Test
    void compare_transactionCommands_areNotCounted() {
        Result result = QueryRules.compare(run(List.of(LIST)), run(times(10, "begin"), List.of(LIST), times(10, "commit")));

        assertThat(result.head()).isEqualTo(1);
        assertThat(result.issues()).isEmpty();
    }

    @Test
    void compare_newApi_reportsRepeatButNotIncrease() {
        assertThat(QueryRules.compare(Run.absent(), run(List.of(LIST))).issues()).isEmpty();
        assertThat(QueryRules.compare(Run.absent(), run(times(10, "select id, nickname from users where id = %d"))).issues())
                .containsExactly(new Issue(Rule.REPEATED_READ, USER, 0, 10));
    }

    @Test
    void compare_failedOrMissingSide_isNotMeasured() {
        Run ok = run(List.of(LIST));

        assertThat(QueryRules.compare(Run.failed(), ok).measured()).isFalse();
        assertThat(QueryRules.compare(ok, Run.failed()).measured()).isFalse();
        assertThat(QueryRules.compare(ok, Run.absent()).measured()).isFalse();
    }
}
