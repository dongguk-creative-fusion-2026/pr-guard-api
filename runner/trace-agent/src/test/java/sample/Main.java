package sample;

import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.Statement;
import sample.app.OrdersTest;

/** 에이전트를 붙인 JVM 에서 도는 작은 앱. sample.app 만 기록 대상이라 여기서 실행한 SQL 은 앱 시작 단계로 본다 */
public final class Main {

    private Main() {
    }

    public static void main(String[] args) throws Exception {
        try (HikariDataSource pool = new HikariDataSource()) {
            pool.setJdbcUrl("jdbc:h2:mem:sample");
            try (Connection c = pool.getConnection(); Statement s = c.createStatement()) {
                s.execute("create table orders (id int primary key, name varchar(50))");
            }
            OrdersTest test = new OrdersTest(pool);
            test.prepared();
            test.prepared();
            test.plain();
            test.batches();
            test.failing();
            test.request("/orders/1");
            test.request("/none");
            test.request("/boom");
            test.request("/error");
            test.otherThread();
        }
    }
}
