package com.prguard.trace;

import java.io.IOException;
import java.io.Writer;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

/**
 * DB 로 보낸 SQL 기록. HTTP 요청 하나, 또는 테스트 한 번(요청 밖에서 실행한 것)을 한 묶음으로 순서대로 남긴다.
 *
 * <pre>
 * {"sql": ["select …", …], "methods": ["com.a.Foo#bar", …],
 *  "units": [{"test": "com.a.FooTest#list", "request": "GET /posts/1/comments", "status": 200, "failed": false,
 *             "truncated": false, "sql": [0, 1, 1, …], "at": [0, 0, -1, …]}, …],
 *  "unattributed": 12, "truncated": false}
 * </pre>
 *
 * at 은 SQL 마다 그것을 실행한 가장 안쪽 프로젝트 함수(methods 번호, 모르면 -1)다. test · request · status 는 모르면 null. 요청은 SQL 이 없어도 남긴다 (실행했지만 0 번). unattributed 는 앱 시작 · 마이그레이션 ·
 * 다른 스레드처럼 어느 묶음인지 모르는 SQL 수다. truncated 면 상한에 걸려 일부가 빠졌으므로 횟수를 믿으면 안 된다.
 *
 * <p>부트스트랩 로더에 올라가 java.sql · 서블릿 타입을 볼 수 없으므로 Object 로 받는다.
 */
public final class SqlRecorder {

    private static final int MAX_UNITS = 5_000;
    private static final int MAX_PER_UNIT = 5_000;
    private static final int MAX_TEXTS = 20_000;
    private static final int MAX_LENGTH = 20_000;

    private static volatile String dir;
    /** PreparedStatement → SQL, 일반 Statement → 배치에 처음 넣은 SQL */
    private static final Map<Ref, String> PREPARED = new ConcurrentHashMap<>();
    private static final Map<Ref, String> BATCHED = new ConcurrentHashMap<>();
    private static final ReferenceQueue<Object> COLLECTED = new ReferenceQueue<>();
    private static final ThreadLocal<Context> CONTEXT = ThreadLocal.withInitial(Context::new);
    /** 아래 셋은 UNITS 를 잡고 쓴다 */
    private static final Map<String, Integer> TEXTS = new LinkedHashMap<>();
    private static final Map<String, Integer> METHODS = new LinkedHashMap<>();
    private static final List<Unit> UNITS = new ArrayList<>();
    private static final LongAdder UNATTRIBUTED = new LongAdder();
    private static volatile boolean truncated;

    private SqlRecorder() {
    }

    public static void init(String directory) {
        dir = directory;
    }

    // ── JDBC ─────────────────────────────────────────────────────────

    /** Connection.prepareStatement · prepareCall 이 돌려준 문장의 SQL 을 기억한다 */
    public static void prepared(Object statement, String sql) {
        remember(PREPARED, statement, sql);
    }

    /** Statement.addBatch(sql). 배치 한 번은 한 문장으로 세므로 처음 것만 있으면 된다 */
    public static void batched(Object statement, String sql) {
        if (!BATCHED.containsKey(new Ref(statement, null))) {
            remember(BATCHED, statement, sql);
        }
    }

    /**
     * Statement.execute… 에 들어올 때. 커넥션 풀의 문장이 드라이버의 문장을 부르고 드라이버도 안에서 다시 execute 를 부르므로
     * 가장 바깥 호출만 센다.
     *
     * @param sql 인자로 받은 SQL. PreparedStatement 나 배치면 null
     * @return 이 호출을 셌으면 true. {@link #exit} 에 그대로 넘긴다
     */
    public static boolean enter(Object statement, String sql) {
        Context context = CONTEXT.get();
        if (context.executing) {
            return false;
        }
        String text = sql;
        if (text == null) {
            Ref key = new Ref(statement, null);
            text = PREPARED.get(key);
            if (text == null) {
                text = BATCHED.remove(key);
            }
        }
        // SQL 을 모르는 바깥 껍데기면 안쪽 문장이 세게 둔다
        if (text == null) {
            return false;
        }
        context.executing = true;
        record(context, text);
        return true;
    }

    public static void exit(boolean counted) {
        if (counted) {
            CONTEXT.get().executing = false;
        }
    }

    // ── HTTP 요청 ────────────────────────────────────────────────────

    /** HttpServlet.service 에 들어올 때. forward 처럼 요청 안에서 다시 들어온 것은 바깥 요청에 넣는다 */
    public static boolean enterRequest(Object servlet, Object request) {
        Context context = CONTEXT.get();
        if (context.request != null) {
            return false;
        }
        String label = read(servlet, request, "HttpServletRequest", "getMethod") + " "
                + read(servlet, request, "HttpServletRequest", "getRequestURI");
        context.request = add(new Unit(Recorder.currentTest(), label));
        return true;
    }

    public static void exitRequest(boolean entered, Object servlet, Object response, Throwable thrown) {
        if (!entered) {
            return;
        }
        Context context = CONTEXT.get();
        Unit unit = context.request;
        context.request = null;
        Object status = read(servlet, response, "HttpServletResponse", "getStatus");
        synchronized (UNITS) {
            unit.status = status instanceof Integer code ? code : null;
            unit.failed = thrown != null || (status instanceof Integer code && code >= 500);
        }
    }

    /** 구현 클래스는 public 이 아닐 수 있어 서블릿 API 의 인터페이스로 부른다 */
    private static Object read(Object servlet, Object target, String type, String getter) {
        for (String api : new String[] {"jakarta.servlet.http.", "javax.servlet.http."}) {
            try {
                return Class.forName(api + type, false, servlet.getClass().getClassLoader()).getMethod(getter).invoke(target);
            } catch (ReflectiveOperationException | RuntimeException e) {
                // 다른 쪽 API 로 다시
            }
        }
        return null;
    }

    // ── 기록 ─────────────────────────────────────────────────────────

    private static void record(Context context, String sql) {
        Unit unit = context.request;
        if (unit == null) {
            String test = Recorder.currentTest();
            if (test == null) {
                UNATTRIBUTED.increment();
                return;
            }
            // 파라미터 테스트처럼 같은 테스트를 여러 번 돌려도 실행마다 나눈다
            int run = Recorder.currentRun();
            if (context.test == null || context.run != run) {
                context.test = add(new Unit(test, null));
                context.run = run;
            }
            unit = context.test;
        }
        String text = sql.length() > MAX_LENGTH ? sql.substring(0, MAX_LENGTH) : sql;
        synchronized (UNITS) {
            Integer id = TEXTS.get(text);
            if (id == null && TEXTS.size() < MAX_TEXTS) {
                id = TEXTS.size();
                TEXTS.put(text, id);
            }
            if (id == null || unit.sql.size() >= MAX_PER_UNIT) {
                unit.truncated = true;
                truncated = true;
            } else {
                unit.sql.add(id);
                String method = Recorder.currentMethod();
                if (method != null) {
                    METHODS.putIfAbsent(method, METHODS.size());
                }
                unit.at.add(method == null ? -1 : METHODS.get(method));
            }
        }
    }

    private static Unit add(Unit unit) {
        synchronized (UNITS) {
            if (UNITS.size() < MAX_UNITS) {
                UNITS.add(unit);
            } else {
                truncated = true;
            }
        }
        return unit;
    }

    private static void remember(Map<Ref, String> map, Object statement, String sql) {
        for (Object dead = COLLECTED.poll(); dead != null; dead = COLLECTED.poll()) {
            PREPARED.remove(dead);
            BATCHED.remove(dead);
        }
        if (statement != null && sql != null) {
            map.put(new Ref(statement, COLLECTED), sql);
        }
    }

    public static void dump() {
        synchronized (UNITS) {
            if (dir == null || UNITS.isEmpty()) {
                return;
            }
            Path out = Path.of(dir, "sql-" + ProcessHandle.current().pid() + ".json");
            try {
                Files.createDirectories(out.getParent());
                try (Writer w = Files.newBufferedWriter(out, StandardCharsets.UTF_8)) {
                    write(w);
                }
            } catch (IOException e) {
                System.err.println("[prguard-trace] SQL 기록 실패: " + e);
            }
        }
    }

    private static void write(Writer w) throws IOException {
        w.write("{\"sql\":[");
        String comma = "";
        for (String text : TEXTS.keySet()) {
            w.write(comma + Recorder.quote(text));
            comma = ",";
        }
        w.write("],\"methods\":[");
        comma = "";
        for (String method : METHODS.keySet()) {
            w.write(comma + Recorder.quote(method));
            comma = ",";
        }
        w.write("],\"units\":[");
        comma = "";
        for (Unit u : UNITS) {
            w.write(comma + "{\"test\":" + (u.test == null ? "null" : Recorder.quote(u.test))
                    + ",\"request\":" + (u.request == null ? "null" : Recorder.quote(u.request))
                    + ",\"status\":" + u.status + ",\"failed\":" + u.failed + ",\"truncated\":" + u.truncated
                    + ",\"sql\":" + u.sql.toString().replace(" ", "")
                    + ",\"at\":" + u.at.toString().replace(" ", "") + "}");
            comma = ",";
        }
        w.write("],\"unattributed\":" + UNATTRIBUTED.sum() + ",\"truncated\":" + truncated + "}");
    }

    /** 스레드마다 지금 어디에 있는지 */
    private static final class Context {
        boolean executing;
        Unit request;
        Unit test;
        int run;
    }

    private static final class Unit {
        final String test;
        final String request;
        final List<Integer> sql = new ArrayList<>();
        final List<Integer> at = new ArrayList<>();
        Integer status;
        boolean failed;
        boolean truncated;

        Unit(String test, String request) {
            this.test = test;
            this.request = request;
        }
    }

    /** 문장 객체를 붙잡지 않고, equals 가 아니라 같은 객체인지로 찾는 열쇠 */
    private static final class Ref extends WeakReference<Object> {
        private final int hash;

        Ref(Object target, ReferenceQueue<Object> queue) {
            super(target, queue);
            this.hash = System.identityHashCode(target);
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            Object mine = get();
            return mine != null && o instanceof Ref r && r.get() == mine;
        }
    }
}
