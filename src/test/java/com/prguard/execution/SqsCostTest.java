package com.prguard.execution;

import static org.assertj.core.api.Assertions.assertThat;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

class SqsCostTest {
    private final ObjectMapper mapper = new ObjectMapper();

    private SqsCost.Side side(String tree, long calls, long bytes, long units) {
        var node = mapper.createObjectNode().put("status", "CAPTURED").put("scenarioTree", tree.repeat(40))
                .put("sendCalls", calls).put("payloadBytes", bytes).put("requestUnits", units);
        return new SqsCost.Side("commit", SqsCost.parse(node));
    }

    @Test void comparesRoundedUnitsOfIdenticalScenario() {
        var base = side("a", 1, 65536, 1);
        var head = side("a", 1, 65537, 2);
        assertThat(SqsCost.compare(base, head).deltaUnitsPerScenario()).isEqualTo(1);
        assertThat(SqsCost.compare(head, base).deltaUnitsPerScenario()).isEqualTo(-1);
    }

    @Test void missingChangedAndUnobservedScenariosCannotClaimSavings() {
        var a = side("a", 0, 0, 0);
        assertThat(SqsCost.compare(a, a).status()).isEqualTo("NO_SENDS_OBSERVED");
        assertThat(SqsCost.compare(null, a).status()).isEqualTo("MISSING_EVIDENCE");
        assertThat(SqsCost.compare(a, side("b", 1, 10, 1)).status()).isEqualTo("SCENARIO_CHANGED");
        var failed = new SqsCost.Side("commit", new SqsCost.Sample("SCENARIO_FAILED", "a".repeat(40), null, null, null));
        assertThat(SqsCost.compare(a, failed).deltaUnitsPerScenario()).isNull();
    }

    @Test void rejectsImpossibleOrOverflowingMeasurements() {
        assertThat(side("a", 1, 65536, 2).sample()).isNull();
        assertThat(side("a", Long.MAX_VALUE, Long.MAX_VALUE, Long.MAX_VALUE).sample()).isNull();
    }

    @Test void genericReportCanMeasureLambdaWithoutSqs() {
        var usage = new SqsCost.AwsUsage(0, 0, 0, 0, 0, 1, 0, 1);
        var sample = new SqsCost.Sample("CAPTURED", "a".repeat(40), 0L, 0L, 0L, usage);
        var side = new SqsCost.Side("commit", sample);
        var sqs = SqsCost.compare(side, side);
        assertThat(sqs.status()).isEqualTo("NO_SENDS_OBSERVED");
        assertThat(SqsCost.awsComparison(sqs).status()).isEqualTo("MEASURED");
        var legacy = side("a", 0, 0, 0);
        assertThat(SqsCost.awsComparison(SqsCost.compare(legacy, side)).status()).isEqualTo("MISSING_EVIDENCE");
    }
}
