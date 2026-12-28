package com.prguard.evidence;

import com.prguard.index.RepoIndex;
import com.prguard.index.TypeInfo;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * 쿼리 관측 테스트: 데이터를 자동으로 채우고 조회 API 를 부르는 테스트 하나를 레포에 넣는다. LLM 없이 정한다.
 *
 * <p>레포에 따라 달라지는 것(테이블 구조 · API 목록 · 엔티티)은 여기서 추측하지 않고, 넣은 테스트가 실행 중인 앱과 DB 에서 읽는다.
 * 그래서 소스는 패키지 · 프로필 · 바뀐 메서드만 빼면 어느 레포에서나 같다 (resources/probes/PrGuardProbeQueryTest.java.txt).
 * 러너가 임시 PostgreSQL 을 띄우지 않았으면 테스트는 스스로 건너뛴다.
 */
public final class QueryProbePlanner {

    static final String SIMPLE_NAME = EvidenceTest.PROBE_PREFIX + "QueryTest";
    private static final String TEMPLATE = template();
    private static final Pattern SERVLET = Pattern.compile("spring-boot-starter-(web|webmvc|web-services|thymeleaf)(?![\\w-])");
    private static final Pattern PROFILES = Pattern.compile("@ActiveProfiles\\s*\\(\\s*(\"[\\w.-]+\")\\s*\\)");
    private static final Pattern NAME = Pattern.compile("[\\w.$#]+");
    private static final int MAX_CHANGED = 200;

    private QueryProbePlanner() {
    }

    /**
     * @param files   이번 PR 이 바꾼 파일
     * @param changed 이번 PR 이 바꾼 메서드
     * @param boot    Spring Boot 테스트 라이브러리가 있나
     */
    public static Optional<EvidenceTest> plan(Collection<String> files, List<EvidencePlan.Target> changed, RepoIndex head,
                                              Path headDir, boolean boot) {
        // 문서 · 테스트만 바뀐 PR 은 앱의 쿼리를 바꾸지 않는다. 매핑 어노테이션 · 설정 · 마이그레이션은 메서드가 아니어도 바꾼다
        if (!boot || files.stream().noneMatch(f -> ("/" + f).contains("/src/main/"))) {
            return Optional.empty();
        }
        List<TypeInfo> apps = head.types().values().stream()
                .filter(t -> !t.test() && t.annotations().stream().anyMatch(a -> a.contains("SpringBootApplication")))
                .toList();
        // 임시 DB 는 앱이 하나일 때만 뜬다
        if (apps.size() != 1) {
            return Optional.empty();
        }
        TypeInfo app = apps.get(0);
        int marker = app.file().indexOf("src/main/java/");
        String module = marker < 0 ? "" : app.file().substring(0, marker);
        String build = build(headDir) + build(headDir.resolve(module));
        if (marker < 0 || !build.contains("org.postgresql") || !SERVLET.matcher(build).find()) {
            return Optional.empty();
        }
        String fqn = app.fqn();
        String pkg = fqn.contains(".") ? fqn.substring(0, fqn.lastIndexOf('.')) : "";
        String names = changed.stream().map(EvidencePlan.Target::traced).filter(n -> NAME.matcher(n).matches())
                .distinct().limit(MAX_CHANGED).map(n -> "\"" + n + "\"").collect(Collectors.joining(", "));
        String code = TEMPLATE
                .replace("${PACKAGE}", pkg.isEmpty() ? "" : "package " + pkg + ";\n\n")
                .replace("${PROFILES}", profile(headDir.resolve(module))
                        .map(p -> "\n@org.springframework.test.context.ActiveProfiles(" + p + ")").orElse(""))
                .replace("${CHANGED}", names);
        String path = module + "src/test/java/" + (pkg.isEmpty() ? "" : pkg.replace('.', '/') + "/") + SIMPLE_NAME + ".java";
        return Optional.of(new EvidenceTest(path, (pkg.isEmpty() ? "" : pkg + ".") + SIMPLE_NAME, "조회 API 의 쿼리",
                "자동으로 채운 데이터에서 조회 API 가 실행하는 쿼리", code));
    }

    /** 앱 전체를 띄우는 기존 테스트가 쓰는 프로필. 그 프로필이 있어야 앱이 뜨는 레포가 많다 */
    private static Optional<String> profile(Path module) {
        Path tests = module.resolve("src/test");
        if (!Files.isDirectory(tests)) {
            return Optional.empty();
        }
        try (Stream<Path> walk = Files.walk(tests, 20)) {
            for (Path p : walk.filter(p -> p.toString().endsWith(".java")).sorted().limit(500).toList()) {
                String source = Files.readString(p, StandardCharsets.UTF_8);
                Matcher m = PROFILES.matcher(source);
                if (source.contains("@SpringBootTest") && m.find()) {
                    return Optional.of(m.group(1));
                }
            }
        } catch (IOException | UncheckedIOException e) {
            // 프로필 없이 띄워 본다
        }
        return Optional.empty();
    }

    private static String build(Path dir) {
        StringBuilder out = new StringBuilder();
        for (String name : List.of("build.gradle", "build.gradle.kts", "pom.xml", "gradle/libs.versions.toml")) {
            Path file = dir.resolve(name);
            try {
                out.append(Files.isRegularFile(file) ? Files.readString(file, StandardCharsets.UTF_8) : "");
            } catch (IOException e) {
                // 읽지 못한 파일은 없는 것으로 본다
            }
        }
        return out.toString();
    }

    private static String template() {
        try (InputStream in = QueryProbePlanner.class.getResourceAsStream("/probes/" + SIMPLE_NAME + ".java.txt")) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8).replace("\r\n", "\n");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
