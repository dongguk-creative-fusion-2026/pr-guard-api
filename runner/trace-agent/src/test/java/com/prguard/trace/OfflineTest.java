package com.prguard.trace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 에이전트를 붙인 JVM 에서 {@link sample.Offline} 을 돌린다 */
class OfflineTest {

    @TempDir
    Path tmp;

    @Test
    void offline_blocksOnlyConnectionsLeavingThisMachine() throws Exception {
        Path log = tmp.resolve("out.log");
        ProcessBuilder builder = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Dstdout.encoding=UTF-8", "-javaagent:" + System.getProperty("agent.jar"),
                "-cp", System.getProperty("java.class.path"), "sample.Offline")
                .redirectErrorStream(true).redirectOutput(log.toFile());
        builder.environment().put("TRACE_PACKAGES", "sample.app");
        builder.environment().put("TRACE_DIR", tmp.toString());
        builder.environment().put("TRACE_SQL", "on");
        int code = builder.start().waitFor();
        List<String> out = Files.readAllLines(log);

        assertEquals(0, code, out.toString());
        assertTrue(out.contains("ready true"), out.toString());
        assertFalse(out.contains("off: 막음"), out.toString());
        assertTrue(out.containsAll(List.of("socket: 막음", "channel: 막음", "http: 막음", "local socket: 연결됨",
                "local channel: 연결됨")), out.toString());
    }
}
