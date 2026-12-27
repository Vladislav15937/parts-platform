package ru.partsflow.inventory;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.support.TransactionTemplate;
import ru.partsflow.platform.tenant.TenantContext;
import ru.partsflow.support.PostgresTestBase;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static org.assertj.core.api.Assertions.assertThat;

// Общий контекст живых HTTP-тестов. От MockMvc его отделяет RANDOM_PORT.
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "spring.jpa.hibernate.ddl-auto=none")
class MoveTableHttpTest extends PostgresTestBase {
    private static final String TENANT = "t_000197";

    @org.springframework.boot.test.web.server.LocalServerPort
    private int port;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private TransactionTemplate transaction;
    @Autowired private PasswordEncoder passwords;
    @Autowired private StockLedger ledger;

    @BeforeAll
    static void migrate() {
        provisionTenants(TENANT);
    }

    private record Stock(long from, long to, long part) { }

    private Stock stock() {
        String hash = passwords.encode("пароль");
        jdbc.update("""
                INSERT INTO public.tenant_registry (tenant_id, schema_name, company_name, code)
                VALUES (197, ?, 'Разборка', 'tableco')""", TENANT);
        TenantContext.set(TENANT);
        try {
            return transaction.execute(status -> {
                jdbc.update("""
                    INSERT INTO tenant_member (display_name, role, login, password_hash) VALUES
                      ('Только выгрузка', 'VIEWER', 'exporter', ?),
                      ('Владелец', 'OWNER', 'vladelec', ?),
                      ('Кладовщик', 'STOREKEEPER', 'kladovshchik', ?)
                    """, hash, hash, hash);
                jdbc.update("""
                    INSERT INTO member_permission_override (member_id, permission, granted)
                    SELECT id, 'export.table', true FROM tenant_member WHERE login='exporter'
                    """);
                long branch = jdbc.queryForObject("INSERT INTO branch (name) VALUES ('Филиал') RETURNING id", Long.class);
                long from = jdbc.queryForObject("INSERT INTO warehouse (branch_id,name) VALUES (?, 'Юг') RETURNING id", Long.class, branch);
                long to = jdbc.queryForObject("INSERT INTO warehouse (branch_id,name) VALUES (?, 'Север') RETURNING id", Long.class, branch);
                long part = jdbc.queryForObject("""
                    INSERT INTO part (category_id, title, price) VALUES (1, '=Фара; "левая"', 5000) RETURNING id
                    """, Long.class);
                ledger.record(StockMovement.intake(part, java.math.BigDecimal.ONE, from, null));
                return new Stock(from, to, part);
            });
        } finally {
            TenantContext.clear();
        }
    }

    private void addLines(long documentId) {
        TenantContext.set(TENANT);
        try {
            transaction.executeWithoutResult(status -> jdbc.update("""
                WITH goods AS (
                    INSERT INTO part (category_id, title, price, product_line)
                    SELECT 1, 'Товар ' || n, 100, CASE WHEN n % 2 = 0 THEN 'WHEEL' ELSE 'PART' END
                    FROM generate_series(1, 1200) n ORDER BY n RETURNING id
                )
                INSERT INTO stock_document_line (document_id, part_id, qty)
                SELECT ?, id, 1 FROM goods ORDER BY id
                """, documentId));
        } finally {
            TenantContext.clear();
        }
    }

    @Test
    void tableRequiresBothPermissionsOverHttp() throws Exception {
        Stock stock = stock();
        jdbc.update("UPDATE public.feature_flag SET mode='PILOT' WHERE feature_key='staged_moves'");
        jdbc.update("INSERT INTO public.feature_flag_pilot(feature_key,tenant_id) VALUES ('staged_moves',197)");
        try {
            String base = "/api/stock/transfers";
            String owner = signIn("vladelec");
            var csrf = HttpRequest.newBuilder(local("/api/auth/csrf")).build();
            String token = cookie(HTTP.send(csrf, HttpResponse.BodyHandlers.discarding()), "XSRF-TOKEN");
            String body = """
                    {"requestId":"%s","fromWarehouseId":%d,"toWarehouseId":%d,
                     "requests":[],"items":[{"partId":%d,"quantity":1}]}
                    """.formatted(java.util.UUID.randomUUID(), stock.from(), stock.to(), stock.part());
            var create = HttpRequest.newBuilder(local(base)).header("Content-Type", "application/json")
                    .header("Cookie", token + "; " + owner).header("X-XSRF-TOKEN", token.substring("XSRF-TOKEN=".length()))
                    .POST(HttpRequest.BodyPublishers.ofString(body)).build();
            var created = HTTP.send(create, HttpResponse.BodyHandlers.ofString());
            assertThat(created.statusCode()).isEqualTo(200);
            Number id = com.jayway.jsonpath.JsonPath.read(created.body(), "$.id");
            String doc = base + "/" + id;
            String file = doc + "/export?wheels=false";
            String keeper = signIn("kladovshchik");
            assertThat(read(keeper, doc).statusCode()).isEqualTo(200);
            var withoutExport = read(keeper, file);
            assertThat(withoutExport.statusCode()).isEqualTo(403);
            assertThat(withoutExport.body()).contains("Скачивать склад таблицей");
            var withoutAccess = read(signIn("exporter"), file);
            assertThat(withoutAccess.statusCode()).isEqualTo(403);
            assertThat(withoutAccess.body()).contains("Перевозить товар между складами");
            var missing = read(owner, base + "/999999/export?wheels=false");
            assertThat(missing.statusCode()).isEqualTo(400);
            assertThat(missing.headers().firstValue("Content-Disposition")).isEmpty();
            addLines(id.longValue());
            var downloaded = read(owner, file);
            assertThat(downloaded.statusCode()).isEqualTo(200);
            assertThat(downloaded.headers().firstValue("Content-Disposition")).get().asString().startsWith("attachment");
            assertThat(downloaded.body()).startsWith("\uFEFF").contains("Кол-во в документе", "'=Фара; \"\"левая\"\"");
            var wheels = read(owner, doc + "/export?wheels=true");
            assertThat(wheels.statusCode()).isEqualTo(200);
            assertThat(wheels.body()).contains("Кол-во в документе").doesNotContain("Фара");
            var partsRows = downloaded.body().lines().skip(2).toList();
            var wheelRows = wheels.body().lines().skip(1).toList();
            assertThat(partsRows).hasSize(600);
            assertThat(wheelRows).hasSize(600);
            for (int n = 0; n < 600; n++) {
                assertThat(partsRows.get(n)).contains("\"Товар " + (2 * n + 1) + " · б/у\"");
                assertThat(wheelRows.get(n)).contains("\"Товар " + (2 * n + 2) + " · б/у\"");
            }
            jdbc.update("UPDATE public.feature_flag SET mode='DISABLED' WHERE feature_key='staged_moves'");
            assertThat(read(owner, file).statusCode()).isEqualTo(403);
        } finally {
            jdbc.update("DELETE FROM public.feature_flag_pilot WHERE feature_key='staged_moves' AND tenant_id=197");
            jdbc.update("UPDATE public.feature_flag SET mode='DISABLED' WHERE feature_key='staged_moves'");
        }
    }

    private static final HttpClient HTTP = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

    private String cookie(HttpResponse<?> response, String name) {
        assertThat(response.statusCode()).isIn(200, 204);
        return response.headers().allValues("Set-Cookie").stream()
                .filter(s -> s.startsWith(name + "=")).map(s -> s.split(";", 2)[0])
                .findFirst().orElseThrow();
    }

    private String signIn(String login) throws Exception {
        var csrf = HttpRequest.newBuilder(local("/api/auth/csrf")).build();
        String token = cookie(HTTP.send(csrf, HttpResponse.BodyHandlers.discarding()), "XSRF-TOKEN");
        var request = HttpRequest.newBuilder(local("/api/auth/login"))
                .header("Content-Type", "application/json").header("Cookie", token)
                .header("X-XSRF-TOKEN", token.substring("XSRF-TOKEN=".length()))
                .POST(HttpRequest.BodyPublishers.ofString("""
                    {"company":"tableco","login":"%s","password":"пароль"}""".formatted(login))).build();
        return cookie(HTTP.send(request, HttpResponse.BodyHandlers.discarding()), "SESSION");
    }

    private URI local(String path) {
        return URI.create("http://localhost:" + port + path);
    }

    private HttpResponse<String> read(String session, String path) throws Exception {
        var request = HttpRequest.newBuilder(local(path)).header("Cookie", session).build();
        return HTTP.send(request, HttpResponse.BodyHandlers.ofString());
    }

}
