package com.prguard.execution;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;

@Service
public class SqsCostService {
    private final TestRunRepository runs;
    private final ObjectMapper mapper;

    public SqsCostService(TestRunRepository runs, ObjectMapper mapper) {
        this.runs = runs;
        this.mapper = mapper;
    }

    public SqsCost.Comparison forReview(long id, String headSha) {
        SqsCost.Side base = null;
        SqsCost.Side head = null;
        for (var row : runs.costSamples(id)) {
            SqsCost.Sample sample = null;
            if (row.sample() != null) {
                try {
                    sample = SqsCost.parse(mapper.readTree(row.sample()));
                } catch (JsonProcessingException e) {
                    throw new IllegalStateException("Invalid stored SQS JSON", e);
                }
            }
            var side = new SqsCost.Side(row.sha(), sample);
            if ("BASE".equals(row.side())) base = side;
            if ("HEAD".equals(row.side()) && headSha.equals(row.sha())) head = side;
        }
        return SqsCost.compare(base, head);
    }
}
