package com.prguard.evidence;

import static org.assertj.core.api.Assertions.assertThat;

import com.prguard.index.JavaIndexer;
import java.io.IOException;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import javax.tools.JavaCompiler;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class QueryProbePlannerTest {

    private static final String BUILD = """
            implementation 'org.springframework.boot:spring-boot-starter-web'
            runtimeOnly 'org.postgresql:postgresql'
            """;
    private static final List<String> MAIN = List.of("src/main/java/a/shop/Order.java");

    @TempDir
    Path root;

    private Optional<EvidenceTest> plan(String module, String build, List<String> files) throws IOException {
        write(module + "build.gradle", build);
        write(module + "src/main/java/a/shop/App.java",
                "package a.shop; @org.springframework.boot.autoconfigure.SpringBootApplication class App { }");
        return QueryProbePlanner.plan(files,
                List.of(new EvidencePlan.Target("a.shop.OrderApi#list()", "a.shop.OrderApi#list", "MODIFIED", "x", 1)),
                new JavaIndexer().index(root), root, true);
    }

    @Test
    void plan_postgresWebApp_putsOneTestNextToTheApp() throws IOException {
        EvidenceTest test = plan("api/", BUILD, MAIN).orElseThrow();

        assertThat(test.path()).isEqualTo("api/src/test/java/a/shop/PrGuardProbeQueryTest.java");
        assertThat(test.className()).isEqualTo("a.shop.PrGuardProbeQueryTest");
        assertThat(test.probe()).isTrue();
        assertThat(test.code()).startsWith("package a.shop;").contains("Set.of(\"a.shop.OrderApi#list\")")
                .doesNotContain("${").doesNotContain("ActiveProfiles");
    }

    @Test
    void plan_mappingOrMigrationChange_isCovered_docsAndTestsAreNot() throws IOException {
        assertThat(plan("", BUILD, List.of("src/main/resources/db/migration/V2__x.sql"))).isPresent();
        assertThat(plan("", BUILD, List.of("README.md", "src/test/java/a/shop/OrderTest.java"))).isEmpty();
    }

    @Test
    void plan_withoutPostgresOrServlet_isEmpty() throws IOException {
        assertThat(plan("", "implementation 'org.springframework.boot:spring-boot-starter-web'", MAIN)).isEmpty();
        assertThat(plan("", BUILD.replace("starter-web", "starter-webflux"), MAIN)).isEmpty();
    }

    @Test
    void plan_severalApps_isEmpty() throws IOException {
        write("other/src/main/java/b/App.java", "package b; @SpringBootApplication class App { }");
        assertThat(plan("", BUILD, MAIN)).isEmpty();
    }

    @Test
    void plan_usesTheProfileOfExistingBootTests() throws IOException {
        write("src/test/java/a/shop/AppTest.java", "package a.shop; @SpringBootTest @ActiveProfiles(\"test\") class AppTest { }");
        assertThat(plan("", BUILD, MAIN).orElseThrow().code()).contains("ActiveProfiles(\"test\")");
    }

    /** 컴파일되지 않으면 다른 증거 테스트까지 함께 버려진다 */
    @Test
    void plan_generatedTest_compiles() throws IOException {
        write("src/test/java/a/shop/AppTest.java", "package a.shop; @SpringBootTest @ActiveProfiles(\"test\") class AppTest { }");
        EvidenceTest test = plan("", BUILD, MAIN).orElseThrow();
        write(test.path(), test.code());
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        StringWriter errors = new StringWriter();
        try (StandardJavaFileManager files = compiler.getStandardFileManager(null, null, null)) {
            boolean ok = compiler.getTask(errors, files, null, List.of("--release", "17", "-classpath",
                            System.getProperty("java.class.path"), "-d", Files.createDirectories(root.resolve("out")).toString(),
                            "-proc:none"), null, files.getJavaFileObjects(root.resolve(test.path()))).call();
            assertThat(ok).as(errors.toString()).isTrue();
        }
    }

    private void write(String path, String content) throws IOException {
        Path p = root.resolve(path);
        Files.createDirectories(p.getParent());
        Files.writeString(p, content);
    }
}
