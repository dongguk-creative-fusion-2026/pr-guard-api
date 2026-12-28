package sample.app;

import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import javax.sql.DataSource;

/** 이름이 Test 로 끝나 기록기가 테스트로 본다. JUnit 이 아니라 {@link sample.Main} 이 부른다 */
public class OrdersTest {

    private final DataSource db;

    public OrdersTest(DataSource db) {
        this.db = db;
    }

    /** 같은 PreparedStatement 를 세 번 실행 */
    public void prepared() throws SQLException {
        try (Connection c = db.getConnection();
             PreparedStatement p = c.prepareStatement("select name from orders where id = ?")) {
            for (int i = 0; i < 3; i++) {
                p.setInt(1, i);
                p.executeQuery().close();
            }
        }
    }

    public void plain() throws SQLException {
        try (Connection c = db.getConnection(); Statement s = c.createStatement()) {
            s.executeUpdate("insert into orders values (1, 'a \"b\"')");
            s.executeQuery("select count(*) from orders").close();
        }
    }

    public void batches() throws SQLException {
        try (Connection c = db.getConnection();
             PreparedStatement p = c.prepareStatement("insert into orders values (?, 'p')");
             Statement s = c.createStatement()) {
            for (int i = 10; i < 20; i++) {
                p.setInt(1, i);
                p.addBatch();
            }
            p.executeBatch();
            s.addBatch("delete from orders where id = 10");
            s.addBatch("delete from orders where id = 11");
            s.executeBatch();
            s.addBatch("delete from orders where id = 12");
            s.executeBatch();
        }
    }

    /** 실패한 SQL 도 보낸 것이고, 그 뒤의 SQL 도 계속 세야 한다 */
    public void failing() throws SQLException {
        try (Connection c = db.getConnection(); Statement s = c.createStatement()) {
            try {
                s.execute("select * from missing");
            } catch (SQLException expected) {
                // 다음으로
            }
            s.executeQuery("select 1").close();
        }
    }

    public void request(String uri) throws Exception {
        HttpServletRequest request = (HttpServletRequest) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[] {HttpServletRequest.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "getMethod" -> "GET";
                    case "getRequestURI" -> uri;
                    default -> null;
                });
        HttpServletResponse response = (HttpServletResponse) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[] {HttpServletResponse.class},
                (proxy, method, args) -> method.getName().equals("getStatus") ? (uri.equals("/error") ? 500 : 200) : null);
        try (Connection c = db.getConnection(); Statement s = c.createStatement()) {
            s.executeQuery("select 'before request'").close();
        }
        try {
            new OrdersServlet().service(request, response);
        } catch (IllegalStateException expected) {
            // /boom
        }
    }

    public void otherThread() throws Exception {
        Thread t = new Thread(() -> {
            try (Connection c = db.getConnection(); Statement s = c.createStatement()) {
                s.executeQuery("select 'other thread'").close();
            } catch (SQLException e) {
                throw new IllegalStateException(e);
            }
        });
        t.start();
        t.join();
    }

    private final class OrdersServlet extends HttpServlet {

        @Override
        protected void doGet(HttpServletRequest request, HttpServletResponse response) {
            if (request.getRequestURI().equals("/none")) {
                return;
            }
            try {
                prepared();
            } catch (SQLException e) {
                throw new IllegalStateException(e);
            }
            if (request.getRequestURI().equals("/boom")) {
                throw new IllegalStateException("boom");
            }
        }
    }
}
