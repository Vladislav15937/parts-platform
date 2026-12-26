package ru.partsflow.inventory;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import jakarta.persistence.EntityManager;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import ru.partsflow.support.PostgresTestBase;
import ru.partsflow.platform.security.Permission;

import java.sql.Timestamp;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = "spring.jpa.hibernate.ddl-auto=none")
@AutoConfigureMockMvc
@Import(PartArchiveTest.ReserveHarness.class)
class PartArchiveTest extends PostgresTestBase {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String TENANT = "t_004103";
    private static final String COMPANY = "archive4103";
    private static final String PASSWORD = "пароль-архива";
    private static final Timestamp BEFORE = Timestamp.valueOf("2026-01-01 10:00:00");

    @Autowired
    private MockMvc mvc;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @Autowired
    private PartService parts;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private ReserveCheckpoint reserveCheckpoint;

    private long owner;
    private long partId;

    @BeforeAll
    static void migrate() {
        provisionTenants(TENANT);
    }

    @BeforeEach
    void fixtures() {
        reserveCheckpoint.clear();
        jdbc.update("DELETE FROM public.tenant_registry WHERE tenant_id = 4103");
        jdbc.update("""
                INSERT INTO public.tenant_registry (tenant_id, schema_name, company_name, code)
                VALUES (4103, ?, 'Архив', ?)""", TENANT, COMPANY);
        owner = member("vladelec4103", "Пётр Владельцев", "OWNER");
        long manager = member("menedzher4103", "Мария Менеджерова", "MANAGER");
        for (Permission permission : Permission.values()) {
            jdbc.update("INSERT INTO " + TENANT + ".member_permission_override"
                    + " (member_id, permission, granted) VALUES (?, ?, true)"
                    + " ON CONFLICT (member_id, permission) DO UPDATE SET granted=true",
                    manager, permission.key());
        }
        partId = jdbc.queryForObject("INSERT INTO " + TENANT + ".part"
                + " (category_id, title, price, note, updated_by, updated_at)"
                + " VALUES (1, 'Фара', 1000, 'заметка', ?, ?) RETURNING id", Long.class, owner, BEFORE);
        jdbc.update("INSERT INTO " + TENANT + ".part_oem (part_id, raw_number, normalized) VALUES (?, ?, ?)",
                partId, "ARCH4103", "ARCH4103");
    }

    @Test
    void onlyOwnerArchivesAndRestoreNeedsConfirmation() throws Exception {
        var employee = login("menedzher4103");
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/auth/me").session(employee))
                .andExpect(status().isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.owner").value(false))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.permissions.length()")
                        .value(Permission.values().length));
        mvc.perform(put("/api/parts/" + partId + "/archive").with(csrf()).session(employee)
                .contentType(MediaType.APPLICATION_JSON).content("{\"archived\":true}"))
                .andExpect(status().isForbidden())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.message")
                        .value(org.hamcrest.Matchers.containsString("владелец разборки")));
        var session = login("vladelec4103");
        archive(session, "{\"archived\":true}", 204);
        assertThat(jdbc.queryForObject("SELECT is_archived FROM " + TENANT + ".part WHERE id=?", Boolean.class, partId)).isTrue();
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/parts/catalog")
                .param("q", "Фара").param("missing", "true").session(session))
                .andExpect(status().isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.rows[?(@.id == " + partId + ")]").isEmpty());
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/parts/catalog")
                .param("q", "Фара").param("archived", "true").session(session))
                .andExpect(status().isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.rows[?(@.id == " + partId + ")]").isNotEmpty());
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/parts/" + partId + "/history").session(session))
                .andExpect(status().isOk());
        for (String path : new String[]{"/api/parts/search?q=Фара", "/api/parts/by-oem/ARCH4103"}) {
            mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(path).session(session))
                    .andExpect(status().isOk())
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$[?(@.id == " + partId + ")]").isEmpty());
        }
        archive(session, "{\"archived\":false}", 400);
        assertThat(jdbc.queryForObject("SELECT is_archived FROM " + TENANT + ".part WHERE id=?", Boolean.class, partId)).isTrue();
        archive(session, "{\"archived\":false,\"confirmed\":true}", 204);
        assertThat(jdbc.queryForObject("SELECT is_archived FROM " + TENANT + ".part WHERE id=?", Boolean.class, partId)).isFalse();
    }

    @Test
    void staleBasketCannotMakeANewReserveButExistingDealKeepsItsWorkflow() throws Exception {
        var session = login("vladelec4103");
        long warehouse = warehouse(session);
        partId = receivedPart(session, warehouse);
        long oldDeal = postJson(session, "/api/deals", dealBody(warehouse, true), 201).path("id").asLong();
        assertThat(reserved()).isEqualByComparingTo("1");
        archive(session, "{\"archived\":true}", 204);

        mvc.perform(post("/api/deals").with(csrf()).session(session)
                        .contentType(MediaType.APPLICATION_JSON).content(dealBody(warehouse, true)))
                .andExpect(status().isConflict())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.message")
                        .value(org.hamcrest.Matchers.allOf(org.hamcrest.Matchers.containsString("архив"),
                                org.hamcrest.Matchers.containsString("ARCH-SALE4103"),
                                org.hamcrest.Matchers.containsString("б/у"))));
        assertThat(reserved()).isEqualByComparingTo("1");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM " + TENANT + ".deal_item WHERE part_id=?",
                Integer.class, partId)).isEqualTo(1);

        postJson(session, "/api/deals/" + oldDeal + "/issue", "{}", 200);
        assertThat(reserved()).isEqualByComparingTo("0");
        assertThat(jdbc.queryForObject("SELECT qty_on_hand FROM " + TENANT + ".part WHERE id=?",
                java.math.BigDecimal.class, partId)).isEqualByComparingTo("1");
        assertThat(jdbc.queryForObject("SELECT is_archived FROM " + TENANT + ".part WHERE id=?",
                Boolean.class, partId)).isTrue();
        archive(session, "{\"archived\":false,\"confirmed\":true}", 204);
        postJson(session, "/api/deals", dealBody(warehouse, true), 201);
        assertThat(reserved()).isEqualByComparingTo("1");
    }

    @Test
    void archiveCommittedAfterBasketCheckPreventsTheReserve() throws Exception {
        var session = login("vladelec4103");
        long warehouse = warehouse(session);
        partId = receivedPart(session, warehouse);
        var requiresNew = new TransactionTemplate(transactionManager);
        requiresNew.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        var committedArchive = new AtomicBoolean(false);
        reserveCheckpoint.arm(partId, () -> {
            // Вторая настоящая транзакция коммитит архив после проверки
            // корзины, но до UPDATE. Ручной harness затем всегда вызывает super.
            requiresNew.execute(tx -> {
                parts.archive(partId, true, false, owner);
                return null;
            });
            committedArchive.set(true);
        });

        var reply = mvc.perform(post("/api/deals").with(csrf()).session(session)
                        .contentType(MediaType.APPLICATION_JSON).content(dealBody(warehouse, true)))
                .andReturn();
        assertThat(committedArchive).isTrue();
        assertThat(jdbc.queryForObject("SELECT is_archived FROM " + TENANT + ".part WHERE id=?",
                Boolean.class, partId)).isTrue();
        status().isConflict().match(reply);
        org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.message")
                .value(org.hamcrest.Matchers.containsString("архив")).match(reply);
        assertThat(reserved()).isEqualByComparingTo("0");
    }

    @Test
    void marketplaceOrderIsRecordedWithoutANewReserveForArchivedPart() throws Exception {
        var session = login("vladelec4103");
        long warehouse = warehouse(session);
        partId = receivedPart(session, warehouse);
        archive(session, "{\"archived\":true}", 204);
        String body = "{\"marketplace\":\"DROM\",\"orderNo\":\"archive-" + partId
                + "\",\"items\":[{\"partId\":" + partId + ",\"warehouseId\":" + warehouse + ",\"quantity\":1}]}";
        JsonNode accepted = postJson(session, "/api/deals/orders", body, 201);
        assertThat(accepted.path("deal").path("status").asText()).isEqualTo("DRAFT");
        assertThat(accepted.path("deal").path("items").get(0).path("status").asText()).isEqualTo("DRAFT");
        assertThat(accepted.path("missing").get(0).asText()).contains("архив");
        assertThat(reserved()).isEqualByComparingTo("0");
        JsonNode replay = postJson(session, "/api/deals/orders", body, 200);
        assertThat(replay.path("replayed").asBoolean()).isTrue();
        assertThat(replay.path("deal").path("id").asLong()).isEqualTo(accepted.path("deal").path("id").asLong());
        assertThat(reserved()).isEqualByComparingTo("0");
    }

    @Test
    void archivedExpectedPartCannotTakeNewPromisesAndOldPreorderStillReceives() throws Exception {
        var session = login("vladelec4103");
        long warehouse = warehouse(session);
        long supply = postJson(session, "/api/intake/supplies",
                "{\"kind\":\"CONTAINER\",\"number\":\"archive-" + partId + "\"}", 201).path("id").asLong();
        jdbc.update("UPDATE " + TENANT + ".part SET expected_origin=true, supply_id=?, quantity=2 WHERE id=?",
                supply, partId);
        long oldDeal = postJson(session, "/api/deals", dealBody(warehouse, true), 201).path("id").asLong();
        archive(session, "{\"archived\":true}", 204);
        for (boolean withTerm : new boolean[]{true, false}) {
            mvc.perform(post("/api/deals").with(csrf()).session(session)
                            .contentType(MediaType.APPLICATION_JSON).content(dealBody(warehouse, withTerm)))
                    .andExpect(status().isConflict())
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.message")
                            .value(org.hamcrest.Matchers.containsString("архив")));
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM " + TENANT + ".deal_item WHERE part_id=?",
                Integer.class, partId)).isEqualTo(1);
        postJson(session, "/api/intake/receipts", "{\"warehouseId\":" + warehouse
                + ",\"supplyId\":" + supply + ",\"requestId\":\"archive-preorder-" + partId
                + "\",\"items\":[{\"partId\":" + partId
                + ",\"rawName\":\"Приёмка обещанного\",\"quantity\":1,\"price\":1000,\"condition\":\"USED\"}]}", 201);
        assertThat(reserved()).isEqualByComparingTo("1");
        assertThat(jdbc.queryForObject("SELECT status FROM " + TENANT + ".deal_item WHERE deal_id=? AND part_id=?",
                String.class, oldDeal, partId)).isEqualTo("RESERVED");
    }

    private long warehouse(MockHttpSession session) throws Exception {
        JsonNode rows = JSON.readTree(mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .get("/api/organization/warehouses").session(session))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
        if (!rows.isEmpty()) return rows.get(0).path("id").asLong();
        long branch = postJson(session, "/api/organization/branches", "{\"name\":\"Архив4103\"}", 201).path("id").asLong();
        return postJson(session, "/api/organization/warehouses",
                "{\"name\":\"Архив4103\",\"branchId\":" + branch + "}", 201).path("id").asLong();
    }

    private long receivedPart(MockHttpSession session, long warehouse) throws Exception {
        long found = postJson(session, "/api/intake/receipts", "{\"warehouseId\":" + warehouse
                + ",\"requestId\":\"archive-stock-" + partId
                + "\",\"items\":[{\"rawName\":\"Фара для архива\",\"quantity\":2,\"price\":1000,\"condition\":\"USED\"}]}", 201)
                .path("parts").get(0).path("id").asLong();
        jdbc.update("INSERT INTO " + TENANT + ".part_oem (part_id, raw_number, normalized, is_primary)"
                + " VALUES (?, 'ARCH-SALE4103', 'ARCHSALE4103', true)", found);
        return found;
    }

    private String dealBody(long warehouse, boolean withTerm) {
        String term = withTerm ? "\"reservedUntil\":\"" + Instant.now().plus(Duration.ofDays(14)) + "\"," : "";
        return "{" + term + "\"items\":[{\"partId\":" + partId
                + ",\"warehouseId\":" + warehouse + ",\"quantity\":1}]}";
    }

    private java.math.BigDecimal reserved() {
        return jdbc.queryForObject("SELECT COALESCE(sum(qty_reserved),0) FROM " + TENANT + ".part_stock WHERE part_id=?",
                java.math.BigDecimal.class, partId);
    }

    private JsonNode postJson(MockHttpSession session, String path, String body, int expected) throws Exception {
        String response = mvc.perform(post(path).with(csrf()).session(session)
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().is(expected)).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return JSON.readTree(response);
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class ReserveHarness {
        @Bean
        ReserveCheckpoint reserveCheckpoint() {
            return new ReserveCheckpoint();
        }

        @Bean
        @Primary
        StockReservationRepository checkpointReservations(EntityManager entityManager,
                PartChangeLog changes, StockNaming naming, PartNaming partNaming,
                ReserveCheckpoint checkpoint) {
            return new CheckpointReservations(entityManager, changes, naming, partNaming, checkpoint);
        }
    }

    static class CheckpointReservations extends StockReservationRepository {
        private final ReserveCheckpoint checkpoint;

        CheckpointReservations(EntityManager entityManager, PartChangeLog changes,
                StockNaming naming, PartNaming partNaming, ReserveCheckpoint checkpoint) {
            super(entityManager, changes, naming, partNaming);
            this.checkpoint = checkpoint;
        }

        @Override
        public void reserve(Long partId, Long warehouseId, BigDecimal quantity) {
            checkpoint.beforeReserve(partId);
            super.reserve(partId, warehouseId, quantity);
        }
    }

    static class ReserveCheckpoint {
        private record Hook(Long partId, Runnable action) {}
        private final AtomicReference<Hook> pending = new AtomicReference<>();

        void arm(Long partId, Runnable action) {
            pending.set(new Hook(partId, action));
        }

        void clear() {
            pending.set(null);
        }

        void beforeReserve(Long partId) {
            Hook hook = pending.get();
            if (hook != null && hook.partId().equals(partId) && pending.compareAndSet(hook, null)) {
                hook.action().run();
            }
        }
    }

    private void archive(MockHttpSession session, String body, int expected) throws Exception {
        mvc.perform(put("/api/parts/" + partId + "/archive").with(csrf()).session(session)
                .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().is(expected));
    }

    private MockHttpSession login(String login) throws Exception {
        return (MockHttpSession) mvc.perform(post("/api/auth/login").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"company\":\"%s\",\"login\":\"%s\",\"password\":\"%s\"}"
                                .formatted(COMPANY, login, PASSWORD)))
                .andExpect(status().isOk())
                .andReturn().getRequest().getSession(false);
    }

    /** Фикстура пишет то, что называет: имя, роль и пароль — заново при каждом методе. */
    private long member(String login, String name, String role) {
        jdbc.update("DELETE FROM " + TENANT + ".login_session");
        var found = jdbc.queryForList("SELECT id FROM " + TENANT + ".tenant_member WHERE login = ?",
                Long.class, login);
        if (!found.isEmpty()) {
            jdbc.update("UPDATE " + TENANT + ".tenant_member SET display_name = ?, role = ?,"
                            + " password_hash = ?, is_active = true WHERE id = ?",
                    name, role, passwordEncoder.encode(PASSWORD), found.get(0));
            return found.get(0);
        }
        return jdbc.queryForObject("INSERT INTO " + TENANT + ".tenant_member"
                        + " (display_name, role, login, password_hash) VALUES (?, ?, ?, ?) RETURNING id",
                Long.class, name, role, login, passwordEncoder.encode(PASSWORD));
    }
}
