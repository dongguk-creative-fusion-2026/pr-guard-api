package com.prguard.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.prguard.analysis.AwsSourceCost.Row;
import com.prguard.workspace.PrivateWorkDirectory;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class RegionalPrices {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(RegionalPrices.class);
    private final String region;
    private final String refreshScript;
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("aws-price-refresh").factory());
    private volatile JsonNode catalog;

    public RegionalPrices(@Value("${prguard.cost.region:us-east-1}") String region,
                          @Value("${prguard.cost.refresh-script:cli/refresh_pr_prices.py}") String refreshScript) {
        if (!region.matches("[a-z]{2}(?:-[a-z0-9]++){1,6}-[0-9]++")) throw new IllegalArgumentException("Invalid AWS region");
        this.region = region;
        this.refreshScript = refreshScript;
        try (var input = getClass().getResourceAsStream("/pr-prices-" + region + ".json")) {
            catalog = input == null ? JSON.createObjectNode() : JSON.readTree(input).path("services");
        } catch (IOException e) { throw new IllegalStateException(e); }
    }
    @PostConstruct void start() {
        if (Files.isRegularFile(Path.of(refreshScript)))
            scheduler.scheduleWithFixedDelay(this::refresh,0,24,TimeUnit.HOURS);
    }
    @PreDestroy void close() { scheduler.shutdownNow(); }

    private void refresh() {
        Path dir = null;
        Process process = null;
        try {
            dir = PrivateWorkDirectory.create("prguard-price-list");
            Path sdk = dir.resolve("operations.json"), out = dir.resolve("prices.json");
            try (var stream = getClass().getResourceAsStream("/aws-operations.json")) { Files.copy(stream,sdk); }
            String python = System.getProperty("os.name").startsWith("Windows") ? "python" : "python3";
            process = new ProcessBuilder(python,refreshScript,"--region",region,"--sdk",sdk.toString(),
                    "--output",out.toString()).inheritIO().start();
            if (!process.waitFor(15,TimeUnit.MINUTES) || process.exitValue()!=0)
                throw new IOException("AWS price refresh incomplete");
            var next = JSON.readTree(out.toFile());
            if (!region.equals(next.path("region").asText()) || next.path("services").isEmpty())
                throw new IOException("Incomplete regional catalog");
            catalog = next.get("services");
        } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        catch (IOException e) { log.warn("AWS 요금표 갱신 실패 ({}): {}", region,e.getMessage()); }
        finally {
            if (process != null && process.isAlive()) process.destroyForcibly();
            if (dir != null) try {
                for (String file : List.of("operations.json","prices.json","prices.tmp")) Files.deleteIfExists(dir.resolve(file));
                Files.deleteIfExists(dir);
            } catch (IOException e) { log.debug("요금표 임시 파일 정리 실패",e); }
        }
    }
    String region() { return region; }
    public record Quote(BigDecimal usdPerMillion, String url, String published, String rateCode, String needed, BigDecimal maxUnits) {
        Quote(BigDecimal rate,String url,String published,String code,String needed) {
            this(rate,url,published,code,needed,null);
        }
    }
    AwsCostReview.Item recurring(Row row) {
        var offer = catalog.path(row.service());
        var meter = offer.path("recurring").path(row.operation());
        var rate = meter.has("rate") ? new BigDecimal(meter.get("rate").asText()) : null;
        String needed = "리전별 리소스 유지 단가가 필요합니다.";
        if (row.operation().endsWith("설정 확인 필요")) {
            needed = switch (row.operation().split(" · ")[0]) {
                case "RunInstances" -> "인스턴스 유형·확정 대수·구매 방식 확인 필요";
                case "CreateDBInstance" -> "DB 클래스·엔진·Multi-AZ 설정 확인 필요";
                default -> "NAT 배치 모드와 가용 영역 수 확인 필요";
            };
        }
        var quote = new Quote(null,offer.path("url").asText(null),offer.path("date").asText(null),
                meter.path("rateCode").asText(null),rate == null ? needed : null);
        if (rate == null) return new AwsCostReview.Item(row,null,quote,null);
        var hours = meter.path("unit").asText().equals("Hrs") ? 730 : 1;
        var perMonth = rate.multiply(BigDecimal.valueOf(hours));
        var before = perMonth.multiply(BigDecimal.valueOf(row.before()));
        var after = perMonth.multiply(BigDecimal.valueOf(row.after()));
        return new AwsCostReview.Item(row,after.subtract(before),quote,
                new AwsCostReview.Recurring(rate,hours,before,after));
    }

    Quote quote(Row row, long volume) {
        var offer = catalog.path(row.service());
        var meter = offer.path("operations").path(row.operation());
        String url = offer.path("url").asText(null);
        String date = offer.path("date").asText(null);
        String code = meter.path("rateCode").asText(null);
        String needed = null;
        if (offer.isMissingNode()) needed = "해당 리전의 AWS 서비스 요금표와 이 API에 대응하는 청구 사용 유형(UsageType)이 필요합니다.";
        if (meter.has("price")) {
            var peak = BigDecimal.valueOf(Math.max(row.before(),row.after())).multiply(BigDecimal.valueOf(volume));
            String end = meter.get("end").asText();
            if (!end.equals("Inf") && peak.compareTo(new BigDecimal(end))>0)
                needed = "요금 구간별 계산을 위해 변경 전후 계정 전체 월간 요청량이 필요합니다.";
            else if (row.unit().equals("호출 위치") && Set.of("sqs","sns","lambda").contains(row.service()))
                needed = switch(row.service()) {
                    case "lambda" -> "호출 방식(동기·비동기)과 호출별 페이로드 바이트가 필요합니다.";
                    case "sqs" -> "큐 유형과 메시지별 본문·속성 바이트가 필요합니다.";
                    default -> "토픽 유형과 메시지별 페이로드 바이트가 필요합니다.";
                };
            else return new Quote(new BigDecimal(meter.get("price").asText()).movePointRight(6),url,date,code,null,
                    end.equals("Inf") ? null : new BigDecimal(end));
        }
        if (needed==null || !meter.has("price")) {
            String hint = switch(row.service()) {
                case "kinesis" -> "스트림 용량 모드, 레코드별 크기와 월간 수집·조회 GB, 샤드 수·운영 시간이 필요합니다.";
                case "dynamodb" -> "용량 모드, 항목 크기와 읽기 일관성 또는 월간 읽기·쓰기 요청 단위가 필요합니다.";
                case "bedrockruntime","bedrock" -> "모델 ID, 추론 모드, 요청당 입력·출력 토큰 수(이미지·오디오는 해당 사용량)가 필요합니다.";
                case "ec2","rds" -> "인스턴스 유형·개수, 운영체제 또는 DB 엔진, 변경 전후 가동 시간이 필요합니다.";
                case "s3" -> "스토리지 클래스, 객체 바이트와 보관 기간 또는 전송 경로·바이트가 필요합니다.";
                case "events","pipes" -> "이벤트 유형, 배치당 이벤트 수와 이벤트별 페이로드 크기(바이트)가 필요합니다.";
                case "athena" -> "쿼리별 스캔 바이트와 과금 모드가 필요합니다.";
                case "textract" -> "문서 페이지 수와 사용한 분석 기능이 필요합니다.";
                case "rekognition" -> "분석한 이미지 수 또는 영상 길이, 요청 기능과 기존 월간 사용 구간이 필요합니다.";
                case "ses","sesv2" -> "메시지별 수신자 수와 첨부 파일 데이터량이 필요합니다.";
                case "polly","translate" -> "입력 문자 수와 음성 엔진 또는 번역 모드가 필요합니다.";
                case "logs" -> "로그 클래스와 변경 전후 수집·스캔 데이터량(GB)이 필요합니다.";
                case "stepfunctions" -> "워크플로 유형과 상태 전환 수 또는 메모리·실행 시간이 필요합니다.";
                default -> null;
            };
            if (hint!=null) needed=hint;
            else if (needed==null) {
                var units = meter.has("units") ? meter.get("units") : offer.path("units");
                List<String> names=new ArrayList<>();
                units.forEach(n -> { if (names.size()<8) names.add(n.asText()); });
                needed = names.isEmpty() ? "API에 해당하는 청구 사용 유형(UsageType)과 변경 전후 사용량이 필요합니다."
                        : "해당 API의 SKU·사용 유형과 변경 전후 사용량이 필요합니다. 요금표 단위 후보: " + String.join(", ",names);
            }
        }
        return new Quote(null,url,date,code,needed);
    }
}
