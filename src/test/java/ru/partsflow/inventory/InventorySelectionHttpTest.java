package ru.partsflow.inventory;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeAll;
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
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Суммарная поправка +1 скрыла бы потерю склада: нужны именно −1 в А и +2 в Б. */
@SpringBootTest(properties = "spring.jpa.hibernate.ddl-auto=none")
@AutoConfigureMockMvc
class InventorySelectionHttpTest extends PostgresTestBase {
    private static final String TENANT = "t_001369";
    @Autowired private MockMvc mvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private TransactionTemplate transactions;
    @Autowired private PasswordEncoder passwords;
    @Autowired private StockLedger ledger;
    @Autowired private ObjectMapper json;

    @BeforeAll
    static void migrate() {
        provisionTenants(TENANT);
    }

    @Test
    void oneDocumentKeepsEachWarehouseCountAndMovement() throws Exception {
        jdbc.update("""
                INSERT INTO public.tenant_registry (tenant_id, schema_name, company_name, code)
                VALUES (1369, ?, 'Общий пересчёт', 'inventory-selection')""", TENANT);
        long[] fixture = inTenant(() -> {
            jdbc.update("""
                    INSERT INTO tenant_member (display_name, role, login, password_hash)
                    VALUES ('Владелец', 'OWNER', 'owner', ?)""", passwords.encode("пароль"));
            Long branch = jdbc.queryForObject("INSERT INTO branch (name) VALUES ('Филиал') RETURNING id", Long.class);
            Long a = jdbc.queryForObject("INSERT INTO warehouse (branch_id, name) VALUES (?, 'Склад А') RETURNING id", Long.class, branch);
            Long b = jdbc.queryForObject("INSERT INTO warehouse (branch_id, name) VALUES (?, 'Склад Б') RETURNING id", Long.class, branch);
            Long part = jdbc.queryForObject("INSERT INTO part (category_id, title, price) VALUES (1, 'Общая фара', 100) RETURNING id", Long.class);
            ledger.record(StockMovement.intake(part, new BigDecimal("5"), a, null));
            ledger.record(StockMovement.intake(part, new BigDecimal("7"), b, null));
            return new long[]{a, b, part};
        });
        MockHttpSession user = (MockHttpSession) mvc.perform(post("/api/auth/login").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"company\":\"inventory-selection\",\"login\":\"owner\",\"password\":\"пароль\"}"))
                .andExpect(status().isOk()).andReturn().getRequest().getSession(false);

        // На прежнем коде @NotNull возвращает 400 вместо одного документа.
        String opened = mvc.perform(post("/api/inventory/sessions").with(csrf()).session(user)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"warehouseId\":null,\"selection\":{\"mode\":\"LOCATION\",\"description\":\"Ложная подпись клиента\"}}"))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.lines").value(2))
                .andExpect(jsonPath("$.selection.description").value("Все склады · весь товар"))
                .andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        long document = json.readTree(opened).get("id").asLong();
        mvc.perform(post("/api/inventory/sessions").with(csrf()).session(user)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"warehouseId\":%d}".formatted(fixture[0])))
                .andExpect(status().isConflict());
        // Повреждение другого физического набора не меняет режим документа.
        inTenant(() -> {
            jdbc.update("""
                    INSERT INTO inventory_line (session_id, part_id, qty_expected, qty_counted, counted_at)
                    VALUES (?, ?, 100, 0, now())""", document, fixture[2]);
            return null;
        });
        mvc.perform(get("/api/inventory/count?mode=LOCATION").session(user))
                .andExpect(status().isOk()).andExpect(jsonPath("$.count").value(2));
        String sheet = mvc.perform(get("/api/inventory/sessions/{id}/lines", document).session(user))
                .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(2))
                .andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        var rows = json.readTree(sheet);
        assertThat(rows.findValuesAsText("partId")).containsExactly(String.valueOf(fixture[2]), String.valueOf(fixture[2]));
        assertThat(rows.findValuesAsText("warehouseId")).containsExactlyInAnyOrder(String.valueOf(fixture[0]), String.valueOf(fixture[1]));
        mvc.perform(post("/api/inventory/sessions/{id}/counts", document).with(csrf()).session(user)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"partId\":%d,\"qty\":4}".formatted(fixture[2])))
                .andExpect(status().isBadRequest());
        count(user, document, fixture[2], fixture[0], 4);
        count(user, document, fixture[2], fixture[0], 4);
        count(user, document, fixture[2], fixture[1], 9);
        mvc.perform(post("/api/inventory/sessions/{id}/finish", document).with(csrf()).session(user))
                .andExpect(status().isOk()).andExpect(jsonPath("$.counted").value(2));
        mvc.perform(post("/api/inventory/sessions/{id}/apply", document).with(csrf()).session(user))
                .andExpect(status().isOk()).andExpect(jsonPath("$.adjusted").value(2));
        // Прежний отказ уже выполненному документу сохраняется; второго движения нет.
        mvc.perform(post("/api/inventory/sessions/{id}/apply", document).with(csrf()).session(user))
                .andExpect(status().isConflict());
        inTenant(() -> {
            assertThat(jdbc.queryForObject("SELECT qty FROM part_stock WHERE part_id = ? AND warehouse_id = ?", BigDecimal.class, fixture[2], fixture[0])).isEqualByComparingTo("4");
            assertThat(jdbc.queryForObject("SELECT qty FROM part_stock WHERE part_id = ? AND warehouse_id = ?", BigDecimal.class, fixture[2], fixture[1])).isEqualByComparingTo("9");
            assertThat(jdbc.queryForObject("SELECT qty_delta FROM stock_movement WHERE ref_type = 'INVENTORY' AND ref_id = ? AND from_warehouse_id = ?", BigDecimal.class, document, fixture[0])).isEqualByComparingTo("-1");
            assertThat(jdbc.queryForObject("SELECT qty_delta FROM stock_movement WHERE ref_type = 'INVENTORY' AND ref_id = ? AND to_warehouse_id = ?", BigDecimal.class, document, fixture[1])).isEqualByComparingTo("2");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM v_stock_discrepancy", Long.class)).isZero();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM inventory_session", Long.class)).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM stock_movement WHERE ref_type = 'INVENTORY' AND ref_id = ?", Long.class, document)).isEqualTo(2);
            assertThat(jdbc.queryForObject("SELECT applied_at FROM inventory_line WHERE session_id = ?", java.sql.Timestamp.class, document)).isNull();
            return null;
        });
    }

    private void count(MockHttpSession user, long document, long part, long warehouse, int qty) throws Exception {
        mvc.perform(post("/api/inventory/sessions/{id}/counts", document).with(csrf()).session(user)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"partId\":%d,\"warehouseId\":%d,\"qty\":%d}".formatted(part, warehouse, qty)))
                .andExpect(status().isOk());
    }

    private <T> T inTenant(Supplier<T> action) {
        TenantContext.set(TENANT);
        try {
            return transactions.execute(status -> action.get());
        } finally {
            TenantContext.clear();
        }
    }
}
