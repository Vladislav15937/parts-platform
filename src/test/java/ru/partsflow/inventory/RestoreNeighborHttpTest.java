package ru.partsflow.inventory;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.RowCallbackHandler;
import ru.partsflow.catalog.VehicleWords;
import org.springframework.security.crypto.password.PasswordEncoder;
import ru.partsflow.support.PostgresTestBase;

import javax.sql.DataSource;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Реальный HTTP соседа между двумя запросами поиска и реальный DROP другой
 * компании. Подкладка лишь задерживает JDBC перед фасетами, SQL не заменяет.
 * Барьер pg_locks подтверждает ожидание DROP до продолжения HTTP: случайная
 * последовательность без столкновения не может пройти зелёной.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "spring.jpa.hibernate.ddl-auto=none")
@Import(RestoreNeighborHttpTest.GateConfig.class)
class RestoreNeighborHttpTest extends PostgresTestBase {
    private static final String TARGET = "t_001501";
    private static final String NEIGHBOR = "t_001502";
    private static final String COLD_TARGET = "t_001505";
    private static final String COLD_NEIGHBOR = "t_001506";
    @LocalServerPort private int port;
    @Autowired private GateJdbc jdbc;
    @Autowired private PasswordEncoder passwords;
    @Autowired private VehicleWords vehicleWords;

    @BeforeAll
    static void migrate() {
        provisionTenants(TARGET, NEIGHBOR, COLD_TARGET, COLD_NEIGHBOR);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/api/parts/stock", "/api/parts/catalog"})
    void dropAndNeighborSearchBothComplete(String path) throws Exception {
        boolean cold = path.equals("/api/parts/catalog");
        String target = cold ? COLD_TARGET : TARGET;
        String neighbor = cold ? COLD_NEIGHBOR : NEIGHBOR;
        int targetNumber = cold ? 1505 : 1501;
        int neighborNumber = targetNumber + 1;
        for (String schema : List.of(target, neighbor)) {
            int number = schema.equals(target) ? targetNumber : neighborNumber;
            jdbc.update("INSERT INTO public.tenant_registry (tenant_id,schema_name,company_name,code) "
                    + "VALUES (?,?,?,?) ON CONFLICT (tenant_id) DO UPDATE SET code=excluded.code",
                    number, schema, "Проверка возврата", "restore" + number);
            jdbc.update("INSERT INTO " + schema + ".tenant_member "
                    + "(display_name,role,login,password_hash) VALUES ('Владелец','OWNER','owner',?)",
                    passwords.encode("restore-neighbor-test"));
        }
        CookieManager cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
        HttpClient client = HttpClient.newBuilder().cookieHandler(cookies).build();
        send(client, cookies, "GET", "/api/auth/csrf", null);
        assertThat(send(client, cookies, "POST", "/api/auth/login",
                "{\"company\":\"" + "restore" + neighborNumber + "\",\"login\":\"owner\","
                + "\"password\":\"restore-neighbor-test\"}").statusCode()).isEqualTo(200);
        // Непустой след записи соседа до и после удаления другой компании.
        assertThat(send(client, cookies, "POST", "/api/customers",
                "{\"name\":\"Сосед до возврата\",\"customerType\":\"PERSON\"}").statusCode()).isIn(200, 201);
        Process helper = new ProcessBuilder("bash", "ops/restore-catalog-locks.sh", target).start();
        String dropSql = new String(helper.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        assertThat(helper.waitFor()).isZero();
        if (cold) vehicleWords.forget();
        jdbc.reached = new CountDownLatch(1);
        jdbc.resume = new CountDownLatch(1);
        jdbc.dictionaryReads = 0;
        jdbc.cold = cold;
        jdbc.armed = true;
        CompletableFuture<HttpResponse<String>> read = CompletableFuture.supplyAsync(() -> {
            try {
                return send(client, cookies, "GET", path + "?q=%D0%A4%D0%B0%D1%80%D0%B0", null);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        CompletableFuture<Void> drop = null;
        try {
            assertThat(jdbc.reached.await(15, TimeUnit.SECONDS)).as("HTTP дошёл до следующего запроса поиска").isTrue();
            if (cold) assertThat(jdbc.dictionaryReads).as("словарь действительно прочитан без прогрева").isPositive();
            drop = CompletableFuture.runAsync(() -> {
                try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(),
                        POSTGRES.getUsername(), POSTGRES.getPassword()); var statement = connection.createStatement()) {
                    statement.execute("SET application_name = 'restore-neighbor-http-test'");
                    statement.execute("SET statement_timeout = '20s'");
                    statement.execute(dropSql);
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            });
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            boolean waiting = false;
            while (System.nanoTime() < deadline && !waiting) {
                waiting = Boolean.TRUE.equals(jdbc.queryForObject("""
                        SELECT EXISTS (SELECT 1 FROM pg_locks l JOIN pg_stat_activity a ON a.pid=l.pid
                         WHERE a.application_name='restore-neighbor-http-test'
                           AND l.locktype='relation' AND NOT l.granted)
                        """, Boolean.class));
                if (!waiting) Thread.sleep(20);
            }
            assertThat(waiting).as("DROP действительно ждёт relation lock живого HTTP").isTrue();
            jdbc.resume.countDown();
            assertThat(read.get(15, TimeUnit.SECONDS).statusCode()).as("сосед не получил HTTP500").isEqualTo(200);
            drop.get(15, TimeUnit.SECONDS);
            assertThat(jdbc.queryForObject("SELECT to_regnamespace(?) IS NULL", Boolean.class, target)).isTrue();
            assertThat(send(client, cookies, "POST", "/api/customers",
                    "{\"name\":\"Сосед после возврата\",\"customerType\":\"PERSON\"}").statusCode()).isIn(200, 201);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM " + neighbor
                    + ".customer WHERE name LIKE 'Сосед % возврата'", Integer.class)).isEqualTo(2);
        } finally {
            jdbc.armed = false;
            jdbc.resume.countDown();
            read.handle((value, failure) -> null).get(25, TimeUnit.SECONDS);
            if (drop != null) drop.handle((value, failure) -> null).get(25, TimeUnit.SECONDS);
            // У удалённой схемы не оставляем ACTIVE запись фоновым обходам
            // кэшированных контекстов следующих классов полного набора.
            jdbc.update("UPDATE public.tenant_registry SET status='ARCHIVED' WHERE tenant_id IN (?,?)", targetNumber, neighborNumber);
        }
    }

    private HttpResponse<String> send(HttpClient client, CookieManager cookies, String method,
                                      String path, String body) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .timeout(Duration.ofSeconds(25));
        if (body == null) request.GET();
        else {
            String csrf = cookies.getCookieStore().getCookies().stream()
                    .filter(cookie -> cookie.getName().equals("XSRF-TOKEN"))
                    .map(java.net.HttpCookie::getValue).findFirst().orElse("");
            request.header("Content-Type", "application/json").header("X-XSRF-TOKEN", csrf)
                    .POST(HttpRequest.BodyPublishers.ofString(body));
        }
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    @TestConfiguration
    static class GateConfig {
        @Bean
        GateJdbc jdbcTemplate(DataSource dataSource) {
            return new GateJdbc(dataSource);
        }
    }

    static class GateJdbc extends JdbcTemplate {
        volatile boolean armed;
        volatile boolean cold;
        int dictionaryReads;
        CountDownLatch reached = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);

        GateJdbc(DataSource source) { super(source); }

        @Override
        public void query(String sql, RowCallbackHandler callback) {
            if (armed && sql.contains("catalog.brand_alias")) dictionaryReads++;
            super.query(sql, callback);
        }

        @Override
        public <T> T queryForObject(String sql, Class<T> type, Object... args) {
            T result = super.queryForObject(sql, type, args);
            if (armed && cold && sql.startsWith("SELECT count(*)")) {
                reached.countDown();
                try {
                    if (!resume.await(20, TimeUnit.SECONDS)) throw new IllegalStateException("HTTP barrier timed out");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
            }
            return result;
        }

        @Override
        public <T> List<T> query(String sql, RowMapper<T> mapper, Object... args) {
            if (armed && !cold && sql.contains("ORDER BY 1, 2, 3") && sql.contains("catalog.bazon_mark")) {
                reached.countDown();
                try {
                    if (!resume.await(20, TimeUnit.SECONDS)) throw new IllegalStateException("HTTP barrier timed out");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
            }
            return super.query(sql, mapper, args);
        }
    }
}
