package ru.partsflow.intake;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import org.springframework.test.web.servlet.MvcResult;
import ru.partsflow.support.PostgresTestBase;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = "spring.jpa.hibernate.ddl-auto=none")
@AutoConfigureMockMvc
class ExistingIncomeItemTest extends PostgresTestBase {
    private static final String TENANT = "t_000361";
    @Autowired private MockMvc mvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;
    @Autowired private PasswordEncoder passwords;
    private MockHttpSession owner;
    private long warehouse;
    private long part;

    @BeforeAll
    static void migrate() {
        provisionTenants(TENANT);
    }

    @BeforeEach
    void fixtures() throws Exception {
        jdbc.update("DELETE FROM public.tenant_registry WHERE tenant_id = 361");
        jdbc.update("INSERT INTO public.tenant_registry (tenant_id, schema_name, company_name, code) "
                + "VALUES (361, ?, 'Повторная закупка', 'income361')", TENANT);
        for (String role : new String[]{"OWNER", "SELLER"}) {
            jdbc.update("INSERT INTO " + TENANT + ".tenant_member (login, display_name, role, password_hash) "
                    + "VALUES (?, ?, ?, ?) ON CONFLICT DO NOTHING",
                    role, role, role, passwords.encode("пароль"));
        }
        long branch = jdbc.queryForObject("INSERT INTO " + TENANT + ".branch (name) VALUES ('Филиал') RETURNING id", Long.class);
        warehouse = jdbc.queryForObject("INSERT INTO " + TENANT + ".warehouse (branch_id, name) VALUES (?, 'Склад А') RETURNING id", Long.class, branch);
        owner = login("OWNER");
        JsonNode receipt = send("/api/intake/receipts", """
                {"warehouseId":%d,"requestId":"%s","items":[{"rawName":"поддон двигателя",
                "quantity":4,"price":6000,"costPrice":900,"condition":"NEW","oemNumber":"12345-67001"}]}"""
                .formatted(warehouse, UUID.randomUUID()), owner, 201);
        part = receipt.path("parts").get(0).path("id").asLong();
    }

    @Test
    void existingCardGetsAnotherBatchAndUnpostRestoresItsStock() throws Exception {
        jdbc.update("INSERT INTO " + TENANT + ".part_photo (part_id, s3_key, status, sort_order) "
                + "VALUES (?, '" + TENANT + "/parts/photo0361.jpg', 'PROCESSED', 0)", part);
        var photosBefore = jdbc.queryForList("SELECT id, s3_key, status, sort_order FROM " + TENANT + ".part_photo WHERE part_id = ?", part);
        long countBefore = jdbc.queryForObject("SELECT count(*) FROM " + TENANT + ".part", Long.class);
        var before = jdbc.queryForMap("SELECT number, public_code, title, price, cost_price FROM " + TENANT + ".part WHERE id = ?", part);
        long doc = draft();
        JsonNode added = send("/api/intake/incomes/" + doc + "/items", item(part, "2", "1750", "100"), owner, 201);
        assertThat(added.path("amount").decimalValue()).isEqualByComparingTo("3500");
        assertThat(added.path("overhead").decimalValue()).isEqualByComparingTo("100");
        assertThat(added.path("lines").get(0).path("cost").decimalValue()).isEqualByComparingTo("1750");
        assertThat(qty()).isEqualByComparingTo("4");
        send("/api/intake/incomes/" + doc + "/post", "{}", owner, 200);
        assertThat(qty()).isEqualByComparingTo("6");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM " + TENANT + ".part", Long.class)).isEqualTo(countBefore);
        assertThat(jdbc.queryForMap("SELECT number, public_code, title, price, cost_price FROM " + TENANT + ".part WHERE id = ?", part)).isEqualTo(before);
        assertThat(jdbc.queryForList("SELECT id, s3_key, status, sort_order FROM " + TENANT + ".part_photo WHERE part_id = ?", part)).isEqualTo(photosBefore);
        JsonNode history = read("/api/parts/" + part + "/history", owner);
        assertThat(history.path("movements").findValues("price").stream().filter(n -> !n.isNull()).map(JsonNode::decimalValue))
                .anySatisfy(price -> assertThat(price).isEqualByComparingTo("1750"));
        send("/api/intake/incomes/" + doc + "/unpost", "{}", owner, 200);
        assertThat(qty()).isEqualByComparingTo("4");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM " + TENANT + ".v_stock_discrepancy", Integer.class)).isZero();
    }

    @Test
    void secondDocumentKeepsItsOwnPriceAndDefaultsAreZero() throws Exception {
        long first = draft();
        send("/api/intake/incomes/" + first + "/items", item(part, "2", "1750", "100"), owner, 201);
        send("/api/intake/incomes/" + first + "/post", "{}", owner, 200);
        long second = draft();
        JsonNode added = send("/api/intake/incomes/" + second + "/items", "{\"partId\":" + part + "}", owner, 201);
        assertThat(added.path("amount").decimalValue()).isZero();
        assertThat(added.path("overhead").decimalValue()).isZero();
        assertThat(added.path("lines").get(0).path("qty").decimalValue()).isEqualByComparingTo("1");
        send("/api/intake/incomes/" + second + "/post", "{}", owner, 200);
        assertThat(read("/api/intake/incomes/" + first, owner).path("lines").get(0).path("cost").decimalValue()).isEqualByComparingTo("1750");
        JsonNode replay = send("/api/intake/incomes/" + first + "/items", item(part, "2", "1750", "100"), owner, 409);
        assertThat(replay.path("message").asText()).contains("выполнено");
    }

    @Test
    void moneyIsAbsentInEveryResponseWithoutTheRight() throws Exception {
        long doc = draft();
        send("/api/intake/incomes/" + doc + "/items", item(part, "2", "1750", "100"), owner, 201);
        MockHttpSession seller = login("SELLER");
        JsonNode hiddenDraft = send("/api/intake/incomes", "{\"warehouseId\":" + warehouse
                + ",\"requestId\":\"" + UUID.randomUUID() + "\"}", seller, 201);
        assertThat(hiddenDraft.path("amount").isNull()).isTrue();
        assertThat(hiddenDraft.path("overhead").isNull()).isTrue();
        JsonNode hiddenAdded = send("/api/intake/incomes/" + hiddenDraft.path("id").asLong() + "/items",
                item(part, "1", "10", "20"), seller, 201);
        assertThat(hiddenAdded.path("amount").isNull()).isTrue();
        assertThat(hiddenAdded.path("overhead").isNull()).isTrue();
        assertThat(hiddenAdded.path("lines").get(0).path("cost").isNull()).isTrue();
        assertThat(hiddenAdded.path("lines").get(0).path("overhead").isNull()).isTrue();
        for (String action : new String[]{"post", "unpost", "cancel"}) {
            JsonNode hidden = send("/api/intake/incomes/" + doc + "/" + action, "{}", seller, 200);
            assertThat(hidden.path("overhead").isNull()).isTrue();
            assertThat(hidden.path("amount").isNull()).isTrue();
            assertThat(hidden.path("lines").get(0).path("overhead").isNull()).isTrue();
            assertThat(hidden.path("lines").get(0).path("cost").isNull()).isTrue();
        }
        assertThat(read("/api/intake/incomes/" + doc, seller).path("overhead").isNull()).isTrue();
        read("/api/intake/incomes?tab=all", seller).path("rows").forEach(row -> assertThat(row.path("overhead").isNull()).isTrue());
        read("/api/parts/" + part + "/history", seller).path("movements").forEach(row -> assertThat(row.path("price").isNull()).isTrue());
    }

    @Test
    void repeatDoesNotDuplicateLineAndInvalidValuesAreRefusedByHttp() throws Exception {
        long doc = draft();
        send("/api/intake/incomes/" + doc + "/items", item(part, "2", "1750", "-1"), owner, 400);
        assertThat(read("/api/intake/incomes/" + doc, owner).path("lines")).isEmpty();
        send("/api/intake/incomes/" + doc + "/items", item(part, "2", "1750", "100"), owner, 201);
        JsonNode replay = send("/api/intake/incomes/" + doc + "/items", item(part, "2", "1750", "100"), owner, 201);
        assertThat(replay.path("lines")).hasSize(1);
        assertThat(replay.path("history").findValuesAsText("text").stream().filter(t -> t.startsWith("Добавлена"))).hasSize(1);
        long next = draft();
        send("/api/intake/incomes/" + next + "/items", item(part, "0", "1750", "100"), owner, 400);
        send("/api/intake/incomes/" + next + "/items", item(part, "1", "-1", "100"), owner, 400);
        send("/api/intake/incomes/" + next + "/items", item(Long.MAX_VALUE, "1", "0", "0"), owner, 400);
    }

    @Test
    void documentSumsQuantityTimesPriceAndOverheadOncePerLine() throws Exception {
        JsonNode another = send("/api/intake/receipts", """
                {"warehouseId":%d,"requestId":"%s","items":[{"rawName":"фара правая",
                "quantity":1,"price":100,"costPrice":10,"condition":"NEW"}]}"""
                .formatted(warehouse, UUID.randomUUID()), owner, 201);
        long otherPart = another.path("parts").get(0).path("id").asLong();
        long doc = draft();
        send("/api/intake/incomes/" + doc + "/items", item(part, "2", "1750", "100"), owner, 201);
        JsonNode added = send("/api/intake/incomes/" + doc + "/items",
                item(otherPart, "3", "25", "7.25"), owner, 201);
        assertThat(added.path("amount").decimalValue()).isEqualByComparingTo("3575");
        assertThat(added.path("overhead").decimalValue()).isEqualByComparingTo("107.25");
        JsonNode listed = java.util.stream.StreamSupport.stream(read("/api/intake/incomes?tab=drafts", owner)
                        .path("rows").spliterator(), false)
                .filter(row -> row.path("id").asLong() == doc).findFirst().orElseThrow();
        assertThat(listed.path("amount").decimalValue()).isEqualByComparingTo("3575");
        assertThat(listed.path("overhead").decimalValue()).isEqualByComparingTo("107.25");
        jdbc.update("UPDATE " + TENANT + ".part SET condition = 'USED' WHERE id = ?", otherPart);
        send("/api/intake/incomes/" + draft() + "/items", item(otherPart, "1", "0", "0"), owner, 400);
    }

    @Test
    void expectedOriginCannotBypassItsSupplyAndPreordersThroughTheNewPath() throws Exception {
        long supply = send("/api/intake/supplies", "{\"kind\":\"CONTAINER\",\"number\":\"Поставка "
                + UUID.randomUUID() + "\"}", owner, 201).path("id").asLong();
        JsonNode expected = send("/api/intake/supplies/" + supply + "/expected-parts", """
                {"rawName":"поддон ожидаемый","condition":"NEW","quantity":2,"price":100,"requestId":"%s"}"""
                .formatted(UUID.randomUUID()), owner, 201);
        long expectedId = expected.get(0).path("id").asLong();
        long customer = send("/api/customers", "{\"name\":\"Ждёт поддон\"}", owner, 201).path("id").asLong();
        long deal = send("/api/deals", """
                {"customerId":%d,"reservedUntil":"%s","items":[{"partId":%d,"warehouseId":%d,"quantity":1}]}"""
                .formatted(customer, java.time.Instant.now().plus(java.time.Duration.ofDays(30)),
                        expectedId, warehouse), owner, 201).path("id").asLong();
        assertThat(read("/api/deals/" + deal, owner).path("items").get(0).path("status").asText()).isEqualTo("PREORDER");
        long doc = draft();
        JsonNode refused = send("/api/intake/incomes/" + doc + "/items",
                item(expectedId, "2", "50", "0"), owner, 400);
        assertThat(refused.path("message").asText()).contains("по её поставке");
        assertThat(read("/api/intake/incomes/" + doc, owner).path("lines")).isEmpty();
        assertThat(jdbc.queryForObject("SELECT qty_on_hand FROM " + TENANT + ".part WHERE id = ?",
                java.math.BigDecimal.class, expectedId)).isZero();
        String receipt = """
                {"warehouseId":%d,"supplyId":%d,"requestId":"%s","items":[{"rawName":"принимаем ожидаемую","partId":%d,"quantity":2}]}"""
                .formatted(warehouse, supply, UUID.randomUUID(), expectedId);
        JsonNode accepted = send("/api/intake/receipts", receipt, owner, 201);
        assertThat(accepted.path("parts").get(0).path("id").asLong()).isEqualTo(expectedId);
        assertThat(read("/api/deals/" + deal, owner).path("items").get(0).path("status").asText()).isEqualTo("RESERVED");
        assertThat(jdbc.queryForObject("SELECT qty_reserved FROM " + TENANT + ".part_stock WHERE part_id = ?",
                java.math.BigDecimal.class, expectedId)).isEqualByComparingTo("1");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM " + TENANT + ".v_reservation_discrepancy", Integer.class)).isZero();
    }

    private long draft() throws Exception {
        return send("/api/intake/incomes", "{\"warehouseId\":" + warehouse + ",\"requestId\":\"" + UUID.randomUUID() + "\"}", owner, 201).path("id").asLong();
    }

    private static String item(long id, String qty, String cost, String overhead) {
        return "{\"partId\":%d,\"quantity\":%s,\"costPrice\":%s,\"overhead\":%s}".formatted(id, qty, cost, overhead);
    }

    private java.math.BigDecimal qty() {
        return jdbc.queryForObject("SELECT qty_on_hand FROM " + TENANT + ".part WHERE id = ?", java.math.BigDecimal.class, part);
    }

    private MockHttpSession login(String name) throws Exception {
        return (MockHttpSession) mvc.perform(post("/api/auth/login").with(csrf()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"company\":\"income361\",\"login\":\"" + name + "\",\"password\":\"пароль\"}"))
                .andExpect(status().isOk()).andReturn().getRequest().getSession(false);
    }

    private JsonNode read(String url, MockHttpSession session) throws Exception {
        return body(mvc.perform(get(url).session(session)).andExpect(status().isOk()).andReturn());
    }

    private JsonNode send(String url, String content, MockHttpSession session, int status) throws Exception {
        return body(mvc.perform(post(url).with(csrf()).session(session).contentType(MediaType.APPLICATION_JSON).content(content))
                .andExpect(status().is(status)).andReturn());
    }

    private JsonNode body(MvcResult result) throws Exception {
        return json.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }
}
