package com.prguard.execution;

import com.fasterxml.jackson.databind.JsonNode;

/** Gross Standard SendMessage request units for a single fixed scenario. */
public final class SqsCost {
    private SqsCost() {}

    public record AwsUsage(long s3Put, long s3Get, long s3Head, long s3UploadedBytes, long s3NewObjectBytes, long lambdaSync,
                           long lambdaAsync, long lambdaRequestUnits) {}
    public record Sample(String status, String scenarioTree, Long sendCalls, Long payloadBytes, Long requestUnits,
                         AwsUsage awsUsage) {
        public Sample(String status, String tree, Long calls, Long bytes, Long units) {
            this(status, tree, calls, bytes, units, null);
        }
    }
    public record Side(String sha, Sample sample) {}
    public record Comparison(String status, Side base, Side head, Long deltaUnitsPerScenario) {}
    public record AwsComparison(String status, Side base, Side head) {}

    public static AwsComparison awsComparison(Comparison sqs) {
        if (sqs == null) return null;
        String status = sqs.status();
        if ("NO_SENDS_OBSERVED".equals(status)) {
            var a = sqs.base().sample().awsUsage();
            var b = sqs.head().sample().awsUsage();
            if (a == null || b == null) status = "MISSING_EVIDENCE";
            else status = calls(a) + calls(b) > 0 ? "MEASURED" : "NO_CALLS_OBSERVED";
        }
        return new AwsComparison(status, sqs.base(), sqs.head());
    }

    private static long calls(AwsUsage usage) {
        return usage.s3Put() + usage.s3Get() + usage.s3Head() + usage.lambdaSync() + usage.lambdaAsync();
    }

    static Sample parse(JsonNode json) {
        if (json == null) return null;
        String tree = json.path("scenarioTree").asText("");
        if (!tree.matches("[0-9a-f]{40}|[0-9a-f]{64}")) return null;
        String status = json.path("status").asText();
        if ("SCENARIO_FAILED".equals(status)) return new Sample(status, tree, null, null, null);
        if (!"CAPTURED".equals(status)) return null;
        for (String key : new String[] {"sendCalls", "payloadBytes", "requestUnits"}) {
            JsonNode value = json.path(key);
            if (!value.isIntegralNumber() || !value.canConvertToLong() || value.longValue() < 0) return null;
        }
        long calls = json.get("sendCalls").longValue();
        long bytes = json.get("payloadBytes").longValue();
        long units = json.get("requestUnits").longValue();
        // Bound runner-provided counters and reject impossible payload/unit combinations.
        if (calls > Integer.MAX_VALUE || bytes < calls || bytes > calls * 1048576L ||
                units < calls || units > calls * 16L || units > bytes ||
                bytes > units * 65536L || bytes < (units - calls) * 65536L + calls) return null;
        JsonNode ext = json.get("awsUsage");
        AwsUsage usage = null;
        if (ext != null && !ext.isNull()) {
            for (var field : AwsUsage.class.getRecordComponents()) {
                var n = ext.path(field.getName());
                if (!n.isIntegralNumber() || !n.canConvertToLong() || n.longValue() < 0 ||
                        n.longValue() > (1L << 53) - 1) return null;
            }
            usage = new AwsUsage(ext.get("s3Put").longValue(), ext.get("s3Get").longValue(),
                    ext.get("s3Head").longValue(), ext.get("s3UploadedBytes").longValue(),
                    ext.get("s3NewObjectBytes").longValue(), ext.get("lambdaSync").longValue(), ext.get("lambdaAsync").longValue(),
                    ext.get("lambdaRequestUnits").longValue());
            if (usage.lambdaRequestUnits() < usage.lambdaSync() + usage.lambdaAsync() ||
                    usage.lambdaRequestUnits() > usage.lambdaSync() + 13 * usage.lambdaAsync()) return null;
        }
        return new Sample(status, tree, calls, bytes, units, usage);
    }

    public static Comparison compare(Side base, Side head) {
        if (base == null || head == null || base.sample() == null || head.sample() == null)
            return new Comparison("MISSING_EVIDENCE", base, head, null);
        Sample a = base.sample(), b = head.sample();
        if (!a.status().equals("CAPTURED") || !b.status().equals("CAPTURED"))
            return new Comparison("SCENARIO_FAILED", base, head, null);
        if (!a.scenarioTree().equals(b.scenarioTree()))
            return new Comparison("SCENARIO_CHANGED", base, head, null);
        if (a.sendCalls() == 0 && b.sendCalls() == 0)
            return new Comparison("NO_SENDS_OBSERVED", base, head, null);
        return new Comparison("MEASURED", base, head, b.requestUnits() - a.requestUnits());
    }
}
