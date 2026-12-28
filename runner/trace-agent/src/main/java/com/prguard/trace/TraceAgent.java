package com.prguard.trace;

import static net.bytebuddy.matcher.ElementMatchers.failSafe;
import static net.bytebuddy.matcher.ElementMatchers.hasSuperType;
import static net.bytebuddy.matcher.ElementMatchers.isAbstract;
import static net.bytebuddy.matcher.ElementMatchers.isConstructor;
import static net.bytebuddy.matcher.ElementMatchers.isMethod;
import static net.bytebuddy.matcher.ElementMatchers.isNative;
import static net.bytebuddy.matcher.ElementMatchers.isPublic;
import static net.bytebuddy.matcher.ElementMatchers.isSynthetic;
import static net.bytebuddy.matcher.ElementMatchers.nameContains;
import static net.bytebuddy.matcher.ElementMatchers.nameStartsWith;
import static net.bytebuddy.matcher.ElementMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.namedOneOf;
import static net.bytebuddy.matcher.ElementMatchers.not;
import static net.bytebuddy.matcher.ElementMatchers.takesArgument;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;
import static net.bytebuddy.matcher.ElementMatchers.takesNoArguments;

import java.io.File;
import java.lang.instrument.Instrumentation;
import java.util.ArrayList;
import java.util.List;
import java.util.jar.JarFile;
import net.bytebuddy.agent.builder.AgentBuilder;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.implementation.bytecode.assign.Assigner;
import net.bytebuddy.matcher.ElementMatcher;

/**
 * 테스트가 도는 동안 프로젝트 패키지의 실제 함수 호출(누가 누구를 몇 번)과 테스트별로 지나간 함수를 기록한다.
 *
 *   TRACE_PACKAGES  기록할 패키지 (쉼표로 구분, 예: com.example.board)
 *   TRACE_DIR       결과를 쓸 디렉터리 (JVM 마다 trace-{pid}.json)
 *   TRACE_SQL       (선택) on 이면 DB 로 보낸 SQL 도 기록한다 (sql-{pid}.json, {@link SqlRecorder})
 *
 * 앞의 둘 중 하나라도 없으면 아무것도 하지 않는다. JAVA_TOOL_OPTIONS 로 모든 JVM 에 붙으므로
 * 빌드 도구 JVM 에도 붙지만, 그쪽에는 프로젝트 클래스가 없어 빈 결과만 남는다.
 */
public final class TraceAgent {

    private TraceAgent() {
    }

    public static void premain(String args, Instrumentation inst) {
        // 에이전트 오류가 JVM 을 죽이면 테스트도 못 돈다. 무슨 일이 있어도 기록만 포기한다
        try {
            install(inst);
        } catch (Throwable e) {
            System.err.println("[prguard-trace] 호출 기록을 끔: " + e);
        }
    }

    private static void install(Instrumentation inst) {
        String packages = System.getenv("TRACE_PACKAGES");
        String dir = System.getenv("TRACE_DIR");
        if (packages == null || packages.isBlank() || dir == null || dir.isBlank()) {
            return;
        }
        try {
            // 기록기(Recorder)는 어느 클래스 로더에서 불려도 한 벌만 있어야 하므로 부트스트랩에 올린다.
            // jar 전체를 올리면 ByteBuddy 가 두 벌이 되어 충돌하므로 Recorder 클래스만 따로 작은 jar 로 만들어 올린다.
            // Recorder 를 처음 참조하기 전에 해야 한다
            inst.appendToBootstrapClassLoaderSearch(recorderJar());
        } catch (Exception e) {
            System.err.println("[prguard-trace] 부트스트랩 등록 실패: " + e);
            return;
        }
        List<String> prefixes = new ArrayList<>();
        for (String p : packages.split(",")) {
            if (!p.isBlank()) {
                prefixes.add(p.strip() + ".");
            }
        }
        Recorder.init(dir);
        AgentBuilder agent = new AgentBuilder.Default();
        // TRACE_DEBUG 가 있으면 클래스 변환 실패를 stderr 로 보인다
        if (System.getenv("TRACE_DEBUG") != null) {
            agent = agent.with(AgentBuilder.Listener.StreamWriting.toSystemError().withErrorsOnly());
        }
        agent
                .ignore(nameStartsWith("com.prguard.trace.").or(nameStartsWith("net.bytebuddy.")))
                .type(type -> !type.isInterface() && !type.isAnnotation() && matches(type.getName(), prefixes))
                .transform((builder, type, loader, module, domain) -> builder
                        .visit(Advice.to(MethodAdvice.class)
                                .on(isMethod().and(not(isAbstract())).and(not(isNative())).and(not(isSynthetic()))))
                        .visit(Advice.to(ConstructorAdvice.class).on(isConstructor())))
                .installOn(inst);
        Runtime.getRuntime().addShutdownHook(new Thread(Recorder::dump, "prguard-trace-dump"));
        if ("on".equals(System.getenv("TRACE_SQL"))) {
            try {
                installSql(inst, dir);
            } catch (Throwable e) {
                // 호출 기록은 그대로 둔다
                System.err.println("[prguard-trace] SQL 기록을 끔: " + e);
            }
            try {
                installOffline(inst);
            } catch (Throwable e) {
                // prguard.offline.ready 가 없으면 관측 테스트가 쓰기 요청을 보내지 않는다
                System.err.println("[prguard-trace] 외부 접속 차단을 끔: " + e);
            }
        }
    }

    /** JDBC 드라이버 · 커넥션 풀의 문장 실행과 서블릿 요청의 시작 · 끝에 끼워 넣는다 */
    private static void installSql(Instrumentation inst, String dir) {
        SqlRecorder.init(dir);
        ElementMatcher.Junction<MethodDescription> sqlFirst = takesArgument(0, String.class);
        AgentBuilder agent = new AgentBuilder.Default().disableClassFormatChanges();
        if (System.getenv("TRACE_DEBUG") != null) {
            agent = agent.with(AgentBuilder.Listener.StreamWriting.toSystemError().withErrorsOnly());
        }
        agent
                .ignore(nameStartsWith("com.prguard.trace.").or(nameStartsWith("net.bytebuddy.")))
                // 상위 타입을 찾는 일은 비싸서 이름으로 먼저 거른다. JDK 프록시처럼 이름이 다른 껍데기는 안쪽 드라이버가 기록된다
                .type(nameContains("Statement").and(failSafe(hasSuperType(named("java.sql.Statement")))))
                .transform((builder, type, loader, module, domain) -> builder
                        .visit(Advice.to(ExecuteAdvice.class).on(isPublic().and(not(isAbstract()))
                                .and(namedOneOf("execute", "executeQuery", "executeUpdate", "executeLargeUpdate",
                                        "executeBatch", "executeLargeBatch"))
                                .and(takesNoArguments().or(sqlFirst))))
                        .visit(Advice.to(BatchAdvice.class).on(isPublic().and(not(isAbstract()))
                                .and(named("addBatch")).and(takesArguments(String.class)))))
                .type(nameContains("Connection").and(failSafe(hasSuperType(named("java.sql.Connection")))))
                .transform((builder, type, loader, module, domain) -> builder
                        .visit(Advice.to(PrepareAdvice.class).on(isPublic().and(not(isAbstract()))
                                .and(namedOneOf("prepareStatement", "prepareCall")).and(sqlFirst))))
                .type(namedOneOf("jakarta.servlet.http.HttpServlet", "javax.servlet.http.HttpServlet"))
                .transform((builder, type, loader, module, domain) -> builder
                        .visit(Advice.to(RequestAdvice.class).on(isPublic().and(named("service")).and(takesArguments(2)))))
                .installOn(inst);
        Runtime.getRuntime().addShutdownHook(new Thread(SqlRecorder::dump, "prguard-sql-dump"));
    }

    /**
     * 시스템 속성 prguard.offline 이 true 인 동안 이 컴퓨터 밖으로 나가는 TCP 연결을 막는다. 관측 테스트가 등록 · 수정 · 삭제 API 를
     * 부를 때 켜서, 앱이 메일 · 결제 · 웹훅 같은 진짜 외부 서비스를 부르지 못하게 한다. 평소에는 아무것도 바꾸지 않는다.
     */
    private static void installOffline(Instrumentation inst) {
        java.util.concurrent.atomic.AtomicReference<Throwable> failed = new java.util.concurrent.atomic.AtomicReference<>();
        java.util.Set<String> done = java.util.concurrent.ConcurrentHashMap.newKeySet();
        String[] types = {"java.net.Socket", "sun.nio.ch.SocketChannelImpl", "sun.nio.ch.AsynchronousSocketChannelImpl"};
        java.lang.instrument.ClassFileTransformer transformer = new AgentBuilder.Default().disableClassFormatChanges()
                .with(AgentBuilder.RedefinitionStrategy.RETRANSFORMATION)
                .with(new AgentBuilder.Listener.Adapter() {
                    @Override
                    public void onTransformation(net.bytebuddy.description.type.TypeDescription type, ClassLoader loader,
                                                 net.bytebuddy.utility.JavaModule module, boolean loaded,
                                                 net.bytebuddy.dynamic.DynamicType dynamicType) {
                        done.add(type.getName());
                    }

                    @Override
                    public void onError(String type, ClassLoader loader, net.bytebuddy.utility.JavaModule module,
                                        boolean loaded, Throwable error) {
                        failed.set(error);
                    }
                })
                .ignore(net.bytebuddy.matcher.ElementMatchers.none())
                .type(namedOneOf(types))
                .transform((builder, type, loader, module, domain) -> builder
                        .visit(Advice.to(ConnectAdvice.class).on(isPublic().and(named("connect"))
                                .and(takesArgument(0, java.net.SocketAddress.class)))))
                .installOn(inst);
        for (String type : types) {
            try {
                Class.forName(type);
            } catch (ClassNotFoundException e) {
                failed.set(e);
            }
        }
        // 세 클래스는 이미 바뀌었다. 남겨 두면 다른 클래스를 읽을 때마다 거쳐 가 앱이 느리게 뜬다
        inst.removeTransformer(transformer);
        if (failed.get() != null || done.size() < types.length) {
            throw new IllegalStateException("바꾼 클래스 " + done, failed.get());
        }
        System.setProperty("prguard.offline.ready", "true");
    }

    /** 기록기(Recorder · SqlRecorder)와 그 안쪽 클래스만 담은 임시 jar */
    private static JarFile recorderJar() throws java.io.IOException {
        File tmp = File.createTempFile("prguard-trace-recorder", ".jar");
        tmp.deleteOnExit();
        try (java.util.jar.JarOutputStream out = new java.util.jar.JarOutputStream(new java.io.FileOutputStream(tmp))) {
            for (String type : new String[] {"Recorder", "Recorder$Stack", "SqlRecorder", "SqlRecorder$Context",
                    "SqlRecorder$Unit", "SqlRecorder$Ref"}) {
                String name = "com/prguard/trace/" + type + ".class";
                try (java.io.InputStream in = TraceAgent.class.getClassLoader().getResourceAsStream(name)) {
                    if (in == null) {
                        throw new java.io.IOException("클래스 없음: " + name);
                    }
                    out.putNextEntry(new java.util.jar.JarEntry(name));
                    in.transferTo(out);
                    out.closeEntry();
                }
            }
        }
        return new JarFile(tmp);
    }

    static boolean matches(String name, List<String> prefixes) {
        // Mockito · Spring CGLIB · Hibernate 가 런타임에 만든 클래스는 코드에 없는 함수라 뺀다
        if (name.contains("$MockitoMock$") || name.contains("$$") || name.contains("$ByteBuddy$")
                || name.contains("$HibernateProxy")) {
            return false;
        }
        for (String p : prefixes) {
            if (name.startsWith(p)) {
                return true;
            }
        }
        return false;
    }

    /** 소켓 연결. JDK 클래스 안에 들어가므로 JDK 타입만 쓴다 */
    public static final class ConnectAdvice {

        private ConnectAdvice() {
        }

        @Advice.OnMethodEnter
        public static void enter(@Advice.Argument(0) java.net.SocketAddress address) throws java.io.IOException {
            if (Boolean.getBoolean("prguard.offline") && address instanceof java.net.InetSocketAddress
                    && (((java.net.InetSocketAddress) address).isUnresolved()
                    || !((java.net.InetSocketAddress) address).getAddress().isLoopbackAddress())) {
                throw new java.net.ConnectException("PR Guard: 자동 요청 중에는 외부 접속을 막습니다");
            }
        }
    }

    /** 각 메서드 앞뒤에 끼워 넣는 코드 */
    public static final class MethodAdvice {

        private MethodAdvice() {
        }

        @Advice.OnMethodEnter(suppress = Throwable.class)
        public static int enter(@Advice.Origin("#t\\##m") String id) {
            return Recorder.enter(id);
        }

        @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
        public static void exit(@Advice.Enter int depth) {
            Recorder.exit(depth);
        }
    }

    /**
     * 생성자용. 생성자는 예외를 잡는 코드로 감쌀 수 없어 정상 종료 때만 빠져나온다.
     * 예외로 끝나 남은 칸은 바깥 메서드가 끝날 때 들어올 때의 깊이로 되돌리며 지워진다
     */
    public static final class ConstructorAdvice {

        private ConstructorAdvice() {
        }

        @Advice.OnMethodEnter(suppress = Throwable.class)
        public static int enter(@Advice.Origin("#t\\##m") String id) {
            return Recorder.enter(id);
        }

        @Advice.OnMethodExit(suppress = Throwable.class)
        public static void exit(@Advice.Enter int depth) {
            Recorder.exit(depth);
        }
    }

    /** Statement.execute…() · execute…(sql, …) */
    public static final class ExecuteAdvice {

        private ExecuteAdvice() {
        }

        @Advice.OnMethodEnter(suppress = Throwable.class)
        public static boolean enter(@Advice.This Object statement,
                                    @Advice.Argument(value = 0, optional = true, typing = Assigner.Typing.DYNAMIC) Object sql) {
            return SqlRecorder.enter(statement, (String) sql);
        }

        @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
        public static void exit(@Advice.Enter boolean counted) {
            SqlRecorder.exit(counted);
        }
    }

    /** Statement.addBatch(sql) */
    public static final class BatchAdvice {

        private BatchAdvice() {
        }

        @Advice.OnMethodEnter(suppress = Throwable.class)
        public static void enter(@Advice.This Object statement, @Advice.Argument(0) String sql) {
            SqlRecorder.batched(statement, sql);
        }
    }

    /** Connection.prepareStatement(sql, …) · prepareCall(sql, …) */
    public static final class PrepareAdvice {

        private PrepareAdvice() {
        }

        @Advice.OnMethodExit(suppress = Throwable.class)
        public static void exit(@Advice.Return Object statement, @Advice.Argument(0) String sql) {
            SqlRecorder.prepared(statement, sql);
        }
    }

    /** HttpServlet.service(ServletRequest, ServletResponse) */
    public static final class RequestAdvice {

        private RequestAdvice() {
        }

        @Advice.OnMethodEnter(suppress = Throwable.class)
        public static boolean enter(@Advice.This Object servlet, @Advice.Argument(0) Object request) {
            return SqlRecorder.enterRequest(servlet, request);
        }

        @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
        public static void exit(@Advice.Enter boolean entered, @Advice.This Object servlet,
                                @Advice.Argument(1) Object response, @Advice.Thrown Throwable thrown) {
            SqlRecorder.exitRequest(entered, servlet, response, thrown);
        }
    }
}
