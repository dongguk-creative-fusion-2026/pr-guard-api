package com.prguard.trace;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class TraceAgentTest {

    private static final List<String> PREFIXES = List.of("com.a.");

    @ParameterizedTest
    @ValueSource(strings = {"com.a.User$HibernateProxy", "com.a.User$HibernateProxy$x1", "com.a.User$MockitoMock$1",
            "com.a.Service$$SpringCGLIB$$0", "com.ab.User"})
    void matches_generatedOrOtherClasses_areNotRecorded(String name) {
        assertFalse(TraceAgent.matches(name, PREFIXES));
    }

    @Test
    void matches_projectClassAndItsNestedClass() {
        assertTrue(TraceAgent.matches("com.a.User", PREFIXES));
        assertTrue(TraceAgent.matches("com.a.User$Builder", PREFIXES));
    }
}
