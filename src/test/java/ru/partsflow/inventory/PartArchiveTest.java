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
import ru.partsflow.platform.tenant.TenantContext;

import java.sql.Timestamp;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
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
    private StockLedger ledger;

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
    void physicalStockAcrossWarehousesBlocksArchiveEvenWhenFullyReserved() throws Exception {
        var session = login("vladelec4103");
        long first = warehouse(session);
        long branch = jdbc.queryForObject("SELECT branch_id FROM " + TENANT + ".warehouse WHERE id=?",
                Long.class, first);
        long other = postJson(session, "/api/organization/warehouses",
                "{\"name\":\"Дальний склад архива\",\"branchId\":" + branch + "}", 201).path("id").asLong();
        partId = receivedPart(session, other);
        postJson(session, "/api/deals", dealBody(other, true).replace("\"quantity\":1", "\"quantity\":2"), 201);
        assertThat(reserved()).isEqualByComparingTo("2");
        var before = jdbc.queryForMap("SELECT * FROM " + TENANT + ".part WHERE id=?", partId);
        var stock = jdbc.queryForList("SELECT * FROM " + TENANT + ".part_stock WHERE part_id=? ORDER BY warehouse_id", partId);
        var changes = jdbc.queryForList("SELECT * FROM " + TENANT + ".part_change WHERE part_id=?", partId);
        long movements = jdbc.queryForObject("SELECT count(*) FROM " + TENANT + ".stock_movement WHERE part_id=?", Long.class, partId);
        long journal = jdbc.queryForObject("SELECT count(*) FROM " + TENANT + ".audit_log", Long.class);

        mvc.perform(put("/api/parts/" + partId + "/archive").with(csrf()).session(session)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"archived\":true}"))
                .andExpect(status().isConflict())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.message")
                        .value("На складах есть остатки товара. Продайте или спишите его, чтобы переместить в архив."));

        assertThat(jdbc.queryForMap("SELECT * FROM " + TENANT + ".part WHERE id=?", partId)).isEqualTo(before);
        assertThat(jdbc.queryForList("SELECT * FROM " + TENANT + ".part_stock WHERE part_id=? ORDER BY warehouse_id", partId)).isEqualTo(stock);
        assertThat(jdbc.queryForList("SELECT * FROM " + TENANT + ".part_change WHERE part_id=?", partId)).isEqualTo(changes);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM " + TENANT + ".stock_movement WHERE part_id=?", Long.class, partId)).isEqualTo(movements);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM " + TENANT + ".audit_log", Long.class)).isEqualTo(journal);
    }

    @Test
    void archiveWaitsForEarlierReceiptAndRejectsItsCommittedPhysicalStock() throws Exception {
        long warehouse = warehouse(login("vladelec4103"));
        var receiptWritten = new CountDownLatch(1);
        var archiveStarted = new CountDownLatch(1);
        var releaseReceipt = new CountDownLatch(1);
        var receiptPid = new AtomicInteger();
        var archivePid = new AtomicInteger();
        var workers = Executors.newFixedThreadPool(2);
        try {
            Future<?> receipt = workers.submit(() -> inTx(() -> {
                receiptPid.set(jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class));
                ledger.record(StockMovement.intake(partId, BigDecimal.ONE, warehouse, null));
                receiptWritten.countDown();
                awaitLatch(releaseReceipt);
                return null;
            }));
            awaitLatch(receiptWritten);
            Future<?> archive = workers.submit(() -> inTx(() -> {
                archivePid.set(jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class));
                archiveStarted.countDown();
                parts.archive(partId, true, false, owner);
                return null;
            }));
            awaitLatch(archiveStarted);
            awaitDatabaseBlock(archivePid.get(), receiptPid.get(), archive);
            releaseReceipt.countDown();
            receipt.get(15, TimeUnit.SECONDS);
            assertThatThrownBy(() -> archive.get(15, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(IllegalStateException.class)
                    .hasStackTraceContaining("На складах есть остатки товара");
            assertThat(jdbc.queryForObject("SELECT is_archived FROM " + TENANT + ".part WHERE id=?",
                    Boolean.class, partId)).isFalse();
            assertThat(jdbc.queryForObject("SELECT qty_on_hand FROM " + TENANT + ".part WHERE id=?",
                    BigDecimal.class, partId)).isEqualByComparingTo("1");
        } finally {
            finishWorkers(workers, releaseReceipt);
        }
    }

    @Test
    void laterReceiptWaitsForArchiveCommitAndRestoresWork() throws Exception {
        long warehouse = warehouse(login("vladelec4103"));
        var archiveWritten = new CountDownLatch(1);
        var receiptStarted = new CountDownLatch(1);
        var releaseArchive = new CountDownLatch(1);
        var archivePid = new AtomicInteger();
        var receiptPid = new AtomicInteger();
        var workers = Executors.newFixedThreadPool(2);
        try {
            Future<?> archive = workers.submit(() -> inTx(() -> {
                archivePid.set(jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class));
                parts.archive(partId, true, false, owner);
                archiveWritten.countDown();
                awaitLatch(releaseArchive);
                return null;
            }));
            awaitLatch(archiveWritten);
            Future<?> receipt = workers.submit(() -> inTx(() -> {
                receiptPid.set(jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class));
                receiptStarted.countDown();
                ledger.record(StockMovement.intake(partId, BigDecimal.ONE, warehouse, null));
                return null;
            }));
            awaitLatch(receiptStarted);
            awaitDatabaseBlock(receiptPid.get(), archivePid.get(), receipt);
            releaseArchive.countDown();
            archive.get(15, TimeUnit.SECONDS);
            receipt.get(15, TimeUnit.SECONDS);
            // Native R2: проведённый приход возвращает архивную позицию в работу.
            assertThat(jdbc.queryForObject("SELECT is_archived FROM " + TENANT + ".part WHERE id=?",
                    Boolean.class, partId)).isFalse();
            assertThat(jdbc.queryForObject("SELECT qty_on_hand FROM " + TENANT + ".part WHERE id=?",
                    BigDecimal.class, partId)).isEqualByComparingTo("1");
        } finally {
            finishWorkers(workers, releaseArchive);
        }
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
        long oldDeal = archiveEmptyThenReceive(session, warehouse, true);
        assertThat(reserved()).isEqualByComparingTo("1");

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
            // Legacy defensive fixture: внешний старый писатель сохранил
            // архив при остатке. Это не допустимая API-архивация после R2.
            requiresNew.execute(tx -> {
                ledger.record(StockMovement.writeOff(partId, new BigDecimal("2"), warehouse));
                parts.archive(partId, true, false, owner);
                ledger.record(StockMovement.intake(partId, new BigDecimal("2"), warehouse, null));
                jdbc.update("UPDATE " + TENANT + ".part SET is_archived=true WHERE id=?", partId);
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
        assertThat(jdbc.queryForObject("SELECT qty_on_hand FROM " + TENANT + ".part WHERE id=?",
                BigDecimal.class, partId)).isEqualByComparingTo("2");
        status().isConflict().match(reply);
        org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.message")
                .value(org.hamcrest.Matchers.containsString("архив")).match(reply);
        assertThat(reserved()).isEqualByComparingTo("0");
    }

    @Test
    void marketplaceOrderIsRecordedWithoutANewReserveForArchivedPart() throws Exception {
        var session = login("vladelec4103");
        long warehouse = warehouse(session);
        archiveEmptyThenReceive(session, warehouse, false);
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

    @Autowired
    private jakarta.persistence.EntityManager entityManager;

    @Test
    void draftKeepsArchiveAndPostingRestoresExistingPartWithoutChangingMoney() throws Exception {
        var session = login("vladelec4103");
        long warehouse = warehouse(session);
        jdbc.update("UPDATE " + TENANT + ".part SET condition='NEW', price=1700, cost_price=800 WHERE id=?", partId);
        archive(session, "{\"archived\":true}", 204);
        long doc = postJson(session, "/api/intake/incomes", "{\"warehouseId\":" + warehouse
                + ",\"requestId\":\"r2-" + partId + "\"}", 201).path("id").asLong();
        postJson(session, "/api/intake/incomes/" + doc + "/items", "{\"partId\":" + partId
                + ",\"quantity\":1,\"price\":800,\"overhead\":0}", 201);
        assertThat(jdbc.queryForObject("SELECT is_archived FROM " + TENANT + ".part WHERE id=?", Boolean.class, partId)).isTrue();
        assertThat(jdbc.queryForObject("SELECT qty_on_hand FROM " + TENANT + ".part WHERE id=?", BigDecimal.class, partId)).isZero();
        postJson(session, "/api/intake/incomes/" + doc + "/post", "{}", 200);
        assertThat(jdbc.queryForObject("SELECT is_archived FROM " + TENANT + ".part WHERE id=?", Boolean.class, partId)).isFalse();
        assertThat(jdbc.queryForObject("SELECT qty_on_hand FROM " + TENANT + ".part WHERE id=?", BigDecimal.class, partId)).isEqualByComparingTo("1");
        assertThat(jdbc.queryForObject("SELECT price FROM " + TENANT + ".part WHERE id=?", BigDecimal.class, partId)).isEqualByComparingTo("1700");
        assertThat(jdbc.queryForObject("SELECT cost_price FROM " + TENANT + ".part WHERE id=?", BigDecimal.class, partId)).isEqualByComparingTo("800");
        var beforeReplay = ledgerSnapshot();
        postJson(session, "/api/intake/incomes/" + doc + "/post", "{}", 200);
        assertThat(ledgerSnapshot()).isEqualTo(beforeReplay);
    }

    @Test
    void failedReceiptRollsBackArchiveMovementAuditAndOutboxWithManagedPart() throws Exception {
        var session = login("vladelec4103");
        long warehouse = warehouse(session);
        archive(session, "{\"archived\":true}", 204);
        var before = ledgerSnapshot();
        assertThatThrownBy(() -> inTx(() -> {
            Part managed = entityManager.find(Part.class, partId);
            assertThat(managed.isArchived()).isTrue();
            ledger.record(StockMovement.intake(partId, BigDecimal.ONE, warehouse, null));
            assertThat(managed.isArchived()).isFalse();
            assertThat(managed.getQtyOnHand()).isEqualByComparingTo("1");
            assertThat(managed.getStatus()).isEqualTo(PartStatus.IN_STOCK);
            throw new IllegalStateException("R2 rollback probe");
        })).isInstanceOf(IllegalStateException.class).hasMessage("R2 rollback probe");
        assertThat(ledgerSnapshot()).isEqualTo(before);
    }

    private java.util.Map<String, Object> ledgerSnapshot() {
        var snapshot = new java.util.LinkedHashMap<String, Object>();
        for (String table : new String[]{"part", "part_stock", "stock_movement", "audit_log", "outbox", "part_change"}) {
            var rows = jdbc.queryForList("SELECT * FROM " + TENANT + "." + table);
            // После настоящего RETURN outbox непуст: bytea читается каждый
            // раз новым byte[]. Сравниваем байты, а не адрес массива в JVM.
            rows.forEach(row -> row.replaceAll((key, value) -> value instanceof byte[] bytes
                    ? java.util.HexFormat.of().formatHex(bytes) : value));
            snapshot.put(table, rows);
        }
        return snapshot;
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

    @Test
    void archivedPhysicalPartIsExplicitWithoutChangingTotals() throws Exception {
        physicalArchiveVisibility("PART");
    }

    @Test
    void archivedPhysicalWheelIsExplicitWithoutChangingTotals() throws Exception {
        physicalArchiveVisibility("WHEEL");
    }

    private void physicalArchiveVisibility(String line) throws Exception {
        var session = login("vladelec4103");
        long branch = postJson(session, "/api/organization/branches", "{\"name\":\"Явность " + line + "\"}", 201).path("id").asLong();
        long warehouse = postJson(session, "/api/organization/warehouses", "{\"branchId\":" + branch
                + ",\"name\":\"Явность " + line + "\"}", 201).path("id").asLong();
        long active = physicalPosition(session, warehouse, line);
        long returned = physicalPosition(session, warehouse, line);
        long zero = physicalPosition(session, warehouse, line);
        JsonNode deal = postJson(session, "/api/deals", "{\"items\":[{\"partId\":" + returned
                + ",\"warehouseId\":" + warehouse + ",\"quantity\":1},{\"partId\":" + zero
                + ",\"warehouseId\":" + warehouse + ",\"quantity\":1}]}", 201);
        long dealId = deal.path("id").asLong();
        postJson(session, "/api/deals/" + dealId + "/issue", "{}", 200);
        partId = returned;
        archive(session, "{\"archived\":true}", 204);
        partId = zero;
        archive(session, "{\"archived\":true}", 204);
        postJson(session, "/api/deals/" + dealId + "/returns", "{\"warehouseId\":" + warehouse
                + ",\"items\":[{\"dealItemId\":" + deal.path("items").get(0).path("id").asLong()
                + ",\"restocked\":true}]}", 201);
        assertThat(jdbc.queryForObject("SELECT is_archived FROM " + TENANT + ".part WHERE id=?", Boolean.class, returned)).isTrue();
        assertThat(jdbc.queryForObject("SELECT qty_on_hand FROM " + TENANT + ".part WHERE id=?", BigDecimal.class, returned)).isEqualByComparingTo("1");
        long inventory = postJson(session, "/api/inventory/sessions", "{\"warehouseId\":" + warehouse + "}", 201).path("id").asLong();
        JsonNode rows = getJson(session, "/api/inventory/sessions/" + inventory + "/lines");
        JsonNode archivedRow = java.util.stream.StreamSupport.stream(rows.spliterator(), false)
                .filter(r -> r.path("partId").asLong() == returned).findFirst().orElseThrow();
        JsonNode code = java.util.stream.StreamSupport.stream(getJson(session, "/api/inventory/sessions/" + inventory + "/codes").spliterator(), false)
                .filter(r -> r.path("partId").asLong() == returned).findFirst().orElseThrow();
        assertThat(code.has("archived")).as("архивный скан не обозначен").isTrue();
        assertThat(code.path("archived").asBoolean()).isTrue();
        assertThat(archivedRow.has("archived")).as("архивная строка не обозначена").isTrue();
        assertThat(archivedRow.path("archived").asBoolean()).isTrue();
        assertThat(archivedRow.path("qtyExpected").decimalValue()).isEqualByComparingTo("1");
        assertThat(java.util.stream.StreamSupport.stream(rows.spliterator(), false)
                .filter(r -> r.path("partId").asLong() == active).findFirst().orElseThrow().path("archived").asBoolean()).isFalse();
        assertThat(java.util.stream.StreamSupport.stream(rows.spliterator(), false)
                .anyMatch(r -> r.path("partId").asLong() == zero)).isFalse();
        String summaryText = getText(session, "/api/reports/summary");
        JsonNode summary = JSON.readTree(summaryText);
        for (String product : new String[]{"PART", "WHEEL"}) {
            String key = product.equals("PART") ? "parts" : "wheels";
            var old = jdbc.queryForMap("SELECT count(*) AS n, COALESCE(sum(s.qty),0) AS qty, round(COALESCE(sum(s.qty*COALESCE(p.price,0)),0),2) AS amount"
                    + " FROM " + TENANT + ".part_stock s JOIN " + TENANT + ".part p ON p.id=s.part_id WHERE p.product_line=?", product);
            boolean lineExists = ((Number) old.remove("n")).longValue() > 0;
            if (!lineExists) { old.put("qty", BigDecimal.ZERO); old.put("amount", BigDecimal.ZERO); }
            assertThat(summary.path(key).toString()).as("прежний общий итог изменён")
                    .isEqualTo(JSON.readTree(JSON.writeValueAsString(old)).toString());
            assertThat(summaryText).contains("\"" + key + "\":" + JSON.writeValueAsString(old));
            String subset = product.equals("PART") ? "archivedParts" : "archivedWheels";
            assertThat(summary.has(subset)).as("архивная часть не обозначена").isTrue();
            var archived = jdbc.queryForMap("SELECT COALESCE(sum(s.qty),0) AS qty, round(COALESCE(sum(s.qty*COALESCE(p.price,0)),0),2) AS amount"
                    + " FROM " + TENANT + ".part_stock s JOIN " + TENANT + ".part p ON p.id=s.part_id WHERE p.product_line=? AND p.is_archived", product);
            if (!lineExists) { archived.put("qty", BigDecimal.ZERO); archived.put("amount", BigDecimal.ZERO); }
            assertThat(summary.path(subset).toString()).isEqualTo(JSON.readTree(JSON.writeValueAsString(archived)).toString());
        }
        postJson(session, "/api/inventory/sessions/" + inventory + "/counts", "{\"partId\":" + returned + ",\"qty\":0}", 200);
        postJson(session, "/api/inventory/sessions/" + inventory + "/counts", "{\"partId\":" + active + ",\"qty\":0}", 200);
        JsonNode differences = getJson(session, "/api/inventory/sessions/" + inventory + "/discrepancies");
        JsonNode difference = java.util.stream.StreamSupport.stream(differences.spliterator(), false)
                .filter(r -> r.path("partId").asLong() == returned).findFirst().orElseThrow();
        assertThat(difference.path("archived").asBoolean()).isTrue();
        assertThat(difference.path("delta").decimalValue()).isEqualByComparingTo("-1");
        postJson(session, "/api/inventory/sessions/" + inventory + "/finish", "{}", 200);
        JsonNode applied = postJson(session, "/api/inventory/sessions/" + inventory + "/apply", "{}", 200);
        assertThat(applied.path("adjusted").asInt()).isEqualTo(1);
        // Прежний availability guard не выдаёт архив в работу: недостача
        // архивной позиции остаётся blocked, активная корректируется как раньше.
        assertThat(applied.path("blocked")).hasSize(1);
        assertThat(jdbc.queryForObject("SELECT qty_on_hand FROM " + TENANT + ".part WHERE id=?", BigDecimal.class, returned)).isEqualByComparingTo("1");
        assertThat(jdbc.queryForObject("SELECT qty_on_hand FROM " + TENANT + ".part WHERE id=?", BigDecimal.class, active)).isZero();
        assertThat(jdbc.queryForObject("SELECT is_archived FROM " + TENANT + ".part WHERE id=?", Boolean.class, returned)).isTrue();
        // Отметка — состояние при чтении строки, qtyExpected остаётся снимком открытия.
        partId = returned;
        archive(session, "{\"archived\":false,\"confirmed\":true}", 204);
        JsonNode refreshed = getJson(session, "/api/inventory/sessions/" + inventory + "/lines");
        JsonNode restored = java.util.stream.StreamSupport.stream(refreshed.spliterator(), false)
                .filter(r -> r.path("partId").asLong() == returned).findFirst().orElseThrow();
        assertThat(restored.path("archived").asBoolean()).isFalse();
        assertThat(restored.path("qtyExpected")).isEqualTo(archivedRow.path("qtyExpected"));
    }

    private JsonNode getJson(MockHttpSession session, String path) throws Exception {
        return JSON.readTree(getText(session, path));
    }

    private String getText(MockHttpSession session, String path) throws Exception {
        return mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(path).session(session))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private long physicalPosition(MockHttpSession session, long warehouse, String line) throws Exception {
        if (line.equals("WHEEL")) {
            return postJson(session, "/api/wheels/sets", "{\"kind\":\"TYRE\",\"warehouseId\":" + warehouse
                    + ",\"quantity\":1,\"diameter\":16,\"tyreWidth\":205,\"tyreHeight\":55,\"price\":1000,\"condition\":\"USED\"}", 201)
                    .path("partIds").get(0).asLong();
        }
        return postJson(session, "/api/intake/receipts", "{\"warehouseId\":" + warehouse
                + ",\"requestId\":\"" + java.util.UUID.randomUUID() + "\",\"items\":[{\"rawName\":\"Явность архива\",\"quantity\":1,\"price\":1000,\"condition\":\"USED\"}]}", 201)
                .path("parts").get(0).path("id").asLong();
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

    /** Legacy defensive read/reserve fixture; SQL bypass не изображает API-переход. */
    private long archiveEmptyThenReceive(MockHttpSession session, long warehouse,
                                         boolean oldPromise) throws Exception {
        long supply = postJson(session, "/api/intake/supplies",
                "{\"kind\":\"CONTAINER\",\"number\":\"later-archive-" + partId + "\"}", 201).path("id").asLong();
        jdbc.update("UPDATE " + TENANT + ".part SET expected_origin=true, supply_id=?, quantity=2 WHERE id=?",
                supply, partId);
        long oldDeal = oldPromise
                ? postJson(session, "/api/deals", dealBody(warehouse, true), 201).path("id").asLong() : 0;
        archive(session, "{\"archived\":true}", 204);
        postJson(session, "/api/intake/receipts", "{\"warehouseId\":" + warehouse
                + ",\"supplyId\":" + supply + ",\"requestId\":\"later-archive-" + partId
                + "\",\"items\":[{\"partId\":" + partId
                + ",\"rawName\":\"Фара после архива\",\"quantity\":2,\"price\":1000,\"condition\":\"USED\"}]}", 201);
        assertThat(jdbc.queryForObject("SELECT is_archived FROM " + TENANT + ".part WHERE id=?",
                Boolean.class, partId)).isFalse();
        // Положительный архив возможен в старых/внешних данных; обычный
        // приход R2 выше уже вернул позицию в работу. Проверяем защиту чтения.
        jdbc.update("UPDATE " + TENANT + ".part SET is_archived=true WHERE id=?", partId);
        jdbc.update("INSERT INTO " + TENANT + ".part_oem (part_id, raw_number, normalized, is_primary)"
                + " VALUES (?, 'ARCH-SALE4103', 'ARCHSALE4103', true)", partId);
        assertThat(jdbc.queryForObject("SELECT is_archived FROM " + TENANT + ".part WHERE id=?",
                Boolean.class, partId)).isTrue();
        assertThat(jdbc.queryForObject("SELECT qty_on_hand FROM " + TENANT + ".part WHERE id=?",
                BigDecimal.class, partId)).isEqualByComparingTo("2");
        return oldDeal;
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

    private <T> T inTx(Supplier<T> action) {
        TenantContext.set(TENANT);
        try {
            return new TransactionTemplate(transactionManager).execute(tx -> action.get());
        } finally {
            TenantContext.clear();
        }
    }

    private static void awaitLatch(CountDownLatch latch) {
        try {
            if (!latch.await(15, TimeUnit.SECONDS)) throw new AssertionError("Транзакция не дошла до контрольной точки");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Ожидание транзакции прервано", interrupted);
        }
    }

    /** Ждём именно PostgreSQL lock wait, не предполагаем порядок по миллисекундам. */
    private void awaitDatabaseBlock(int waitingPid, int holdingPid, Future<?> waiting) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        do {
            if (Boolean.TRUE.equals(jdbc.queryForObject(
                    "SELECT ?::integer = ANY(pg_blocking_pids(?::integer))", Boolean.class, holdingPid, waitingPid))) return;
            if (waiting.isDone()) {
                waiting.get();
                throw new AssertionError("Операция завершилась, не дождавшись незавершённого изменения той же позиции");
            }
            Thread.yield();
        } while (System.nanoTime() < deadline);
        throw new AssertionError("Операция не встала в очередь блокировки той же позиции");
    }

    private static void finishWorkers(ExecutorService workers, CountDownLatch release) throws InterruptedException {
        release.countDown();
        workers.shutdown();
        if (!workers.awaitTermination(15, TimeUnit.SECONDS)) {
            workers.shutdownNow();
            throw new AssertionError("Тестовые транзакции не завершились");
        }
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
