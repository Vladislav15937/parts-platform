package ru.partsflow.inventory;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;
import ru.partsflow.platform.tenant.TenantContext;
import ru.partsflow.support.PostgresTestBase;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Count и лист проверяются на одних настоящих остатках, включая BOTH и оба пути адреса. */
@SpringBootTest(properties = "spring.jpa.hibernate.ddl-auto=none")
@AutoConfigureMockMvc
class InventoryFiltersHttpTest extends PostgresTestBase {
    private static final String TENANT = "t_003369";
    @Autowired private MockMvc mvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private TransactionTemplate transactions;
    @Autowired private PasswordEncoder passwords;
    @Autowired private StockLedger ledger;
    @Autowired private InventoryService inventory;
    @Autowired private ObjectMapper json;
    private MockHttpSession user;
    private long a;
    private long b;
    private long name;

    @BeforeAll
    static void migrate() {
        provisionTenants(TENANT);
    }

    @BeforeEach
    void fixtures() throws Exception {
        jdbc.update("""
                INSERT INTO public.tenant_registry (tenant_id, schema_name, company_name, code)
                VALUES (3369, ?, 'Отбор пересчёта', 'inventory-filters')
                ON CONFLICT (tenant_id) DO NOTHING""", TENANT);
        inTenant(() -> {
            if (jdbc.queryForObject("SELECT count(*) FROM tenant_member WHERE login = 'owner'", Long.class) == 0) {
                jdbc.update("""
                        INSERT INTO tenant_member (display_name, role, login, password_hash)
                        VALUES ('Владелец', 'OWNER', 'owner', ?)""", passwords.encode("пароль"));
            }
            Long branch = jdbc.queryForObject("INSERT INTO branch (name) VALUES ('Филиал') RETURNING id", Long.class);
            a = jdbc.queryForObject("INSERT INTO warehouse (branch_id, name) VALUES (?, 'Склад А') RETURNING id", Long.class, branch);
            b = jdbc.queryForObject("INSERT INTO warehouse (branch_id, name) VALUES (?, 'Склад Б') RETURNING id", Long.class, branch);
            name = jdbc.queryForObject("INSERT INTO part_name (name) VALUES (?) RETURNING id", Long.class, "Бампер " + a);
            return null;
        });
        user = (MockHttpSession) mvc.perform(post("/api/auth/login").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"company\":\"inventory-filters\",\"login\":\"owner\",\"password\":\"пароль\"}"))
                .andExpect(status().isOk()).andReturn().getRequest().getSession(false);
    }

    @AfterEach
    void cancelUnfinished() {
        inTenant(() -> {
            for (Long id : jdbc.queryForList("SELECT id FROM inventory_session WHERE status = 'OPEN'", Long.class)) {
                inventory.cancel(id);
            }
            return null;
        });
    }

    @Test
    void partsCountAndSnapshotUseTheSameNameSidesAndWarehouse() throws Exception {
        long first = part(a, name, "FRONT", "LEFT", null, null);
        long both = part(a, name, "BOTH", "BOTH", null, null);
        part(a, name, "REAR", "LEFT", null, null);
        part(a, name, "FRONT", "RIGHT", null, null);
        part(a, null, "FRONT", "LEFT", null, null);
        part(b, name, "FRONT", "LEFT", null, null);
        String query = "warehouseId=%d&mode=PARTS&partNameId=%d&sideFr=FRONT&sideLr=LEFT".formatted(a, name);
        preview(query, 2);
        long document = open(Map.of("warehouseId", a, "selection",
                Map.of("mode", "PARTS", "partNameId", name, "sideFr", "FRONT", "sideLr", "LEFT")), 2);
        assertThat(partsOf(document)).containsExactlyInAnyOrder(first, both);
        String signature = summary(document).get("selection").asText();
        inTenant(() -> { jdbc.update("UPDATE part_name SET name = 'Переименованный бампер' WHERE id = ?", name); return null; });
        assertThat(summary(document).get("selection").asText()).isEqualTo(signature);
        mvc.perform(get("/api/inventory/sessions/open?" + query).session(user))
                .andExpect(status().isOk()).andExpect(jsonPath("$.id").value(document));
        mvc.perform(get("/api/inventory/sessions/open?" + query.replace("sideFr=FRONT", "sideFr=REAR")).session(user))
                .andExpect(status().isNoContent());
    }

    @Test
    void emptySelectionStillRemembersTheExactConditions() throws Exception {
        String query = "warehouseId=%d&mode=PARTS&partNameId=%d&sideFr=FRONT".formatted(a, name);
        preview(query, 0);
        long document = open(Map.of("warehouseId", a, "selection",
                Map.of("mode", "PARTS", "partNameId", name, "sideFr", "FRONT")), 0);
        mvc.perform(get("/api/inventory/sessions/open?" + query).session(user))
                .andExpect(status().isOk()).andExpect(jsonPath("$.id").value(document));
        mvc.perform(get("/api/inventory/sessions/open?" + query.replace("FRONT", "REAR")).session(user))
                .andExpect(status().isNoContent());
    }

    @Test
    void wheelKindsAndOrdinaryPartsAreDifferentSelections() throws Exception {
        long tyre = part(a, null, null, null, null, "TYRE");
        long disc = part(a, null, null, null, null, "DISC");
        long assembly = part(a, null, null, null, null, "ASSEMBLY");
        part(a, name, null, null, null, null);
        part(b, null, null, null, null, "DISC");
        preview("warehouseId=" + a + "&mode=WHEELS&wheelKind=DISC", 1);
        preview("warehouseId=" + a + "&mode=WHEELS", 3);
        preview("warehouseId=" + a + "&mode=PARTS", 1);
        long document = open(Map.of("warehouseId", a, "selection", Map.of("mode", "WHEELS", "wheelKind", "DISC")), 1);
        assertThat(partsOf(document)).containsExactly(disc);
        assertThat(summary(document).get("selection").asText()).contains("Диск");
        mvc.perform(post("/api/inventory/sessions/{id}/cancel", document).session(user).with(csrf()))
                .andExpect(status().isOk());
        long all = open(Map.of("warehouseId", a, "selection", Map.of("mode", "WHEELS")), 3);
        assertThat(partsOf(all)).containsExactlyInAnyOrder(tyre, disc, assembly);
    }

    @Test
    void addressUsesTheRealCellOr0368SectionOnlyOnItsOwnWarehouse() throws Exception {
        Long cell = inTenant(() -> jdbc.queryForObject("INSERT INTO storage_cell (warehouse_id, code) VALUES (?, ?) RETURNING id",
                Long.class, a, "%02d-01-03-04-02".formatted(a)));
        long placed = part(a, name, null, null, cell, null);
        long assigned = part(a, name, null, null, null, null);
        long foreignPrefix = part(a, name, null, null, null, null);
        long shared = part(a, name, null, null, null, null);
        inTenant(() -> {
            jdbc.update("UPDATE part SET section = ? WHERE id IN (?, ?)", "%02d-01-03-04-02".formatted(b), placed, foreignPrefix);
            ledger.record(StockMovement.intake(shared, new BigDecimal("7"), b, null));
            return null;
        });
        for (long id : new long[]{assigned, shared}) {
            mvc.perform(put("/api/parts/{id}/section", id).with(csrf()).session(user)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json.writeValueAsString(Map.of("section", "%d-1-3-4-2".formatted(a)))))
                    .andExpect(status().isOk());
        }
        String query = "warehouseId=%d&mode=LOCATION&zone=1&row=3&section=4&shelf=2".formatted(a);
        preview(query, 3);
        preview(query.replace("warehouseId=" + a, "warehouseId=" + b), 0);
        long document = open(Map.of("warehouseId", a, "selection",
                Map.of("mode", "LOCATION", "zone", 1, "row", 3, "section", 4, "shelf", 2)), 3);
        assertThat(partsOf(document)).containsExactlyInAnyOrder(placed, assigned, shared);
    }

    @Test
    void legacySingleIgnoresStrayGlobalLinesAndAcceptsCountsWithoutWarehouse() throws Exception {
        long part = part(a, name, null, null, null, null);
        inTenant(() -> { ledger.record(StockMovement.intake(part, new BigDecimal("7"), b, null)); return null; });
        long document = open(Map.of("warehouseId", a), 1);
        inTenant(() -> {
            jdbc.update("UPDATE inventory_session SET selection = NULL, note = 'Старый комментарий' WHERE id = ?", document);
            jdbc.update("""
                    INSERT INTO inventory_warehouse_line (session_id, part_id, warehouse_id, qty_expected, qty_counted, counted_at)
                    VALUES (?, ?, ?, 100, 0, now())""", document, part, b);
            return null;
        });
        assertThat(partsOf(document)).containsExactly(part);
        assertThat(summary(document).get("lines").asInt()).isEqualTo(1);
        mvc.perform(post("/api/inventory/sessions/{id}/counts", document).with(csrf()).session(user)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("partId", part, "qty", 0))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.counted").value(1));
        mvc.perform(post("/api/inventory/sessions/{id}/finish", document).with(csrf()).session(user)).andExpect(status().isOk());
        mvc.perform(post("/api/inventory/sessions/{id}/apply", document).with(csrf()).session(user))
                .andExpect(status().isOk()).andExpect(jsonPath("$.adjusted").value(1));
        inTenant(() -> {
            assertThat(jdbc.queryForObject("SELECT qty FROM part_stock WHERE part_id = ? AND warehouse_id = ?", BigDecimal.class, part, b)).isEqualByComparingTo("7");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM stock_movement WHERE ref_type = 'INVENTORY' AND ref_id = ?", Long.class, document)).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT applied_at FROM inventory_warehouse_line WHERE session_id = ?", java.sql.Timestamp.class, document)).isNull();
            return null;
        });
        assertThat(summary(document).get("note").asText()).isEqualTo("Старый комментарий");
    }

    @Test
    void concurrentGlobalAndSingleOverlapButSeparateWarehousesDoNot() throws Exception {
        assertThat(openTogether("{\"warehouseId\":null}", "{\"warehouseId\":%d}".formatted(a)))
                .containsExactlyInAnyOrder(201, 409);
        cancelUnfinished();
        assertThat(openTogether("{\"warehouseId\":%d}".formatted(a), "{\"warehouseId\":%d}".formatted(b)))
                .containsExactlyInAnyOrder(201, 201);
    }

    private List<Integer> openTogether(String first, String second) throws Exception {
        var pool = Executors.newFixedThreadPool(2);
        var start = new CountDownLatch(1);
        try {
            var one = pool.submit(() -> { start.await(); return openStatus(first); });
            var two = pool.submit(() -> { start.await(); return openStatus(second); });
            start.countDown();
            return List.of(one.get(), two.get());
        } finally {
            pool.shutdownNow();
        }
    }

    private int openStatus(String body) throws Exception {
        return mvc.perform(post("/api/inventory/sessions").with(csrf()).session(user)
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andReturn().getResponse().getStatus();
    }

    private long part(long warehouse, Long nameId, String frontRear, String leftRight, Long cell, String wheelKind) {
        return inTenant(() -> {
            Long id = jdbc.queryForObject("""
                    INSERT INTO part (category_id, title, price, part_name_id, side_fr, side_lr, product_line)
                    VALUES (1, 'Товар пересчёта', 100, ?, ?, ?, ?) RETURNING id""",
                    Long.class, nameId, frontRear, leftRight, wheelKind == null ? "PART" : "WHEEL");
            if (wheelKind != null) jdbc.update("INSERT INTO part_wheel (part_id, kind) VALUES (?, ?)", id, wheelKind);
            ledger.record(StockMovement.intake(id, BigDecimal.ONE, warehouse, cell));
            return id;
        });
    }

    private void preview(String query, int expected) throws Exception {
        mvc.perform(get("/api/inventory/count?" + query).session(user))
                .andExpect(status().isOk()).andExpect(jsonPath("$.count").value(expected));
    }

    private long open(Map<String, Object> body, int expected) throws Exception {
        String response = mvc.perform(post("/api/inventory/sessions").with(csrf()).session(user)
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.lines").value(expected))
                .andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        return json.readTree(response).get("id").asLong();
    }

    private List<Long> partsOf(long document) throws Exception {
        String response = mvc.perform(get("/api/inventory/sessions/{id}/lines", document).session(user))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        List<Long> result = new ArrayList<>();
        json.readTree(response).forEach(line -> result.add(line.get("partId").asLong()));
        return result;
    }

    private JsonNode summary(long document) throws Exception {
        return json.readTree(mvc.perform(get("/api/inventory/sessions/{id}", document).session(user))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8));
    }

    private <T> T inTenant(Supplier<T> action) {
        TenantContext.set(TENANT);
        try { return transactions.execute(status -> action.get()); }
        finally { TenantContext.clear(); }
    }
}
