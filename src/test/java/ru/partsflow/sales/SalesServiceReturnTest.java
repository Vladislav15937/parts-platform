package ru.partsflow.sales;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import ru.partsflow.platform.tenant.TenantContext;
import ru.partsflow.inventory.StockMovement;
import ru.partsflow.support.PostgresTestBase;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Сквозной тест продаж: сделка — выдача — возврат.
 *
 * <p>Проверяет то, что нельзя проверить на объектах в памяти: остаток после
 * выдачи и возврата ведёт триггер по журналу движений, баланс клиента —
 * триггер по журналу лицевого счёта, а порядок «снять резерв, потом списать»
 * стережёт триггер {@code part_stock_reserved_guard}. Если сервис нарушит
 * любое из этих правил, узнать об этом можно только против настоящей БД.
 */
@SpringBootTest(properties = "spring.jpa.hibernate.ddl-auto=none")
class SalesServiceReturnTest extends PostgresTestBase {

    private static final String TENANT = "t_000044";

    @Autowired
    private ru.partsflow.inventory.StockLedger ledger;

    @Autowired
    private SalesService salesService;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private ru.partsflow.reports.SoldItemsReportService report;

    @Autowired
    private TransactionTemplate transactionTemplate;

    private Long customerId;
    private Long managerId;
    private Long issueWarehouseId;
    private Long returnWarehouseId;

    @BeforeAll
    static void migrate() {
        provisionTenants(TENANT);
    }

    @BeforeEach
    void fixtures() {
        inTenant(() -> {
            Long branchId = jdbc.queryForObject(
                    "INSERT INTO branch (name) VALUES ('Филиал') RETURNING id", Long.class);
            issueWarehouseId = jdbc.queryForObject(
                    "INSERT INTO warehouse (branch_id, name) VALUES (?, 'Склад выдачи') RETURNING id",
                    Long.class, branchId);
            returnWarehouseId = jdbc.queryForObject(
                    "INSERT INTO warehouse (branch_id, name) VALUES (?, 'Склад возврата') RETURNING id",
                    Long.class, branchId);
            customerId = jdbc.queryForObject(
                    "INSERT INTO customer (name, phone) VALUES ('Автосервис на Ткацкой', '+79130000000') "
                            + "RETURNING id", Long.class);
            managerId = jdbc.queryForObject(
                    "INSERT INTO tenant_member (user_id, display_name, role) "
                            + "VALUES ((SELECT COALESCE(max(user_id), 0) + 1 FROM tenant_member), 'Пётр', 'SELLER') RETURNING id",
                    Long.class);
            return null;
        });
    }

    @Test
    @DisplayName("Возврат ставит деталь на склад возврата, а не на склад выдачи")
    void returnGoesToReturnWarehouse() {
        Long partId = partWithStock("Фара левая Camry V50", 1, new BigDecimal("8500"));

        Deal deal = inTenant(() -> issued(partId, new BigDecimal("8500")));
        Long itemId = deal.getItems().get(0).getId();

        assertThat(qty(partId, issueWarehouseId)).isEqualByComparingTo("0");

        DealReturn dealReturn = inTenant(() -> salesService.registerReturn(
                deal.getId(), returnWarehouseId, List.of(whole(itemId)),
                "Не подошёл", true, null, managerId));

        assertThat(dealReturn.getStatus()).isEqualTo(ReturnStatus.DONE);
        assertThat(dealReturn.getNumber()).as("документ возврата без номера").isNotNull();
        assertThat(dealReturn.getAmount()).isEqualByComparingTo("8500");

        assertThat(qty(partId, returnWarehouseId))
                .as("деталь не встала на склад возврата").isEqualByComparingTo("1");
        assertThat(qty(partId, issueWarehouseId))
                .as("деталь вернулась на склад выдачи, хотя принимали на другой")
                .isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("Возврат целиком закрывает сделку как возвращённую")
    void fullReturnClosesDeal() {
        Long partId = partWithStock("Бампер передний X-Trail", 1, new BigDecimal("12000"));

        Deal deal = inTenant(() -> issued(partId, new BigDecimal("12000")));
        Long itemId = deal.getItems().get(0).getId();

        inTenant(() -> salesService.registerReturn(deal.getId(), returnWarehouseId,
                List.of(whole(itemId)), null, true, null, managerId));

        assertThat(dealStatus(deal.getId())).isEqualTo("RETURNED");
        assertThat(itemStatus(itemId)).isEqualTo("RETURNED");
    }

    @Test
    @DisplayName("Частичный возврат оставляет сделку выданной")
    void partialReturnKeepsDealIssued() {
        Long firstPart = partWithStock("Дверь задняя левая", 1, new BigDecimal("6000"));
        Long secondPart = partWithStock("Крыло переднее правое", 1, new BigDecimal("4000"));

        Deal deal = inTenant(() -> {
            Deal created = salesService.createReserved(customerId, managerId,
                    Instant.now().plus(2, ChronoUnit.DAYS), null,
                    List.of(new SalesService.ItemRequest(firstPart, BigDecimal.ONE,
                                    new BigDecimal("6000"), issueWarehouseId),
                            new SalesService.ItemRequest(secondPart, BigDecimal.ONE,
                                    new BigDecimal("4000"), issueWarehouseId)),
                    List.of());
            return salesService.issue(created.getId(), managerId);
        });

        Long returnedItem = deal.getItems().stream()
                .filter(i -> i.getPartId().equals(firstPart)).findFirst().orElseThrow().getId();

        inTenant(() -> salesService.registerReturn(deal.getId(), returnWarehouseId,
                List.of(whole(returnedItem)), null, true, null, managerId));

        assertThat(dealStatus(deal.getId()))
                .as("сделка закрылась, хотя одна позиция осталась у клиента")
                .isEqualTo("ISSUED");
        assertThat(qty(firstPart, returnWarehouseId)).isEqualByComparingTo("1");
        assertThat(qty(secondPart, returnWarehouseId)).isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("Брак: деньги возвращают, на склад деталь не ставят")
    void defectiveReturnDoesNotRestock() {
        Long partId = partWithStock("Стартер 1NZ-FE", 1, new BigDecimal("5000"));

        Deal deal = inTenant(() -> issued(partId, new BigDecimal("5000")));
        Long itemId = deal.getItems().get(0).getId();

        DealReturn dealReturn = inTenant(() -> salesService.registerReturn(
                deal.getId(), returnWarehouseId,
                List.of(new SalesService.ReturnRequest(itemId, null, null, false)),
                "Не рабочий", true, null, managerId));

        assertThat(dealReturn.getAmount()).isEqualByComparingTo("5000");
        assertThat(stockRows(partId, returnWarehouseId))
                .as("бракованная деталь встала в остаток и снова продаётся").isZero();
        assertThat(balance()).as("деньги за брак клиенту не вернули")
                .isEqualByComparingTo("5000");
    }

    @Test
    @DisplayName("Возврат на лицевой счёт поднимает баланс клиента")
    void refundToAccountRaisesBalance() {
        Long partId = partWithStock("Генератор 2AZ-FE", 1, new BigDecimal("7000"));

        Deal deal = inTenant(() -> issued(partId, new BigDecimal("7000")));
        Long itemId = deal.getItems().get(0).getId();

        inTenant(() -> salesService.registerReturn(deal.getId(), returnWarehouseId,
                List.of(whole(itemId)), null, true, null, managerId));

        assertThat(balance()).isEqualByComparingTo("7000");
        assertThat(inTenant(() -> jdbc.queryForObject(
                "SELECT count(*) FROM customer_account_entry "
                        + "WHERE entry_type = 'DEAL_REFUND' AND customer_id = ?",
                Integer.class, customerId))).isEqualTo(1);
    }

    @Test
    @DisplayName("Возврат из кассы пишется расходным платежом, счёт не трогает")
    void refundFromCashRegisterCreatesOutgoingPayment() {
        Long partId = partWithStock("Радиатор кондиционера", 1, new BigDecimal("3000"));

        Deal deal = inTenant(() -> issued(partId, new BigDecimal("3000")));
        Long itemId = deal.getItems().get(0).getId();

        inTenant(() -> salesService.registerReturn(deal.getId(), returnWarehouseId,
                List.of(whole(itemId)), null, false, null, managerId));

        assertThat(balance()).as("возврат из кассы попал ещё и на лицевой счёт")
                .isEqualByComparingTo("0");
        assertThat(inTenant(() -> jdbc.queryForObject(
                "SELECT count(*) FROM payment WHERE direction = 'OUT' AND deal_id = ?",
                Integer.class, deal.getId()))).isEqualTo(1);
    }

    @Test
    @DisplayName("Невыданную позицию вернуть нельзя")
    void cannotReturnWhatWasNotIssued() {
        Long partId = partWithStock("Капот Camry V40", 1, new BigDecimal("9000"));

        Deal deal = inTenant(() -> salesService.createReserved(customerId, managerId,
                Instant.now().plus(1, ChronoUnit.DAYS), null,
                List.of(new SalesService.ItemRequest(partId, BigDecimal.ONE,
                        new BigDecimal("9000"), issueWarehouseId)), List.of()));
        Long itemId = deal.getItems().get(0).getId();

        assertThatThrownBy(() -> inTenant(() -> salesService.registerReturn(
                deal.getId(), returnWarehouseId, List.of(whole(itemId)),
                null, true, null, managerId)))
                .hasMessageContaining("Вернуть можно только выданное");
    }

    @Test
    @DisplayName("История возврата и сделки пишется отдельными лентами")
    void historyIsWrittenForBothDocuments() {
        Long partId = partWithStock("Фара правая Camry V50", 1, new BigDecimal("8500"));

        Deal deal = inTenant(() -> issued(partId, new BigDecimal("8500")));
        Long itemId = deal.getItems().get(0).getId();

        DealReturn dealReturn = inTenant(() -> salesService.registerReturn(
                deal.getId(), returnWarehouseId, List.of(whole(itemId)),
                "Не подошёл", true, null, managerId));

        List<DocumentEvent> dealHistory = inTenant(() -> salesService.history(deal.getId()));
        assertThat(dealHistory).extracting(DocumentEvent::getEventType)
                .contains("CREATED", "ISSUED", "RETURNED");
        assertThat(dealHistory).filteredOn(e -> "RETURNED".equals(e.getEventType()))
                .singleElement()
                .satisfies(e -> assertThat(e.getMessage()).contains("Не подошёл"));

        assertThat(inTenant(() -> jdbc.queryForObject(
                "SELECT count(*) FROM document_event WHERE document_type = 'RETURN' AND document_id = ?",
                Integer.class, dealReturn.getId()))).isEqualTo(1);
    }

    @Test
    void threePartialReturnsPreserveQuantityAndDiscountToTheKopeck() {
        BigDecimal price = new BigDecimal("10");
        Long part = partWithStock("Комплект колёс", 3, price);
        Deal deal = inTenant(() -> {
            Deal reserved = salesService.createReserved(customerId, managerId,
                    Instant.now().plus(2, ChronoUnit.DAYS), null,
                    List.of(new SalesService.ItemRequest(part, new BigDecimal("3"), price,
                            issueWarehouseId)), List.of());
            return salesService.issue(reserved.getId(), managerId);
        });
        Long item = deal.getItems().getFirst().getId();
        inTenant(() -> jdbc.update("UPDATE deal_item SET discount = 1 WHERE id = ?", item));

        var one = new SalesService.ReturnRequest(item, BigDecimal.ONE, null, false);
        for (String amount : List.of("9.67", "9.66", "9.67")) {
            assertThat(itemStatus(item)).isEqualTo("ISSUED");
            DealReturn returned = inTenant(() -> salesService.registerReturn(deal.getId(),
                    returnWarehouseId, List.of(one), null, true, null, managerId));
            assertThat(returned.getAmount()).isEqualByComparingTo(amount);
        }
        assertThat(itemStatus(item)).isEqualTo("RETURNED");
        assertThat(dealStatus(deal.getId())).isEqualTo("RETURNED");
        assertThat(balance()).isEqualByComparingTo("29");
        assertThat(qty(part, returnWarehouseId)).isZero();
        assertThatThrownBy(() -> inTenant(() -> salesService.registerReturn(deal.getId(),
                returnWarehouseId, List.of(one), null, true, null, managerId)))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void concurrentRepeatsRefundOnceAndDifferentContentIsRejected() throws Exception {
        Long part = partWithStock("Комплект", 3, BigDecimal.TEN);
        Deal deal = inTenant(() -> {
            Deal reserved = salesService.createReserved(customerId, managerId, Instant.now().plusSeconds(120),
                    null, List.of(new SalesService.ItemRequest(part, new BigDecimal("3"), BigDecimal.TEN,
                            issueWarehouseId)), List.of());
            return salesService.issue(reserved.getId(), managerId);
        });
        Long item = deal.getItems().getFirst().getId();
        var key = java.util.UUID.randomUUID();
        var one = new SalesService.ReturnRequest(item, BigDecimal.ONE, new BigDecimal("4.25"), true);
        var ready = new java.util.concurrent.CyclicBarrier(2);
        java.util.concurrent.Callable<Long> submit = () -> {
            ready.await(10, java.util.concurrent.TimeUnit.SECONDS);
            return inTenant(() -> salesService.registerReturn(deal.getId(), returnWarehouseId,
                    List.of(one), "Не подошло", false, null, managerId, key)).getId();
        };
        try (var executor = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var first = executor.submit(submit);
            var second = executor.submit(submit);
            assertThat(first.get(15, java.util.concurrent.TimeUnit.SECONDS))
                    .isEqualTo(second.get(15, java.util.concurrent.TimeUnit.SECONDS));
        }
        assertThat(qty(part, returnWarehouseId)).isEqualByComparingTo("1");
        assertThat(inTenant(() -> jdbc.queryForObject("SELECT sum(amount) FROM payment WHERE deal_id=?"
                + " AND direction='OUT'", BigDecimal.class, deal.getId()))).isEqualByComparingTo("4.25");
        assertThatThrownBy(() -> inTenant(() -> salesService.registerReturn(deal.getId(), returnWarehouseId,
                List.of(one), "Изменено", false, null, managerId, key))).hasMessageContaining("другими параметрами");
        var filter = new ru.partsflow.reports.SoldItemsReportService.Filter(null, null, issueWarehouseId,
                null, null, null);
        var page = inTenant(() -> report.page(filter, null, null));
        assertThat(page.rows()).singleElement().satisfies(row -> {
            assertThat(row.quantity()).isEqualByComparingTo("2");
            assertThat(row.price()).isEqualByComparingTo("10");
            assertThat(row.profit()).isEqualByComparingTo("6");
            assertThat(row.revenue()).isEqualByComparingTo("25.75");
        });
        assertThat(page.totals().revenue()).isEqualByComparingTo("25.75");
        assertThat(page.totals().cost()).isEqualByComparingTo("8");
        assertThat(page.totals().profit()).isEqualByComparingTo("17.75");
        var csv = new java.util.ArrayList<List<String>>();
        inTenant(() -> { report.export(filter, csv::add); return null; });
        var header = ru.partsflow.reports.SoldItemsReportService.exportHeader();
        assertThat(csv).singleElement().satisfies(row -> {
            assertThat(new BigDecimal(row.get(header.indexOf("Количество")))).isEqualByComparingTo("2");
            assertThat(new BigDecimal(row.get(header.indexOf("Выручка")))).isEqualByComparingTo("25.75");
        });
        // Прежний писатель закрывал сделку и строку при первом частичном возврате.
        inTenant(() -> {
            jdbc.update("UPDATE deal_return_item SET deal_item_id=NULL, deal_id=NULL WHERE deal_item_id=?", item);
            jdbc.update("UPDATE deal_item SET status='RETURNED' WHERE id=?", item);
            return jdbc.update("UPDATE deal SET status='RETURNED' WHERE id=?", deal.getId());
        });
        var issuedDay = java.time.LocalDate.now().withDayOfMonth(15).minusMonths(2);
        var refundDay = issuedDay.plusMonths(1);
        inTenant(() -> jdbc.update("UPDATE deal SET issued_at=?::date + interval '12 hours',"
                        + " closed_at=?::date + interval '12 hours' WHERE id=?",
                issuedDay, refundDay, deal.getId()));
        var issueFilter = new ru.partsflow.reports.SoldItemsReportService.Filter(issuedDay, issuedDay,
                issueWarehouseId, null, null, null);
        var refundFilter = new ru.partsflow.reports.SoldItemsReportService.Filter(refundDay, refundDay,
                issueWarehouseId, null, null, null);
        assertThat(inTenant(() -> report.page(issueFilter, null, null)).totals().revenue())
                .isEqualByComparingTo("25.75");
        assertThat(inTenant(() -> report.page(refundFilter, null, null)).rows()).isEmpty();
        var issued = inTenant(() -> salesService.listDeals(List.of(DealStatus.ISSUED), null, managerId, 20));
        assertThat(issued.items()).singleElement().satisfies(row -> {
            assertThat(row.id()).isEqualTo(deal.getId());
            assertThat(row.status()).isEqualTo(DealStatus.ISSUED);
        });
        assertThat(inTenant(() -> salesService.listDeals(List.of(DealStatus.RETURNED), null, managerId, 20))
                .items()).isEmpty();
        for (String invalidQuantity : List.of("0", "-1", "0.0001")) {
            var invalid = new SalesService.ReturnRequest(item, new BigDecimal(invalidQuantity), null, false);
            assertThatThrownBy(() -> inTenant(() -> salesService.registerReturn(deal.getId(), returnWarehouseId,
                    List.of(invalid), null, true, null, managerId)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("должно быть положительным, с точностью до тысячной")
                    .hasMessageNotContaining("Доступно к возврату");
        }
        var extra = new SalesService.ReturnRequest(item, new BigDecimal("3"), null, false);
        assertThatThrownBy(() -> inTenant(() -> salesService.registerReturn(deal.getId(), returnWarehouseId,
                List.of(extra), null, true, null, managerId))).hasMessageContaining("Доступно к возврату: 2");
        var lastTwo = new SalesService.ReturnRequest(item, new BigDecimal("2"), null, false);
        var together = new java.util.concurrent.CyclicBarrier(2);
        java.util.concurrent.Callable<Boolean> finish = () -> {
            together.await(10, java.util.concurrent.TimeUnit.SECONDS);
            try {
                var returned = inTenant(() -> salesService.registerReturn(deal.getId(), returnWarehouseId,
                        List.of(lastTwo), null, true, null, managerId, java.util.UUID.randomUUID()));
                assertThat(returned.getAmount()).isEqualByComparingTo("20");
                return true;
            } catch (IllegalStateException unavailable) {
                assertThat(unavailable).hasMessageContaining("остатка");
                return false;
            }
        };
        try (var executor = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var first = executor.submit(finish);
            var second = executor.submit(finish);
            assertThat(List.of(first.get(15, java.util.concurrent.TimeUnit.SECONDS),
                    second.get(15, java.util.concurrent.TimeUnit.SECONDS))).containsExactlyInAnyOrder(true, false);
        }
        assertThat(balance()).isEqualByComparingTo("20");
        assertThat(dealStatus(deal.getId())).isEqualTo("RETURNED");
    }

    @Test
    void ambiguousLegacyReturnAppearsOnceOutsideRevenueInReportAndExport() {
        Long part = partWithStock("Две строки одного товара", 2, BigDecimal.TEN);
        Deal deal = inTenant(() -> {
            var line = new SalesService.ItemRequest(part, BigDecimal.ONE, BigDecimal.TEN, issueWarehouseId);
            Deal reserved = salesService.createReserved(customerId, managerId, Instant.now().plusSeconds(120),
                    null, List.of(line, line), List.of());
            return salesService.issue(reserved.getId(), managerId);
        });
        long doc = inTenant(() -> {
            long id = jdbc.queryForObject("INSERT INTO deal_return (deal_id, amount, status)"
                    + " VALUES (?, 8, 'DONE') RETURNING id", Long.class, deal.getId());
            jdbc.update("INSERT INTO deal_return_item (return_id,part_id,quantity,amount) VALUES (?,?,1,8)",
                    id, part);
            return id;
        });
        var filter = new ru.partsflow.reports.SoldItemsReportService.Filter(null, null, issueWarehouseId,
                null, null, null);
        var page = inTenant(() -> report.page(filter, null, null));
        assertThat(page.rows()).isEmpty();
        var availability = inTenant(() -> salesService.returnableQuantities(List.of(deal.getId())));
        assertThat(availability).hasSize(2);
        assertThat(availability.values()).containsOnlyNulls();
        assertThat(page.unresolved().entries()).isOne();
        assertThat(page.unresolved().amount()).isEqualByComparingTo("8");
        assertThatThrownBy(() -> inTenant(() -> salesService.registerReturn(deal.getId(), returnWarehouseId,
                List.of(whole(deal.getItems().getFirst().getId())), null, true, null, managerId)))
                .hasMessageContaining("подтверждённого остатка");
        var csv = new java.util.ArrayList<List<String>>();
        inTenant(() -> { report.export(filter, csv::add); return null; });
        assertThat(csv).singleElement().satisfies(row -> {
            assertThat(row).anyMatch(cell -> cell.contains("требует сверки"));
            assertThat(new BigDecimal(row.getLast())).isEqualByComparingTo("8");
        });
        inTenant(() -> jdbc.update("UPDATE deal_return SET amount=9 WHERE id=?", doc));
        assertThat(inTenant(() -> report.page(filter, null, null)).unresolved().amount())
                .isEqualByComparingTo("9");
        inTenant(() -> jdbc.update("UPDATE deal_return SET status='CANCELLED' WHERE id=?", doc));
        assertThat(inTenant(() -> report.page(filter, null, null)).totals().quantity()).isEqualByComparingTo("2");
        Long first = deal.getItems().getFirst().getId();
        Long second = deal.getItems().getLast().getId();
        inTenant(() -> salesService.registerReturn(deal.getId(), returnWarehouseId, List.of(whole(first)),
                null, true, null, managerId));
        assertThat(inTenant(() -> report.page(filter, null, null)).rows())
                .singleElement().satisfies(row -> assertThat(row.itemId()).isEqualTo(second));
    }

    // ---------- фикстуры ----------

    private static SalesService.ReturnRequest whole(Long itemId) {
        return SalesService.ReturnRequest.whole(itemId);
    }

    /** Сделка, доведённая до выдачи: остаток списан, резерв снят. */
    private Deal issued(Long partId, BigDecimal price) {
        Deal created = salesService.createReserved(customerId, managerId,
                Instant.now().plus(1, ChronoUnit.DAYS), null,
                List.of(new SalesService.ItemRequest(partId, BigDecimal.ONE, price,
                        issueWarehouseId)),
                List.of());
        return salesService.issue(created.getId(), managerId);
    }

    private Long partWithStock(String title, int quantity, BigDecimal price) {
        return inTenant(() -> {
            Long partId = jdbc.queryForObject("""
                    INSERT INTO part (category_id, title, price, cost_price, status)
                    VALUES (1, ?, ?, ?, 'IN_STOCK') RETURNING id""",
                    Long.class, title, price, price.multiply(new BigDecimal("0.4")));
            ledger.record(StockMovement.intake(partId, java.math.BigDecimal.valueOf(quantity), issueWarehouseId, null));
            return partId;
        });
    }

    private BigDecimal qty(Long partId, Long warehouseId) {
        return inTenant(() -> {
            List<BigDecimal> found = jdbc.queryForList(
                    "SELECT qty FROM part_stock WHERE part_id = ? AND warehouse_id = ?",
                    BigDecimal.class, partId, warehouseId);
            return found.isEmpty() ? BigDecimal.ZERO : found.get(0);
        });
    }

    private int stockRows(Long partId, Long warehouseId) {
        return inTenant(() -> jdbc.queryForObject(
                "SELECT count(*) FROM part_stock WHERE part_id = ? AND warehouse_id = ?",
                Integer.class, partId, warehouseId));
    }

    /**
     * Остаток лицевого счёта — по журналу, а не из колонки.
     *
     * <p>Колонки {@code customer.balance} больше нет: её вёл триггер, и вёл
     * неверно — знак операции живёт в Java, а он складывал суммы как есть,
     * отчего выдача со счёта его увеличивала. Замерено на живой схеме перед
     * удалением: пополнение 1000 и выдача 400 давали 1400 при верных 600.
     */
    private BigDecimal balance() {
        return inTenant(() -> jdbc.queryForObject("""
                SELECT COALESCE(sum(CASE entry_type
                                        WHEN 'TOP_UP'      THEN amount
                                        WHEN 'DEAL_REFUND' THEN amount
                                        WHEN 'CORRECTION'  THEN amount
                                        ELSE -amount END), 0)
                  FROM customer_account_entry WHERE customer_id = ?""",
                BigDecimal.class, customerId));
    }

    private String dealStatus(Long dealId) {
        return inTenant(() -> jdbc.queryForObject(
                "SELECT status FROM deal WHERE id = ?", String.class, dealId));
    }

    private String itemStatus(Long itemId) {
        return inTenant(() -> jdbc.queryForObject(
                "SELECT status FROM deal_item WHERE id = ?", String.class, itemId));
    }

    /**
     * Выполняет действие в контексте арендатора и внутри транзакции.
     *
     * <p>Транзакция здесь обязательна: {@code search_path} на схему арендатора
     * выставляет провайдер соединений Hibernate, и {@code JdbcTemplate} видит
     * нужную схему только пока переиспользует соединение транзакции. Без неё
     * запрос уйдёт в {@code public}.
     */
    private <T> T inTenant(Supplier<T> action) {
        try {
            TenantContext.set(TENANT);
            return transactionTemplate.execute(status -> action.get());
        } finally {
            TenantContext.clear();
        }
    }
}
