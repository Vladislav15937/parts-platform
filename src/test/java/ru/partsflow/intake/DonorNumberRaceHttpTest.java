package ru.partsflow.intake;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.RepeatedTest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.support.TransactionTemplate;
import ru.partsflow.platform.tenant.TenantContext;
import ru.partsflow.support.PostgresTestBase;

import java.sql.DriverManager;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

/** Настоящие восемь HTTP-заведений: все читают следующий номер до освобождения INSERT. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "spring.jpa.hibernate.ddl-auto=none")
class DonorNumberRaceHttpTest extends PostgresTestBase {

    private static final String TENANT = "t_009871";
    @LocalServerPort
    private int port;
    @Autowired
    private TestRestTemplate http;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private TransactionTemplate transactionTemplate;
    @Autowired
    private PasswordEncoder encoder;

    @BeforeAll
    static void migrate() {
        provisionTenants(TENANT);
    }

    @RepeatedTest(3)
    @DisplayName("Восемь одновременных заведений после вписанного 5000 — восемь 201 и разных следующих номеров")
    void simultaneousNextNumbers() throws Exception {
        jdbc.update("""
                INSERT INTO public.tenant_registry (tenant_id, schema_name, company_name, code)
                VALUES (9871, ?, 'Гонка номеров', 'race0389') ON CONFLICT (tenant_id) DO NOTHING""", TENANT);
        long highest = inTenant(() -> {
            jdbc.update("""
                    INSERT INTO tenant_member (login, display_name, password_hash, role)
                    SELECT 'owner', 'Владелец', ?, 'OWNER'
                     WHERE NOT EXISTS (SELECT 1 FROM tenant_member WHERE login = 'owner')""",
                    encoder.encode("пароль-подлиннее"));
            long number = jdbc.queryForObject("SELECT greatest(5000, coalesce(max(number), 0) + 100) FROM donor",
                    Long.class);
            jdbc.update("INSERT INTO donor (number, status) VALUES (?, 'PURCHASED')", number);
            return number;
        });
        long brand = inTenant(() -> jdbc.queryForObject(
                "SELECT id FROM catalog.brand WHERE name = 'Toyota' ORDER BY id LIMIT 1", Long.class));
        HttpHeaders headers = login();
        // Пять соединений пула займутся запросами. SHARE даёт читать max, но останавливает
        // INSERT: без advisory все пять прочтут один max, и после освобождения получат 409.
        // С advisory один ждёт таблицу, остальные — его транзакцию; после коммита читают новый max.
        var executor = Executors.newFixedThreadPool(8);
        List<Future<ResponseEntity<String>>> pending = new ArrayList<>();
        CyclicBarrier start = new CyclicBarrier(8);
        try (var blocker = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                POSTGRES.getPassword())) {
            blocker.setAutoCommit(false);
            try (var statement = blocker.createStatement()) {
                statement.execute("LOCK TABLE " + TENANT + ".donor IN SHARE MODE");
                for (int i = 0; i < 8; i++) {
                    pending.add(executor.submit(() -> {
                        start.await(10, TimeUnit.SECONDS);
                        return http.postForEntity("http://localhost:" + port + "/api/intake/donors",
                                new HttpEntity<>("{\"brandId\":" + brand + "}", headers), String.class);
                    }));
                }
                long until = System.nanoTime() + Duration.ofSeconds(10).toNanos();
                int waiting = 0;
                while (System.nanoTime() < until) {
                    try (var result = statement.executeQuery("""
                            SELECT count(*) FROM pg_locks
                             WHERE NOT granted AND (relation = 't_009871.donor'::regclass
                                OR (locktype = 'advisory' AND objid::bigint =
                                    (hashtext('t_009871.donor_number')::bigint & 4294967295)))""")) {
                        result.next();
                        waiting = result.getInt(1);
                    }
                    if (waiting >= 5) break;
                    Thread.sleep(10);
                }
                assertThat(waiting).as("не дождались пяти запросов в блокировках БД").isGreaterThanOrEqualTo(5);
            } finally {
                blocker.rollback();
            }
            List<Long> numbers = new ArrayList<>();
            for (Future<ResponseEntity<String>> request : pending) {
                ResponseEntity<String> answer = request.get(20, TimeUnit.SECONDS);
                assertThat(answer.getStatusCode().value()).as(answer.getBody()).isEqualTo(201);
                JsonNode body = new ObjectMapper().readTree(answer.getBody());
                numbers.add(body.path("number").asLong());
            }
            assertThat(numbers).doesNotHaveDuplicates()
                    .containsExactlyInAnyOrder(highest + 1, highest + 2, highest + 3, highest + 4,
                            highest + 5, highest + 6, highest + 7, highest + 8);
        } finally {
            executor.shutdownNow();
            assertThat(executor.awaitTermination(25, TimeUnit.SECONDS)).isTrue();
        }
    }

    private HttpHeaders login() {
        ResponseEntity<String> csrf = http.getForEntity("http://localhost:" + port + "/api/auth/csrf", String.class);
        String key = cookie(csrf, "XSRF-TOKEN");
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.add(HttpHeaders.COOKIE, "XSRF-TOKEN=" + key);
        headers.add("X-XSRF-TOKEN", key);
        ResponseEntity<String> answer = http.postForEntity("http://localhost:" + port + "/api/auth/login",
                new HttpEntity<>("""
                        {"company":"race0389","login":"owner","password":"пароль-подлиннее"}""", headers),
                String.class);
        assertThat(answer.getStatusCode().value()).isEqualTo(200);
        headers.set(HttpHeaders.COOKIE, "XSRF-TOKEN=" + key + "; SESSION=" + cookie(answer, "SESSION"));
        return headers;
    }

    private static String cookie(ResponseEntity<?> answer, String name) {
        for (String cookie : answer.getHeaders().getOrEmpty(HttpHeaders.SET_COOKIE)) {
            if (cookie.startsWith(name + "=")) return cookie.substring(name.length() + 1).split(";", 2)[0];
        }
        throw new AssertionError("cookie не пришла: " + name);
    }

    private <T> T inTenant(Supplier<T> action) {
        TenantContext.set(TENANT);
        try {
            return transactionTemplate.execute(status -> action.get());
        } finally {
            TenantContext.clear();
        }
    }
}
