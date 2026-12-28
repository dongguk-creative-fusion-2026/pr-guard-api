package com.prguard.trace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 에이전트를 붙인 JVM 에서 {@link sample.Main} 을 돌리고 남은 기록을 읽는다 (Hikari → H2) */
class SqlRecorderTest {

    private static final String SELECT = "select name from orders where id = ?";

    @TempDir
    static Path tmp;
    private static JsonNode root;

    @BeforeAll
    static void runSample() throws Exception {
        root = new ObjectMapper().readTree(run("on", tmp.resolve("on")).get(0).toFile());
    }

    /** @return 남은 SQL 기록 파일들 */
    private static List<Path> run(String traceSql, Path dir) throws Exception {
        Files.createDirectories(dir);
        Path log = dir.resolve("out.log");
        ProcessBuilder builder = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-javaagent:" + System.getProperty("agent.jar"), "-cp", System.getProperty("java.class.path"), "sample.Main")
                .redirectErrorStream(true).redirectOutput(log.toFile());
        builder.environment().put("TRACE_PACKAGES", "sample.app");
        builder.environment().put("TRACE_DIR", dir.toString());
        builder.environment().put("TRACE_SQL", traceSql);
        builder.environment().put("TRACE_DEBUG", "1");
        int code = builder.start().waitFor();
        String output = Files.readString(log);
        assertEquals(0, code, output);
        assertFalse(output.contains("[Byte Buddy] ERROR") || output.contains("[prguard-trace]"), output);
        try (Stream<Path> files = Files.list(dir)) {
            List<Path> all = files.toList();
            assertEquals(1, all.stream().filter(p -> p.getFileName().toString().startsWith("trace-")).count(), output);
            return all.stream().filter(p -> p.getFileName().toString().startsWith("sql-")).toList();
        }
    }

    /** 테스트 함수와 요청(없으면 null)이 맞는 묶음마다 실행한 SQL */
    private static List<List<String>> units(String test, String request) {
        List<List<String>> out = new ArrayList<>();
        for (JsonNode u : root.path("units")) {
            if (u.path("test").asText().equals("sample.app.OrdersTest#" + test)
                    && (request == null ? u.path("request").isNull() : request.equals(u.path("request").asText()))) {
                List<String> sql = new ArrayList<>();
                u.path("sql").forEach(i -> sql.add(root.path("sql").get(i.asInt()).asText()));
                out.add(sql);
            }
        }
        return out;
    }

    private static boolean failed(String request) {
        for (JsonNode u : root.path("units")) {
            if (request.equals(u.path("request").asText())) {
                return u.path("failed").asBoolean();
            }
        }
        throw new AssertionError("요청 없음: " + request);
    }

    @Test
    void preparedStatement_isCountedOncePerExecutionThroughThePool_andPerTestRun() {
        List<String> three = List.of(SELECT, SELECT, SELECT);
        assertEquals(List.of(three, three), units("prepared", null));
    }

    @Test
    void plainStatement_keepsOrderAndText() {
        assertEquals(List.of(List.of("insert into orders values (1, 'a \"b\"')", "select count(*) from orders")),
                units("plain", null));
    }

    @Test
    void batch_isOneStatementPerExecution() {
        assertEquals(List.of(List.of("insert into orders values (?, 'p')", "delete from orders where id = 10",
                "delete from orders where id = 12")), units("batches", null));
    }

    @Test
    void failedSql_isCountedAndDoesNotStopRecording() {
        assertEquals(List.of(List.of("select * from missing", "select 1")), units("failing", null));
    }

    @Test
    void request_isSeparatedFromTheTestAroundIt() {
        assertEquals(List.of(List.of(SELECT, SELECT, SELECT)), units("request", "GET /orders/1"));
        assertEquals(4, units("request", null).size());
        units("request", null).forEach(sql -> assertEquals(List.of("select 'before request'"), sql));
    }

    @Test
    void request_withoutSql_isStillRecorded() {
        assertEquals(List.of(List.of()), units("request", "GET /none"));
    }

    @Test
    void request_exceptionOrServerError_isFailed() {
        assertFalse(failed("GET /orders/1"));
        assertEquals(true, failed("GET /boom"));
        assertEquals(true, failed("GET /error"));
    }

    @Test
    void sql_knowsTheProjectMethodThatRanIt_andRequestItsStatus() {
        for (JsonNode u : root.path("units")) {
            if (u.path("request").asText().equals("GET /orders/1")) {
                assertEquals(200, u.path("status").asInt());
                assertEquals(3, u.path("at").size());
                u.path("at").forEach(i -> assertEquals("sample.app.OrdersTest#prepared",
                        root.path("methods").get(i.asInt()).asText()));
            }
        }
    }

    @Test
    void startupAndOtherThreads_areCountedAsUnattributed() {
        assertEquals(2, root.path("unattributed").asInt());
        assertFalse(root.path("truncated").asBoolean());
    }

    @Test
    void sqlRecording_isOffUnlessAsked() throws Exception {
        assertEquals(List.of(), run("", tmp.resolve("off")));
    }
}
