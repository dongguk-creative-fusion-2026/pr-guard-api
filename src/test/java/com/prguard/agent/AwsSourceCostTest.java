package com.prguard.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.prguard.analysis.*;
import com.prguard.execution.SqsCost;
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
    @Test void fixedResourcesHaveCostsWithoutTraffic() throws Exception {
        var base=Files.createDirectory(tmp.resolve("base")); var head=Files.createDirectory(tmp.resolve("head"));
        Files.writeString(head.resolve("stack.json"),"""
            {"Resources":{"Ingress":{"Type":"AWS::ElasticLoadBalancingV2::LoadBalancer"},
            "Password":{"Type":"AWS::SecretsManager::Secret"}}}
            """);
        Files.writeString(head.resolve("read.py"),"import boto3\nboto3.client('secretsmanager').get_secret_value()\n");
        var changes=AwsSourceCost.compare(new Checkout(null,base,head,"base","head"),
                List.of(file("stack.json","added"),file("read.py","added")));
        var evidence=new ObjectMapper().writeValueAsString(Map.of("awsSourceCost",changes));
        var items=AwsCostReview.build(evidence,null,0).items();
        assertThat(items).hasSize(3);
        for (var item:items) switch(item.change().operation()) {
            case "ApplicationLoadBalancer" -> assertThat(item.monthlyDeltaUsd()).isEqualByComparingTo("16.425");
            case "StoredSecret" -> assertThat(item.monthlyDeltaUsd()).isEqualByComparingTo("0.40");
            case "GetSecretValue" -> assertThat(item.monthlyDeltaUsd()).isNull();
            default -> throw new AssertionError(item);
        }
    }
    @Test void pricesSdkCapacityChangesWithoutRequestVolume() throws Exception {
        var base=Files.createDirectory(tmp.resolve("base")); var head=Files.createDirectory(tmp.resolve("head"));
        var python="import boto3\nec2=boto3.client('ec2')\nec2.run_instances(ImageId='ami-example', InstanceType='%s', MinCount=2, MaxCount=2)\n";
        Files.writeString(base.resolve("infra.py"),python.formatted("t3.micro"));
        Files.writeString(head.resolve("infra.py"),python.formatted("t3.small")+"ec2.create_nat_gateway(SubnetId=subnet)\n");
        Files.writeString(head.resolve("db.ts"),"""
            import { RDSClient, CreateDBInstanceCommand } from '@aws-sdk/client-rds';
            const db = new RDSClient({});
            db.send(new CreateDBInstanceCommand({DBInstanceClass:"db.t3.micro", Engine:"postgres", MultiAZ:false}));
            """);
        Files.writeString(head.resolve("Batch.java"),"""
            import software.amazon.awssdk.services.ec2.Ec2Client;
            class Batch { void provision(Ec2Client ec2) { ec2.runInstances(input); } }
            """);
        var changes=AwsSourceCost.compare(new Checkout(null,base,head,"base","head"),
                List.of(file("infra.py","modified"),file("db.ts","added"),file("Batch.java","added")));
        var items=AwsCostReview.build(new ObjectMapper().writeValueAsString(Map.of("awsSourceCost",changes)),null,0).items();
        assertThat(items).hasSize(5);
        var ec2=items.stream().filter(i->i.change().service().equals("ec2") && i.recurring()!=null).toList();
        assertThat(ec2).hasSize(3);
        assertThat(ec2.stream().map(i->i.recurring().before()).reduce(java.math.BigDecimal.ZERO,java.math.BigDecimal::add)).isEqualByComparingTo("15.184");
        assertThat(ec2.stream().map(i->i.recurring().after()).reduce(java.math.BigDecimal.ZERO,java.math.BigDecimal::add)).isEqualByComparingTo("63.218");
        assertThat(items.stream().filter(i->i.change().service().equals("rds")).findFirst().orElseThrow().monthlyDeltaUsd()).isEqualByComparingTo("13.14");
        assertThat(items.stream().filter(i->i.recurring()==null).findFirst().orElseThrow().pricing().needed()).contains("대수");
    }
    @Test void combinesProvisioningAndMeasuredSqsInOneReview() throws Exception {
        var base=Files.createDirectory(tmp.resolve("base"));
        var head=Files.createDirectory(tmp.resolve("head"));
        var send="import boto3\nsqs=boto3.client('sqs')\nsqs.send_message(QueueUrl=url,MessageBody='x' * %d)\n";
        Files.writeString(base.resolve("orders.py"),send.formatted(65536));
        Files.writeString(head.resolve("orders.py"),send.formatted(65537)
                +"ec2=boto3.client('ec2')\nec2.create_nat_gateway(SubnetId=subnet)\n");
        var changes=AwsSourceCost.compare(new Checkout(null,base,head,"base","head"),List.of(file("orders.py","modified")));
        var measured=SqsCost.compare(
                new SqsCost.Side("base",new SqsCost.Sample("CAPTURED","same",1L,65536L,1L)),
                new SqsCost.Side("head",new SqsCost.Sample("CAPTURED","same",1L,65537L,2L)));
        var evidence=new ObjectMapper().writeValueAsString(Map.of("awsSourceCost",changes));
        var review=AwsCostReview.build(evidence,measured,1_000_000);
        assertThat(review.items()).hasSize(2);
        assertThat(review.items().getFirst().recurring().after()).isEqualByComparingTo("32.85");
        assertThat(review.items().getLast().monthlyDeltaUsd()).isEqualByComparingTo("0.40");
        var blank=AwsCostReview.build(evidence,measured,0);
        assertThat(blank.items().getLast().monthlyDeltaUsd()).isNull();
        assertThat(blank.items().getLast().change().usdPerMillion()).isEqualTo(0.4);
    }
    private static ChangedFile file(String name,String status) {
        return new ChangedFile(name,status,0,0,null,null,null);
    }
}
