package com.prguard.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.prguard.analysis.AwsSourceCost;
import com.prguard.analysis.AwsSourceCost.Row;
import com.prguard.execution.SqsCost;
import java.math.BigDecimal;
import java.util.*;

public record AwsCostReview(long monthlyRuns, String region, List<Item> items, List<String> notes) {
    private static final ObjectMapper JSON = new ObjectMapper();
    public record Recurring(BigDecimal unitRate,int periodsPerMonth,BigDecimal before,BigDecimal after) {}
    public record Item(Row change, BigDecimal monthlyDeltaUsd, RegionalPrices.Quote pricing, Recurring recurring) {}
    static AwsCostReview build(String evidence,SqsCost.Comparison measured,long monthlyRuns) {
        return build(evidence,measured,monthlyRuns,new RegionalPrices("us-east-1",""));
    }
    static AwsCostReview build(String evidence,SqsCost.Comparison measured,long monthlyRuns,RegionalPrices prices) {
        List<String> notes = new ArrayList<>();
        Map<String,Row> rows = new TreeMap<>();
        Long projectVolume = null;
        try {
            var node = evidence == null ? null : JSON.readTree(evidence).get("awsSourceCost");
            if (node == null || node.isNull()) notes.add("이 리뷰에는 SDK 소스 비교 기록이 없습니다.");
            else {
                var report = JSON.treeToValue(node,AwsSourceCost.Report.class);
                report.rows().forEach(row -> rows.put(row.service()+"/"+row.operation(),row));
                notes.addAll(report.notes());
                projectVolume = report.monthlyRuns();
            }
        } catch (java.io.IOException e) { notes.add("저장된 비용 근거를 읽지 못했습니다."); }

        if (measured != null && Set.of("MEASURED","NO_SENDS_OBSERVED").contains(measured.status())) {
            var a=measured.base().sample(); var b=measured.head().sample();
            measured(rows,"sqs","SendMessage",a.requestUnits(),b.requestUnits(),
                    "전송 "+a.sendCalls()+" → "+b.sendCalls()+"회, "+a.payloadBytes()+" → "+b.payloadBytes()+"바이트");
            var x=a.awsUsage(); var y=b.awsUsage();
            if(x!=null && y!=null) {
                measured(rows,"lambda","Invoke",x.lambdaRequestUnits(),y.lambdaRequestUnits(),"동기·비동기 요청 단위");
                measured(rows,"s3","PutObject",x.s3Put(),y.s3Put(),"S3 Standard PUT 요청");
                measured(rows,"s3","GetObject",x.s3Get(),y.s3Get(),"S3 Standard GET 요청");
                measured(rows,"s3","HeadObject",x.s3Head(),y.s3Head(),"S3 Standard HEAD 요청");
                if(x.s3NewObjectBytes()!=y.s3NewObjectBytes())
                    rows.put("s3/Storage",AwsSourceCost.row("s3","Storage",x.s3NewObjectBytes(),y.s3NewObjectBytes(),
                            List.of("실행당 신규 객체 바이트. 보관 기간이 필요합니다."),"바이트"));
            }
        }
        long volume = projectVolume == null ? monthlyRuns : projectVolume;
        List<Item> items = new ArrayList<>();
        for (var r : rows.values()) {
            if ("리소스".equals(r.unit())) {
                items.add(prices.recurring(r));
                continue;
            }
            var quote = prices.quote(r,volume);
            BigDecimal rate = quote.usdPerMillion();
            boolean custom = rate == null && r.usdPerMillion()!=null && r.priceUrl()==null;
            if (custom) rate = BigDecimal.valueOf(r.usdPerMillion());
            var change = new Row(r.service(),r.operation(),r.before(),r.after(),r.evidence(),
                    rate==null ? null : rate.doubleValue(),custom || rate==null ? null : quote.url(),r.unit());
            var amount = rate==null ? null : rate.multiply(BigDecimal.valueOf(r.after()-r.before()))
                    .multiply(BigDecimal.valueOf(volume)).movePointLeft(6);
            if (volume <= 0) {
                amount = null;
                if (rate != null) quote = new RegionalPrices.Quote(quote.usdPerMillion(),quote.url(),quote.published(),quote.rateCode(),
                        "월 사용량 미입력",quote.maxUnits());
            }
            items.add(new Item(change,amount,quote,null));
        }
        return new AwsCostReview(volume,prices.region(),items,notes);
    }
    private static void measured(Map<String,Row> rows,String service,String op,long a,long b,String detail) {
        String key=service+"/"+op;
        if (a == b) {
            if (a > 0) rows.remove(key);
            return;
        }
        List<String> evidence=new ArrayList<>(List.of(detail));
        if(rows.containsKey(key)) evidence.addAll(rows.get(key).evidence());
        rows.put(key,AwsSourceCost.row(service,op,a,b,evidence,"실측 과금 단위"));
    }
}
