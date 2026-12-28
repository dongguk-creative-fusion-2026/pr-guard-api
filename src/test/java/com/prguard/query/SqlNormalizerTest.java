package com.prguard.query;

import static org.assertj.core.api.Assertions.assertThat;

import com.prguard.query.SqlNormalizer.Kind;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class SqlNormalizerTest {

    private static String sql(String raw) {
        return SqlNormalizer.normalize(raw).sql();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "select u.id from users u where u.id = 1",
            "SELECT u.id\n  FROM users u\n WHERE u.id=42;",
            "select u.id from users u where u.id = ?",
            "select u.id from users u where u.id = $1",
            "select u.id from users u where u.id = -7",
            "select u.id from users u where u.id = 1.5e-3",
            "select u.id from users u where u.id = 'it''s; -- /* x'",
            "select u.id from users u where u.id = E'a\\'b'",
            "select u.id from users u where u.id = $tag$a 'b' $1$tag$",
            "/* outer /* inner */ */ select u.id from users u -- 끝\n where u.id = 3"})
    void normalize_onlyValuesDiffer_isSameQuery(String raw) {
        assertThat(sql(raw)).isEqualTo("select u.id from users u where u.id = ?");
    }

    @Test
    void normalize_inListSize_isIgnored() {
        assertThat(sql("select * from users where id in (1, 2, 3)"))
                .isEqualTo(sql("select * from users where id in (?)"))
                .isEqualTo("select * from users where id in (?)");
    }

    @Test
    void normalize_inSubquery_isKept() {
        assertThat(sql("select * from users where id in (select author_id from posts)"))
                .isEqualTo("select * from users where id in (select author_id from posts)");
    }

    @Test
    void normalize_valuesRowCount_isIgnoredButDifferentRowsAreKept() {
        assertThat(sql("insert into tags (a, b) values (1, 'x'), (2, 'y'), (3, 'z')"))
                .isEqualTo("insert into tags(a, b) values (?, ?)");
        assertThat(sql("insert into tags (a, b) values (1, 2), (3, default)"))
                .isEqualTo("insert into tags(a, b) values (?, ?), (?, default)");
    }

    @Test
    void normalize_differentStructure_isDifferentQuery() {
        assertThat(sql("select id from users where id = 1")).isNotEqualTo(sql("select id from users where email = 'a'"));
        assertThat(sql("select \"Name\" from t")).isNotEqualTo(sql("select \"name\" from t"));
        assertThat(sql("select a - 1 from t")).isEqualTo("select a - ? from t");
    }

    @Test
    void normalize_digitsInNamesAndCasts_areKept() {
        assertThat(sql("select c1_0.id, count(*) from comments c1_0 where c1_0.at > '2026-01-01'::date"))
                .isEqualTo("select c1_0.id, count(*) from comments c1_0 where c1_0.at > ?::date");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "select 1 from users for update | SELECT | users",
            "(select id from a) union (select id from b) | SELECT | a",
            "insert into app.posts (id) values (1) on conflict do update set id = 2 | INSERT | app.posts",
            "UPDATE \"Posts\" set title = 'x' | UPDATE | \"Posts\"",
            "delete from only comments where id = 1 | DELETE | comments",
            "with x as (select id from a) select * from x | SELECT | a",
            "with x as (select id from a) delete from b using x | DELETE | a",
            "with gone as (delete from a returning id) select * from gone | DELETE | a",
            "begin | OTHER | ",
            "set local statement_timeout = 10 | OTHER | "})
    void normalize_findsKindAndTable(String raw, Kind kind, String table) {
        SqlNormalizer.Query query = SqlNormalizer.normalize(raw);

        assertThat(query.kind()).isEqualTo(kind);
        assertThat(query.table()).isEqualTo(table);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   ", ";", "select 'unterminated", "select e'\\", "/* open", "select $a", "select $", "select (", "in (",
            "values (", "select \"x", "insert into", "delete from only"})
    void normalize_brokenSql_doesNotThrow(String raw) {
        assertThat(SqlNormalizer.normalize(raw)).isNotNull();
    }

    @Test
    void normalize_null_isOther() {
        assertThat(SqlNormalizer.normalize(null).kind()).isEqualTo(Kind.OTHER);
    }
}
