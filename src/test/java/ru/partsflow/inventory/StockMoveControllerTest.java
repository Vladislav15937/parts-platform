package ru.partsflow.inventory;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Перемещение между складами.
 *
 * <p>Документ и движения были написаны давно, но снаружи операция была
 * недоступна: клиент с филиалом не мог перевезти деталь, не залезая в базу.
 *
 * <p>Главное здесь — что перемещение не меняет общий остаток, а только его
 * раскладку по складам. Ошибка в эту сторону тихая: склад сойдётся,
 * а деталь окажется в двух местах или ни в одном.
 */
@SpringBootTest(properties = "spring.jpa.hibernate.ddl-auto=none")
@AutoConfigureMockMvc
class StockMoveControllerTest extends PostgresTestBase {

    private static final String TENANT = "t_000141";

    @Autowired
    private StockLedger ledger;

    @Autowired
    private ru.partsflow.sales.PreorderExpiryService expiry;

    @Autowired
    private StockReservationRepository reservations;

    @Autowired
    private MockMvc mvc;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private TransactionTemplate transactionTemplate;

    @Autowired
    private PasswordEncoder passwordEncoder;

    private Long fromWarehouse;
    private Long toWarehouse;

    @BeforeAll
    static void migrate() {
        provisionTenants(TENANT);
    }

    @BeforeEach
    void fixtures() {
        jdbc.update("DELETE FROM public.tenant_registry WHERE tenant_id = 141");
        jdbc.update("""
                INSERT INTO public.tenant_registry (tenant_id, schema_name, company_name, code)
                VALUES (141, ?, 'Разборка', 'moveco')""", TENANT);

        inTenant(() -> {
            member("vladelec", "Владелец", "OWNER");
            member("prodavets", "Продавец", "SELLER");
            member("kladovshchik", "Кладовщик", "STOREKEEPER");

            Long branch = jdbc.queryForObject(
                    "INSERT INTO branch (name) VALUES ('Филиал') RETURNING id", Long.class);
            fromWarehouse = jdbc.queryForObject(
                    "INSERT INTO warehouse (branch_id, name) VALUES (?, 'Ткацкая') RETURNING id",
                    Long.class, branch);
            toWarehouse = jdbc.queryForObject(
                    "INSERT INTO warehouse (branch_id, name) VALUES (?, 'Ангар') RETURNING id",
                    Long.class, branch);
            return null;
        });
    }

    @Test
    @DisplayName("Перемещение переносит остаток и не меняет общий")
    void moveShiftsStockBetweenWarehouses() throws Exception {
        Long partId = partWithStock("Фара для переезда", 3);

        mvc.perform(post("/api/stock/moves").with(csrf()).session(login("vladelec"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"fromWarehouseId":%d,"toWarehouseId":%d,
                                 "items":[{"partId":%d,"quantity":2}]}"""
                                .formatted(fromWarehouse, toWarehouse, partId)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("DONE"))
                .andExpect(jsonPath("$.number").isNumber());

        assertThat(qtyAt(partId, fromWarehouse)).isEqualByComparingTo("1");
        assertThat(qtyAt(partId, toWarehouse)).isEqualByComparingTo("2");

        // Перемещение меняет раскладку, а не количество: деталь не появилась
        // и не исчезла, она переехала.
        assertThat(totalQty(partId))
                .as("общий остаток изменился — перемещение создало или съело деталь")
                .isEqualByComparingTo("3");
    }

    @Test
    @DisplayName("Нельзя перевезти больше, чем лежит: 409, а не порча остатка")
    void movingMoreThanAvailableIsRejected() throws Exception {
        Long partId = partWithStock("Бампер для переезда", 1);

        mvc.perform(post("/api/stock/moves").with(csrf()).session(login("vladelec"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"fromWarehouseId":%d,"toWarehouseId":%d,
                                 "items":[{"partId":%d,"quantity":5}]}"""
                                .formatted(fromWarehouse, toWarehouse, partId)))
                .andExpect(status().isConflict())
                // Отказ обязан называть числа: «Операция нарушает целостность
                // данных» отправляет кладовщика искать поломку сервера вместо
                // того, чтобы посмотреть на полку.
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("свободно 1")));

        assertThat(qtyAt(partId, fromWarehouse))
                .as("остаток поехал в минус: склад после этого не сходится ни с чем")
                .isEqualByComparingTo("1");
        assertThat(qtyAt(partId, toWarehouse)).isEqualByComparingTo("0");
    }

    /**
     * Перевозит и кладовщик: деталь у него в руках, а перестановка между
     * складами — работа, а не расход. Списывает при этом только тот, кто
     * отвечает за деньги.
     */
    @Test
    @DisplayName("Кладовщик перевозит товар")
    void storekeeperMovesStock() throws Exception {
        Long partId = partWithStock("Стартер для кладовщика", 2);

        mvc.perform(post("/api/stock/moves").with(csrf()).session(login("kladovshchik"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"fromWarehouseId":%d,"toWarehouseId":%d,
                                 "items":[{"partId":%d,"quantity":1}]}"""
                                .formatted(fromWarehouse, toWarehouse, partId)))
                .andExpect(status().isCreated());

        assertThat(qtyAt(partId, toWarehouse)).isEqualByComparingTo("1");
    }

    @Test
    @DisplayName("Перемещение на тот же склад отвергается")
    void movingToTheSameWarehouseIsRejected() throws Exception {
        Long partId = partWithStock("Капот для переезда", 1);

        // Документ без переезда — это документ, который ничего не значит,
        // а в журнале останется навсегда.
        mvc.perform(post("/api/stock/moves").with(csrf()).session(login("vladelec"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"fromWarehouseId":%d,"toWarehouseId":%d,
                                 "items":[{"partId":%d,"quantity":1}]}"""
                                .formatted(fromWarehouse, fromWarehouse, partId)))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("Продавец товар не перевозит")
    void sellerCannotMove() throws Exception {
        Long partId = partWithStock("Дверь для переезда", 1);

        mvc.perform(post("/api/stock/moves").with(csrf()).session(login("prodavets"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"fromWarehouseId":%d,"toWarehouseId":%d,
                                 "items":[{"partId":%d,"quantity":1}]}"""
                                .formatted(fromWarehouse, toWarehouse, partId)))
                .andExpect(status().isForbidden());

        assertThat(qtyAt(partId, toWarehouse)).isEqualByComparingTo("0");
    }

    /**
     * Пачка со ста двумя вещами удобна для отчёта, но невозможна в тесте —
     * достаточно двух: одна отложена покупателю, другая свободна.
     * Обещанная не должна тянуть за собой всю пачку в 409, как раньше.
     */
    @Test
    @DisplayName("Перевозка пачкой: отложенная позиция не едет, остальные — одним документом")
    void bulkMoveSkipsReservedItemAndMovesTheRest() throws Exception {
        Long free = partWithStock("Фара свободная", 3);
        Long reserved = partWithStock("Фара отложенная", 2);
        inTenant(() -> {
            reservations.reserve(reserved, fromWarehouse, new BigDecimal("2"));
            return null;
        });
        String reservedCode = inTenant(() -> jdbc.queryForObject(
                "SELECT public_code FROM part WHERE id = ?", String.class, reserved));

        mvc.perform(post("/api/stock/moves").with(csrf()).session(login("vladelec"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"fromWarehouseId":%d,"toWarehouseId":%d,"note":"партия",
                                 "items":[{"partId":%d,"quantity":3},{"partId":%d,"quantity":2}]}"""
                                .formatted(fromWarehouse, toWarehouse, free, reserved)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.items").value(1))
                .andExpect(jsonPath("$.notMoved.length()").value(1))
                .andExpect(jsonPath("$.notMoved[0].partId").value(reserved))
                .andExpect(jsonPath("$.notMoved[0].publicCode").value(reservedCode));

        assertThat(qtyAt(free, toWarehouse)).isEqualByComparingTo("3");
        assertThat(qtyAt(free, fromWarehouse)).isEqualByComparingTo("0");
        // Отложенная осталась на месте — ни граммом меньше, ни граммом больше.
        assertThat(qtyAt(reserved, fromWarehouse)).isEqualByComparingTo("2");
        assertThat(qtyAt(reserved, toWarehouse)).isEqualByComparingTo("0");
    }

    /** Журнал: документы, свежие сверху, с именами склада и автора, а не номерами. */
    @Test
    @DisplayName("Журнал перевозок отдаёт документ с именами и примечанием")
    void journalListsMoveDocuments() throws Exception {
        Long partId = partWithStock("Стойка для журнала", 4);

        mvc.perform(post("/api/stock/moves").with(csrf()).session(login("vladelec"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"fromWarehouseId":%d,"toWarehouseId":%d,"note":"пробный завоз",
                                 "items":[{"partId":%d,"quantity":4}]}"""
                                .formatted(fromWarehouse, toWarehouse, partId)))
                .andExpect(status().isCreated());

        mvc.perform(get("/api/stock/moves").session(login("kladovshchik")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].fromWarehouse").value("Ткацкая"))
                .andExpect(jsonPath("$[0].toWarehouse").value("Ангар"))
                .andExpect(jsonPath("$[0].lines").value(1))
                .andExpect(jsonPath("$[0].note").value("пробный завоз"))
                .andExpect(jsonPath("$[0].author").value(org.hamcrest.Matchers.startsWith("Владелец (")));

        // Продавец перевозку не видит вовсе — та же роль, что и на POST.
        mvc.perform(get("/api/stock/moves").session(login("prodavets")))
                .andExpect(status().isForbidden());
    }

    /**
     * Состав документа называет позицию номером, а не только публичным кодом.
     *
     * <p><b>Как это выглядело для человека</b> (задача 0168). Состав перевозки
     * открывают, чтобы назвать увезённое другому человеку — «позиция 347 уехала
     * на Ангар», — а в строке стоял только публичный код: шесть случайных байт,
     * которые по телефону не диктуют. Номер для разговора и заведён (0060).
     *
     * <p>Сверяется с самой колонкой {@code part.number}, а не с записанным
     * числом, и номер в фикстуре сдвинут относительно {@code id}: в свежей
     * схеме обе последовательности начинаются с единицы, и подмена
     * {@code p.number} на {@code p.id} прошла бы зелёной.
     */
    @Test
    @DisplayName("Состав документа: номер позиции, публичный код, наименование и количество")
    void journalLinesReturnComposition() throws Exception {
        // Сдвиг нумерации: без него id и номер у свежей позиции совпадают,
        // и проверка зеленела бы на `p.id AS number`.
        inTenant(() -> jdbc.queryForObject("SELECT nextval('part_number_seq')", Long.class));

        Long partId = partWithStock("Радиатор для состава", 2);
        String publicCode = inTenant(() -> jdbc.queryForObject(
                "SELECT public_code FROM part WHERE id = ?", String.class, partId));
        long number = inTenant(() -> jdbc.queryForObject(
                "SELECT number FROM part WHERE id = ?", Long.class, partId));

        assertThat(number)
                .as("номер позиции совпал с её id — проверка перестала ловить подмену")
                .isNotEqualTo(partId);

        String body = mvc.perform(post("/api/stock/moves").with(csrf()).session(login("vladelec"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"fromWarehouseId":%d,"toWarehouseId":%d,
                                 "items":[{"partId":%d,"quantity":2}]}"""
                                .formatted(fromWarehouse, toWarehouse, partId)))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        Number documentId = com.jayway.jsonpath.JsonPath.read(body, "$.id");

        mvc.perform(get("/api/stock/moves/" + documentId + "/lines").session(login("vladelec")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].partId").value(partId))
                .andExpect(jsonPath("$[0].number").value(number))
                .andExpect(jsonPath("$[0].publicCode").value(publicCode))
                .andExpect(jsonPath("$[0].title").value("Радиатор для состава"))
                .andExpect(jsonPath("$[0].qty").value(2));
    }

    private Long partWithStock(String title, int qty) {
        return inTenant(() -> {
            Long partId = jdbc.queryForObject("""
                    INSERT INTO part (category_id, title, price) VALUES (1, ?, 5000)
                    RETURNING id""", Long.class, title);
            ledger.record(StockMovement.intake(partId, java.math.BigDecimal.valueOf(qty), fromWarehouse, null));
            return partId;
        });
    }

    private BigDecimal qtyAt(Long partId, Long warehouseId) {
        return inTenant(() -> jdbc.queryForObject("""
                SELECT COALESCE(sum(qty), 0) FROM part_stock
                 WHERE part_id = ? AND warehouse_id = ?""",
                BigDecimal.class, partId, warehouseId));
    }

    private BigDecimal totalQty(Long partId) {
        return inTenant(() -> jdbc.queryForObject(
                "SELECT qty_on_hand FROM part WHERE id = ?", BigDecimal.class, partId));
    }

    private Long member(String login, String displayName, String role) {
        var found = jdbc.queryForList(
                "SELECT id FROM tenant_member WHERE login = ?", Long.class, login);
        if (!found.isEmpty()) {
            return found.get(0);
        }
        return jdbc.queryForObject("""
                INSERT INTO tenant_member (display_name, role, login, password_hash)
                VALUES (?, ?, ?, ?) RETURNING id""",
                Long.class, displayName, role, login, passwordEncoder.encode("пароль"));
    }

    private MockHttpSession login(String login) throws Exception {
        var result = mvc.perform(post("/api/auth/login").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"company":"moveco","login":"%s","password":"пароль"}"""
                                .formatted(login)))
                .andExpect(status().isOk())
                .andReturn();
        return (MockHttpSession) result.getRequest().getSession(false);
    }

    private <T> T inTenant(Supplier<T> body) {
        TenantContext.set(TENANT);
        try {
            return transactionTemplate.execute(status -> body.get());
        } finally {
            TenantContext.clear();
        }
    }

    @Test
    void shortageNamesThePartAndWarehouse() throws Exception {
        long part = partWithStock("Дверь задняя", 1);
        jdbc.update("UPDATE public.feature_flag SET mode='PILOT' WHERE feature_key='staged_moves'");
        jdbc.update("INSERT INTO public.feature_flag_pilot(feature_key,tenant_id) VALUES ('staged_moves',141)");
        try {
            String body = mvc.perform(post("/api/stock/transfers").session(login("kladovshchik")).with(csrf())
                    .contentType(MediaType.APPLICATION_JSON).content("""
                    {"requestId":"%s","fromWarehouseId":%d,"toWarehouseId":%d,
                     "requests":[],"items":[{"partId":%d,"quantity":2}]}
                    """.formatted(java.util.UUID.randomUUID(), fromWarehouse, toWarehouse, part)))
                    .andExpect(status().isConflict()).andReturn().getResponse()
                    .getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
            assertThat(body).contains("Дверь задняя", "Ткацкая", "свободно 1", "требуется 2");
            inTenant(() -> jdbc.update("UPDATE part SET is_archived=true WHERE id=?", part));
            String archived = mvc.perform(post("/api/stock/transfers").session(login("kladovshchik")).with(csrf())
                    .contentType(MediaType.APPLICATION_JSON).content("""
                    {"requestId":"%s","fromWarehouseId":%d,"toWarehouseId":%d,
                     "requests":[],"items":[{"partId":%d,"quantity":1}]}
                    """.formatted(java.util.UUID.randomUUID(), fromWarehouse, toWarehouse, part)))
                    .andExpect(status().isConflict()).andReturn().getResponse()
                    .getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
            assertThat(archived).contains("Дверь задняя", "Ткацкая", "в архиве");
        } finally {
            jdbc.update("DELETE FROM public.feature_flag_pilot WHERE feature_key='staged_moves' AND tenant_id=141");
            jdbc.update("UPDATE public.feature_flag SET mode='DISABLED' WHERE feature_key='staged_moves'");
        }
    }

    @Test
    void staged() throws Exception {
        var owner = login("vladelec");
        var seller = login("prodavets");
        long part = partWithStock("Фара в пути", 2);
        String deal = "/api/deals/" + postId("/api/deals", owner,
                """
                {"items":[{"partId":%d,"warehouseId":%d,"quantity":1}]}
                """.formatted(part, fromWarehouse));
        String base = "/api/stock/transfers";
        mvc.perform(get(base + "/queue").session(owner)).andExpect(status().isForbidden());
        jdbc.update("UPDATE public.feature_flag SET mode='PILOT' WHERE feature_key='staged_moves'");
        jdbc.update("INSERT INTO public.feature_flag_pilot(feature_key,tenant_id) VALUES ('staged_moves',141)");
        try {
            mvc.perform(post(deal + "/pickup").session(seller).with(csrf())
                    .contentType(MediaType.APPLICATION_JSON).content("{\"warehouseId\":" + toWarehouse + "}"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.warehouseId").value(toWarehouse));
            assertThat(inTenant(() -> jdbc.queryForObject("""
                    SELECT count(*) FROM audit_log WHERE table_name='deal' AND new_value->>'pickup'='Ангар'
                      AND record_id=? AND changed_by IS NOT NULL
                    """, Integer.class, Long.valueOf(deal.substring(deal.lastIndexOf('/') + 1))))).isEqualTo(1);
            for (int i = 0; i < 2; i++) {
                mvc.perform(post(deal + "/moves").session(seller).with(csrf()))
                        .andExpect(status().isOk());
            }
            mvc.perform(post(deal + "/issue").session(owner).with(csrf())).andExpect(status().isConflict());
            mvc.perform(get(base + "/queue").session(seller)).andExpect(status().isForbidden());
            String queue = mvc.perform(get(base + "/queue").session(owner)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.length()").value(1))
                    .andExpect(jsonPath("$[0].dealNumber").isNumber())
                    .andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
            Number request = com.jayway.jsonpath.JsonPath.read(queue, "$[0].id");
            String body = """
                {"requestId":"%s","fromWarehouseId":%d,"toWarehouseId":%d,
                 "requests":[%d],"items":[{"partId":%d,"quantity":1}]}
                """.formatted(java.util.UUID.randomUUID(), fromWarehouse, toWarehouse, request, part);
            long id = postId(base, owner, body);
            assertThat(postId(base, owner, body)).isEqualTo(id);
            String doc = base + "/" + id;
            mvc.perform(post(doc + "/send").session(owner).with(csrf())).andExpect(status().isConflict());
            mvc.perform(post(doc + "/ready").session(owner).with(csrf())).andExpect(status().isOk());
            assertThat(totalQty(part)).isEqualByComparingTo("2");
            for (int i = 0; i < 2; i++) {
                mvc.perform(post(doc + "/send").session(owner).with(csrf())).andExpect(status().isOk());
            }
            mvc.perform(put("/api/parts/" + part + "/archive").session(owner).with(csrf())
                    .contentType(MediaType.APPLICATION_JSON).content("{\"archived\":true}"))
                    .andExpect(status().isConflict());
            mvc.perform(post(doc + "/cancel").session(owner).with(csrf())).andExpect(status().isConflict());
            assertThat(totalQty(part)).isZero();
            assertThat(qtyAt(part, toWarehouse)).isZero();
            assertThat(inTenant(() -> jdbc.queryForObject(
                    "SELECT qty_in_transit FROM part_stock WHERE part_id=? AND warehouse_id=?",
                    BigDecimal.class, part, toWarehouse))).isEqualByComparingTo("2");
            mvc.perform(post(deal + "/issue").session(owner).with(csrf())).andExpect(status().isConflict());
            for (int i = 0; i < 2; i++) {
                mvc.perform(post(doc + "/receive").session(owner).with(csrf())).andExpect(status().isOk());
            }
            assertThat(qtyAt(part, toWarehouse)).isEqualByComparingTo("2");
            assertThat(inTenant(() -> jdbc.queryForObject("""
                    SELECT count(*) FROM audit_log WHERE table_name='part' AND new_value->>'movement' IS NOT NULL
                      AND record_id=? AND changed_by IS NOT NULL
                    """, Integer.class, part))).isEqualTo(4);
            assertThat(inTenant(() -> jdbc.queryForObject(
                    "SELECT qty_reserved FROM part_stock WHERE part_id=? AND warehouse_id=?",
                    BigDecimal.class, part, toWarehouse))).isEqualByComparingTo("1");
            mvc.perform(post(deal + "/issue").session(owner).with(csrf())).andExpect(status().isOk());
            assertThat(qtyAt(part, toWarehouse)).isEqualByComparingTo("1");
        } finally {
            jdbc.update("DELETE FROM public.feature_flag_pilot WHERE feature_key='staged_moves' AND tenant_id=141");
            jdbc.update("UPDATE public.feature_flag SET mode='DISABLED' WHERE feature_key='staged_moves'");
        }
    }

    @Test
    @DisplayName("Склад сделки из настройки, гонка за заявку и отмена до отправки сохраняют резерв")
    void cancelStaged() throws Exception {
        var owner = login("vladelec");
        var store = login("kladovshchik");
        long part = partWithStock("Зеркало", 1);
        String base = "/api/stock/transfers";
        jdbc.update("UPDATE public.feature_flag SET mode='PILOT' WHERE feature_key='staged_moves'");
        jdbc.update("INSERT INTO public.feature_flag_pilot(feature_key,tenant_id) VALUES ('staged_moves',141)");
        try {
            String deal = "/api/deals/" + postId("/api/deals", owner, """
                    {"pickupWarehouseId":%d,"items":[{"partId":%d,"warehouseId":%d,"quantity":1}]}
                    """.formatted(toWarehouse, part, fromWarehouse));
            mvc.perform(get("/api/deals/registry?products=true").session(owner)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.items[0].pickupName").value("Ангар"))
                    .andExpect(jsonPath("$.products[0].status").value("RESERVED"))
                    .andExpect(jsonPath("$.products[0].number").isNumber());
            mvc.perform(post(deal + "/issue").session(owner).with(csrf())).andExpect(status().isConflict());
            mvc.perform(post(deal + "/moves").session(owner).with(csrf())).andExpect(status().isOk());
            String queue = mvc.perform(get(base + "/queue").session(store)).andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
            Number request = com.jayway.jsonpath.JsonPath.read(queue, "$[0].id");
            var gate = new java.util.concurrent.CyclicBarrier(2);
            java.util.concurrent.Callable<Integer> create = () -> {
                String body = """
                    {"requestId":"%s","fromWarehouseId":%d,"toWarehouseId":%d,"requests":[%d],"items":[]}
                    """.formatted(java.util.UUID.randomUUID(), fromWarehouse, toWarehouse, request);
                gate.await(10, java.util.concurrent.TimeUnit.SECONDS);
                return mvc.perform(post(base).session(store).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(body)).andReturn().getResponse().getStatus();
            };
            try (var pool = java.util.concurrent.Executors.newFixedThreadPool(2)) {
                var one = pool.submit(create);
                var two = pool.submit(create);
                assertThat(java.util.List.of(one.get(), two.get())).containsExactlyInAnyOrder(200,409);
            }
            String docs = mvc.perform(get(base).session(owner)).andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
            Number id = com.jayway.jsonpath.JsonPath.read(docs,"$[0].id");
            String doc = base + "/" + id;
            mvc.perform(post(deal + "/moves/cancel").session(owner).with(csrf())).andExpect(status().isConflict());
            mvc.perform(post(doc + "/ready").session(store).with(csrf())).andExpect(status().isOk());
            mvc.perform(post(doc + "/cancel").session(store).with(csrf())).andExpect(status().isOk());
            mvc.perform(get(doc).session(store)).andExpect(jsonPath("$.requests[0].id").value(request));
            mvc.perform(get(base + "/queue").session(store)).andExpect(jsonPath("$.length()").value(1))
                    .andExpect(jsonPath("$[0].partId").value(part));
            mvc.perform(post(deal + "/moves/cancel").session(owner).with(csrf())).andExpect(status().isOk());
            mvc.perform(get(base + "/queue").session(store)).andExpect(jsonPath("$.length()").value(0));
            assertThat(qtyAt(part, fromWarehouse)).isEqualByComparingTo("1");
            assertThat(inTenant(() -> reservations.availableQuantity(part, fromWarehouse))).isZero();
            mvc.perform(post(deal + "/cancel").session(owner).with(csrf())).andExpect(status().isOk());
            assertThat(inTenant(() -> reservations.availableQuantity(part, fromWarehouse))).isEqualByComparingTo("1");
        } finally {
            jdbc.update("DELETE FROM public.feature_flag_pilot WHERE feature_key='staged_moves' AND tenant_id=141");
            jdbc.update("UPDATE public.feature_flag SET mode='DISABLED' WHERE feature_key='staged_moves'");
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    @DisplayName("Истечение предзаказа до отправки и в пути не перемещает товар и не возрождает резерв")
    void expires(boolean sent) throws Exception {
        var owner = login("vladelec");
        long part = partWithStock("Зеркало по предзаказу", 1);
        String base = "/api/stock/transfers";
        jdbc.update("UPDATE public.feature_flag SET mode='PILOT' WHERE feature_key='staged_moves'");
        jdbc.update("INSERT INTO public.feature_flag_pilot(feature_key,tenant_id) VALUES ('staged_moves',141)");
        try {
            long deal = postId("/api/deals", owner, """
                    {"pickupWarehouseId":%d,"items":[{"partId":%d,"warehouseId":%d,"quantity":1}]}
                    """.formatted(toWarehouse, part, fromWarehouse));
            // После прихода поставки строка уже RESERVED, но 0260 помнит её происхождение.
            inTenant(() -> jdbc.update("UPDATE deal_item SET from_preorder=true WHERE deal_id=?", deal));
            mvc.perform(post("/api/deals/" + deal + "/moves").session(owner).with(csrf()))
                    .andExpect(status().isOk());
            long request = inTenant(() -> jdbc.queryForObject(
                    "SELECT id FROM move_request WHERE part_id=? AND closed_at IS NULL", Long.class, part));
            String doc = base + "/" + postId(base, owner, """
                    {"requestId":"%s","fromWarehouseId":%d,"toWarehouseId":%d,"requests":[%d],"items":[]}
                    """.formatted(java.util.UUID.randomUUID(), fromWarehouse, toWarehouse, request));
            mvc.perform(post(doc + "/ready").session(owner).with(csrf())).andExpect(status().isOk());
            if (sent) mvc.perform(post(doc + "/send").session(owner).with(csrf())).andExpect(status().isOk());
            inTenant(() -> jdbc.update("UPDATE deal SET reserved_until=now()-interval '1 hour' WHERE id=?", deal));
            assertThat(inTenant(() -> expiry.sweepCurrentTenant(java.time.Instant.now()))).isEqualTo(1);
            if (sent) {
                assertThat(totalQty(part)).isZero();
                mvc.perform(post(doc + "/receive").session(owner).with(csrf())).andExpect(status().isOk());
                assertThat(inTenant(() -> reservations.availableQuantity(part, toWarehouse))).isEqualByComparingTo("1");
            } else {
                mvc.perform(post(doc + "/send").session(owner).with(csrf())).andExpect(status().isConflict());
                mvc.perform(post(doc + "/cancel").session(owner).with(csrf())).andExpect(status().isOk());
                assertThat(inTenant(() -> reservations.availableQuantity(part, fromWarehouse))).isEqualByComparingTo("1");
            }
        } finally {
            jdbc.update("DELETE FROM public.feature_flag_pilot WHERE feature_key='staged_moves' AND tenant_id=141");
            jdbc.update("UPDATE public.feature_flag SET mode='DISABLED' WHERE feature_key='staged_moves'");
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    @DisplayName("При разделении резерва сохраняются склад выдачи и исходный номер сделки в документе")
    void splitAfterMove(boolean received) throws Exception {
        var owner = login("vladelec");
        long part = partWithStock("Руль для перемещения", 1);
        long stays = partWithStock("Руль остаётся", 1);
        String base = "/api/stock/transfers";
        jdbc.update("UPDATE public.feature_flag SET mode='PILOT' WHERE feature_key='staged_moves'");
        jdbc.update("INSERT INTO public.feature_flag_pilot(feature_key,tenant_id) VALUES ('staged_moves',141)");
        try {
            long deal = postId("/api/deals", owner, """
                    {"pickupWarehouseId":%d,"items":[{"partId":%d,"warehouseId":%d,"quantity":1},
                        {"partId":%d,"warehouseId":%d,"quantity":1}]}
                    """.formatted(toWarehouse, part, fromWarehouse, stays, fromWarehouse));
            mvc.perform(post("/api/deals/" + deal + "/moves").session(owner).with(csrf()))
                    .andExpect(status().isOk());
            long request = inTenant(() -> jdbc.queryForObject(
                    "SELECT id FROM move_request WHERE part_id=? AND closed_at IS NULL", Long.class, part));
            long item = inTenant(() -> jdbc.queryForObject(
                    "SELECT deal_item_id FROM move_request WHERE id=?", Long.class, request));
            long number = inTenant(() -> jdbc.queryForObject(
                    "SELECT number FROM deal WHERE id=?", Long.class, deal));
            String doc = base + "/" + postId(base, owner, """
                    {"requestId":"%s","fromWarehouseId":%d,"toWarehouseId":%d,"requests":[%d],"items":[]}
                    """.formatted(java.util.UUID.randomUUID(), fromWarehouse, toWarehouse, request));
            if (received) {
                for (String action : java.util.List.of("ready", "send", "receive")) {
                    mvc.perform(post(doc + "/" + action).session(owner).with(csrf())).andExpect(status().isOk());
                }
            } else {
                mvc.perform(post(doc + "/cancel").session(owner).with(csrf())).andExpect(status().isOk());
            }
            mvc.perform(post("/api/deals/" + deal + "/moves/cancel").session(owner).with(csrf()))
                    .andExpect(status().isOk());
            long next = postId("/api/deals/" + deal + "/transfer", owner,
                    "{\"itemIds\":[" + item + "]}");
            if (received) {
                mvc.perform(get(doc).session(owner)).andExpect(jsonPath("$.requests[0].dealNumber").value(number));
                mvc.perform(post("/api/deals/" + next + "/issue").session(owner).with(csrf()))
                        .andExpect(status().isOk());
            } else {
                mvc.perform(post("/api/deals/" + next + "/issue").session(owner).with(csrf()))
                        .andExpect(status().isConflict());
                mvc.perform(get(doc).session(owner)).andExpect(jsonPath("$.requests[0].dealNumber").value(number));
            }
            String file = mvc.perform(get(doc + "/export?wheels=false").session(owner))
                    .andExpect(status().isOk()).andReturn().getResponse()
                    .getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
            assertThat(file).contains(";\"" + number + "\";\"1\"");
            mvc.perform(get("/api/deals/" + next).session(owner))
                    .andExpect(jsonPath("$.warehouseId").value(toWarehouse));
        } finally {
            jdbc.update("DELETE FROM public.feature_flag_pilot WHERE feature_key='staged_moves' AND tenant_id=141");
            jdbc.update("UPDATE public.feature_flag SET mode='DISABLED' WHERE feature_key='staged_moves'");
        }
    }

    private long postId(String path, MockHttpSession user, String body) throws Exception {
        var result = mvc.perform(post(path).session(user).with(csrf())
                .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().is2xxSuccessful()).andReturn().getResponse();
        Number id = com.jayway.jsonpath.JsonPath.read(result.getContentAsString(java.nio.charset.StandardCharsets.UTF_8), "$.id");
        return id.longValue();
    }
}
