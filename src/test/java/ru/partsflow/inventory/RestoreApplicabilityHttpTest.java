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
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Применимость держала model до INSERT, а пересчёт кодов затем просил brand.
 * DROP другой схемы брал brand→model и прерывался по deadlock. Подкладка
 * задерживает реальный HTTP ПОСЛЕ настоящей проверки model, SQL не заменяет.
 * Перед гонкой тот же запрос без DROP обязан сохранить строку с ответом200.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "spring.jpa.hibernate.ddl-auto=none")
@Import(RestoreApplicabilityHttpTest.GateConfig.class)
class RestoreApplicabilityHttpTest extends PostgresTestBase {
    private static final String TARGET = "t_001503";
    private static final String NEIGHBOR = "t_001504";
    private static final String DONOR_TARGET = "t_001507";
    private static final String DONOR_NEIGHBOR = "t_001508";
    @LocalServerPort private int port;
    @Autowired private GateJdbc jdbc;
    @Autowired private PasswordEncoder passwords;

    @BeforeAll
    static void migrate() {
        provisionTenants(TARGET, NEIGHBOR, DONOR_TARGET, DONOR_NEIGHBOR);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void applicabilityAndDropBothComplete(boolean donorChange) throws Exception {
        String target = donorChange ? DONOR_TARGET : TARGET;
        String neighbor = donorChange ? DONOR_NEIGHBOR : NEIGHBOR;
        int targetNumber = donorChange ? 1507 : 1503;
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
        long partId = jdbc.queryForObject("INSERT INTO " + neighbor
                + ".part (title,price) VALUES ('Фара для проверки возврата',1000) RETURNING id", Long.class);
        var model = jdbc.queryForMap("SELECT id,brand_id FROM catalog.model ORDER BY id LIMIT 1");
        String requestBody = "{\"brandId\":" + model.get("brand_id") + ",\"modelId\":" + model.get("id") + "}";
        long controlId = jdbc.queryForObject("INSERT INTO " + neighbor
                + ".part (title,price) VALUES ('Контроль применимости без удаления',1000) RETURNING id", Long.class);
        assertThat(send(client, cookies, "POST", "/api/parts/catalog/" + controlId + "/applicability", requestBody)
                .statusCode()).as("контроль того же запроса без DROP").isEqualTo(200);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM " + neighbor
                + ".part_applicability WHERE part_id=?", Integer.class, controlId)).isEqualTo(1);
        String method = "POST";
        String path = "/api/parts/catalog/" + partId + "/applicability";
        if (donorChange) {
            var generation = jdbc.queryForMap("SELECT id,model_id FROM catalog.generation ORDER BY id LIMIT 1");
            var donorModel = jdbc.queryForMap("SELECT id,brand_id FROM catalog.model WHERE id=?", generation.get("model_id"));
            long previous = jdbc.queryForObject("INSERT INTO " + neighbor
                    + ".donor (brand_id,model_id,status) VALUES (?,?,'DISMANTLING') RETURNING id",
                    Long.class, donorModel.get("brand_id"), donorModel.get("id"));
            long next = jdbc.queryForObject("INSERT INTO " + neighbor
                    + ".donor (brand_id,model_id,generation_id,status) VALUES (?,?,?,'DISMANTLING') RETURNING id",
                    Long.class, donorModel.get("brand_id"), donorModel.get("id"), generation.get("id"));
            jdbc.update("UPDATE " + neighbor + ".part SET donor_id=?, bazon_mark_id=(SELECT min(id) FROM catalog.bazon_mark) WHERE id IN (?,?)", previous, partId, controlId);
            jdbc.update("DELETE FROM " + neighbor + ".part_applicability WHERE part_id=?", controlId);
            requestBody = "{\"donorId\":" + next + "}";
            path = "/api/parts/" + partId + "/donor";
            method = "PUT";
            assertThat(send(client, cookies, "PUT", "/api/parts/" + controlId + "/donor", requestBody)
                    .statusCode()).as("контроль смены донора без DROP").isEqualTo(200);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM " + neighbor
                    + ".part_applicability WHERE part_id=?", Integer.class, controlId)).isEqualTo(1);
        }
        String concurrentBody = requestBody, concurrentPath = path, concurrentMethod = method;
        jdbc.reached = new CountDownLatch(1);
        jdbc.resume = new CountDownLatch(1);
        jdbc.donorChange = donorChange;
        jdbc.armed = true;
        CompletableFuture<HttpResponse<String>> read = CompletableFuture.supplyAsync(() -> {
            try {
                return send(client, cookies, concurrentMethod, concurrentPath, concurrentBody);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        CompletableFuture<Void> drop = null;
        try {
            assertThat(jdbc.reached.await(15, TimeUnit.SECONDS)).as("HTTP выполнил настоящее чтение model или generation").isTrue();
            drop = CompletableFuture.runAsync(() -> {
                try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(),
                        POSTGRES.getUsername(), POSTGRES.getPassword()); var statement = connection.createStatement()) {
                    statement.execute("SET application_name = 'restore-applicability-http-test'");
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
                         WHERE a.application_name='restore-applicability-http-test'
                           AND l.locktype='relation' AND NOT l.granted)
                        """, Boolean.class));
                if (!waiting) Thread.sleep(20);
            }
            assertThat(waiting).as("DROP действительно ждёт relation lock живого HTTP").isTrue();
            org.slf4j.LoggerFactory.getLogger(getClass()).info("APPLICABILITY_RELATION_LOCKS {}", jdbc.queryForList("""
                    SELECT l.pid, n.nspname, c.relname, l.mode, l.granted
                      FROM pg_locks l JOIN pg_class c ON c.oid=l.relation
                      JOIN pg_namespace n ON n.oid=c.relnamespace
                     WHERE n.nspname='catalog' ORDER BY l.pid,c.oid
                    """));
            jdbc.resume.countDown();
            assertThat(read.get(15, TimeUnit.SECONDS).statusCode()).as("сосед не получил HTTP500").isEqualTo(200);
            drop.get(15, TimeUnit.SECONDS);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM " + neighbor
                    + ".part_applicability WHERE part_id IN (?,?)", Integer.class, partId, controlId)).isEqualTo(2);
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
                    .method(method, HttpRequest.BodyPublishers.ofString(body));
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
        volatile boolean donorChange;
        CountDownLatch reached = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);

        GateJdbc(DataSource source) { super(source); }

        @Override
        public List<Map<String, Object>> queryForList(String sql, Object... args) {
            List<Map<String, Object>> result = super.queryForList(sql, args);
            if (armed && donorChange && sql.contains("SELECT d.brand_id, d.model_id, d.generation_id")) {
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
        public <T> T queryForObject(String sql, Class<T> type, Object... args) {
            T result = super.queryForObject(sql, type, args);
            if (armed && !donorChange && sql.contains("SELECT EXISTS (SELECT 1 FROM catalog.model WHERE")) {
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

    }
}
