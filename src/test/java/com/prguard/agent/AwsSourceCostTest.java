package com.prguard.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.prguard.analysis.*;
import com.prguard.workspace.Checkout;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.assertj.core.api.Assertions.assertThat;

class AwsSourceCostTest {
    @TempDir Path tmp;
    @Test void reportsAcrossSdksWithoutScenarioAndIgnoresRename() throws Exception {
        var base=Files.createDirectory(tmp.resolve("base")); var head=Files.createDirectory(tmp.resolve("head"));
        String setup="import boto3 as aws\ns = aws.client('secretsmanager')\n";
        Files.writeString(base.resolve("old.py"),setup+"s.get_secret_value(SecretId='a')\n");
        Files.copy(base.resolve("old.py"),head.resolve("same.py"));
        Files.writeString(head.resolve("new.py"),setup+"s.get_secret_value(SecretId='b')\n# s.describe_secret()\n");
        Files.writeString(head.resolve("stream.ts"),"""
            import { KinesisClient, PutRecordCommand as Put } from '@aws-sdk/client-kinesis';
            const k = new KinesisClient({});
            await k.send(new Put(input));
            """);
        Files.writeString(base.resolve("Worker.java"),"""
            import software.amazon.awssdk.services.kms.KmsClient;
            class Worker { KmsClient kms; void run() { kms.generateDataKey(request); } }
            """);
        var files=List.of(new ChangedFile("same.py","renamed",0,0,null,"old.py",null),
                file("new.py","added"),file("stream.ts","added"),file("Worker.java","removed"));
        var report=AwsSourceCost.compare(new Checkout(null,base,head,"a","b"),files);
        var json=new ObjectMapper().writeValueAsString(Map.of("awsSourceCost",report));
        var result=AwsCostReview.build(json,null,200_000);
        assertThat(result.items()).hasSize(3);
        assertThat(result.items().get(0).change().operation()).isEqualTo("PutRecord");
        assertThat(result.items().get(0).monthlyDeltaUsd()).isNull();
        assertThat(result.items().get(1).monthlyDeltaUsd()).isEqualByComparingTo("-0.60");
        assertThat(result.items().get(2).monthlyDeltaUsd()).isEqualByComparingTo("1");
        assertThat(result.items().get(2).change().before()).isOne();
        assertThat(result.items().get(2).change().after()).isEqualTo(2);
        Files.createDirectory(base.resolve(".prguard"));
        Files.writeString(base.resolve(".prguard/aws-cost-profile.json"),
                "{\"monthlyRuns\":400000,\"usdPerMillionRequests\":{\"kinesis/PutRecord\":2.5}}");
        var profiled=AwsSourceCost.compare(new Checkout(null,base,head,"a","b"),files);
        var withProfile=AwsCostReview.build(new ObjectMapper().writeValueAsString(Map.of("awsSourceCost",profiled)),null,200_000);
        assertThat(withProfile.monthlyRuns()).isEqualTo(400000);
        assertThat(withProfile.items().get(0).monthlyDeltaUsd()).isEqualByComparingTo("1");
    }
    @Test void pricesOfficialOpsAndExplainsUnmeteredCalls() {
        var prices = new RegionalPrices("us-east-1","");
        var cloudMap = prices.quote(AwsSourceCost.row("servicediscovery","DiscoverInstances",0,1,List.of(),"호출 위치"),1_000_000);
        assertThat(cloudMap.usdPerMillion()).isEqualByComparingTo("1");
        assertThat(cloudMap.url()).contains("AWSCloudMap").doesNotContain("/current/");
        assertThat(cloudMap.rateCode()).isNotBlank();
        var policy = prices.quote(AwsSourceCost.row("verifiedpermissions","GetPolicy",0,1,List.of(),"호출 위치"),1_000_000);
        assertThat(policy.usdPerMillion()).isPositive();
        var stream = prices.quote(AwsSourceCost.row("kinesis","PutRecord",0,1,List.of(),"호출 위치"),1_000_000);
        assertThat(stream.usdPerMillion()).isNull();
        assertThat(stream.needed()).contains("레코드별 크기");
        var queue = prices.quote(AwsSourceCost.row("sqs","SendMessage",1,2,List.of(),"호출 위치"),1_000_000);
        assertThat(queue.usdPerMillion()).isNull();
        assertThat(queue.needed()).contains("바이트");
        var seoul = new RegionalPrices("ap-northeast-2","");
        assertThat(seoul.quote(AwsSourceCost.row("s3","PutObject",1,2,List.of(),"호출 위치"),1_000_000).url())
                .contains("/ap-northeast-2/");
    }
    private static ChangedFile file(String name,String status) {
        return new ChangedFile(name,status,0,0,null,null,null);
    }
}
