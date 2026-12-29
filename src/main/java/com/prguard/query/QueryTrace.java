package com.prguard.query;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.prguard.query.SqlNormalizer.Kind;
import com.prguard.query.SqlNormalizer.Query;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 한쪽(base 또는 head)에서 테스트가 도는 동안 실행한 SQL. runner/trace-agent 의 SqlRecorder 가 JVM 마다 남긴
 * sql-*.json 을 합치고, 값은 지운 채(정규화) 묶음마다 횟수만 남긴다. PR 코드가 만든 파일이라 크기와 번호를 믿지 않는다.
 *
 * @param sql     정규화한 SQL
 * @param methods SQL 을 실행한 프로젝트 함수 (예: com.a.Foo#bar)
 */
public record QueryTrace(List<String> sql, List<String> methods, List<Unit> units) {

    public static final QueryTrace EMPTY = new QueryTrace(List.of(), List.of(), List.of());

    static final int MAX_UNITS = 3_000;
    static final int MAX_SQL = 5_000;

    /**
     * HTTP 요청 하나, 또는 요청 밖에서 실행한 테스트 한 번.
     *
     * @param test    테스트 함수. 모르면 null
     * @param request "GET /posts/1". 요청이 아니면 null
     * @param status  응답 코드. 모르면 null
     * @param failed  요청이 예외 · 5xx 로 끝났거나 기록이 일부 빠져 횟수를 믿을 수 없다
     * @param counts  [sql 번호, methods 번호 (모르면 -1), 횟수]
     */
    public record Unit(String test, String request, Integer status, boolean failed, List<int[]> counts) {
    }

    @com.fasterxml.jackson.annotation.JsonIgnore
    public boolean isEmpty() {
        return units.isEmpty();
    }

    /** 이 묶음이 실행한 SQL. 순서는 남기지 않았으므로 같은 것끼리 모여 있다 */
    List<String> statements(Unit unit) {
        List<String> out = new ArrayList<>();
        for (int[] c : unit.counts()) {
            for (int i = 0; i < c[2]; i++) {
                out.add(sql.get(c[0]));
            }
        }
        return out;
    }

    /** 이 묶음에서 그 SQL 을 가장 많이 실행한 함수. 모르면 null */
    String caller(Unit unit, String statement) {
        int best = -1;
        int most = 0;
        for (int[] c : unit.counts()) {
            if (c[1] >= 0 && c[2] > most && sql.get(c[0]).equals(statement)) {
                best = c[1];
                most = c[2];
            }
        }
        return best < 0 ? null : methods.get(best);
    }

    public static QueryTrace merge(List<byte[]> parts, ObjectMapper mapper) {
        Map<String, Integer> sqlIds = new LinkedHashMap<>();
        Map<String, Integer> methodIds = new LinkedHashMap<>();
        List<Unit> units = new ArrayList<>();
        for (byte[] part : parts) {
            JsonNode root;
            try {
                root = mapper.readTree(part);
            } catch (IOException e) {
                continue;
            }
            List<Query> queries = new ArrayList<>();
            root.path("sql").forEach(s -> queries.add(SqlNormalizer.normalize(s.asText())));
            for (JsonNode u : root.path("units")) {
                if (units.size() >= MAX_UNITS) {
                    break;
                }
                units.add(unit(u, queries, root.path("methods"), sqlIds, methodIds));
            }
        }
        return new QueryTrace(List.copyOf(sqlIds.keySet()), List.copyOf(methodIds.keySet()), units);
    }

    private static Unit unit(JsonNode u, List<Query> queries, JsonNode methods, Map<String, Integer> sqlIds,
                             Map<String, Integer> methodIds) {
        String test = u.path("test").textValue();
        String request = u.path("request").textValue();
        boolean failed = u.path("failed").asBoolean() || u.path("truncated").asBoolean();
        Map<Long, int[]> counts = new LinkedHashMap<>();
        for (int i = 0; i < u.path("sql").size(); i++) {
            int q = u.path("sql").get(i).asInt(-1);
            if (q < 0 || q >= queries.size() || queries.get(q).kind() == Kind.OTHER) {
                continue;
            }
            String method = methods.path(u.path("at").path(i).asInt(-1)).textValue();
            if (method != null && test != null && outer(method).equals(outer(test))) {
                // 테스트가 직접 실행한 준비 · 확인용 SQL 은 앱의 쿼리가 아니다. 요청 안이면 앱 코드를 거치지 않았을 뿐이다
                if (request == null) {
                    continue;
                }
                method = null;
            }
            String text = queries.get(q).sql();
            Integer sqlId = sqlIds.get(text);
            if (sqlId == null) {
                if (sqlIds.size() >= MAX_SQL) {
                    failed = true;
                    continue;
                }
                sqlId = sqlIds.size();
                sqlIds.put(text, sqlId);
            }
            int at = -1;
            if (method != null) {
                methodIds.putIfAbsent(method, methodIds.size());
                at = methodIds.get(method);
            }
            int[] count = {sqlId, at, 0};
            counts.computeIfAbsent(((long) sqlId << 32) | (at & 0xffffffffL), k -> count)[2]++;
        }
        JsonNode status = u.path("status");
        return new Unit(test, request, status.isInt() ? status.asInt() : null, failed, List.copyOf(counts.values()));
    }

    /** 기록이 없거나 읽지 못하면 {@link #EMPTY} */
    public static QueryTrace fromJson(String json, ObjectMapper mapper) {
        if (json == null || json.isBlank()) {
            return EMPTY;
        }
        try {
            return mapper.readValue(json, QueryTrace.class);
        } catch (JsonProcessingException e) {
            return EMPTY;
        }
    }

    /** 함수 이름에서 바깥 클래스 (a.FooTest$Inner#x → a.FooTest) */
    static String outer(String name) {
        String type = name.contains("#") ? name.substring(0, name.indexOf('#')) : name;
        return type.contains("$") ? type.substring(0, type.indexOf('$')) : type;
    }
}
