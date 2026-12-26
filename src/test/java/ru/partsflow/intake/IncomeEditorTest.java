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
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = "spring.jpa.hibernate.ddl-auto=none")
@AutoConfigureMockMvc
class IncomeEditorTest extends PostgresTestBase {
    private static final String TENANT = "t_009874";
    @Autowired private MockMvc mvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;
    @Autowired private PasswordEncoder passwords;
    private MockHttpSession first;
    private MockHttpSession second;
    private long doc;

    @BeforeAll
    static void migrate() {
        provisionTenants(TENANT);
    }

    @BeforeEach
    void fixture() throws Exception {
        jdbc.update("DELETE FROM public.tenant_registry WHERE tenant_id = 9874");
        jdbc.update("INSERT INTO public.tenant_registry (tenant_id, schema_name, company_name, code) "
                + "VALUES (9874, ?, 'Замок поступления', 'editor374')", TENANT);
        for (String login : new String[]{"first", "second"}) {
            jdbc.update("INSERT INTO " + TENANT + ".tenant_member (login, display_name, role, password_hash) "
                    + "VALUES (?, ?, 'OWNER', ?) ON CONFLICT DO NOTHING", login,
                    login.equals("first") ? "Сотрудник А" : "Сотрудник Б", passwords.encode("пароль"));
        }
        long branch = jdbc.queryForObject("INSERT INTO " + TENANT + ".branch (name) VALUES ('Филиал') RETURNING id", Long.class);
        long warehouse = jdbc.queryForObject("INSERT INTO " + TENANT + ".warehouse (branch_id, name) VALUES (?, 'Склад') RETURNING id", Long.class, branch);
        first = login("first");
        second = login("second");
        doc = send("/api/intake/incomes", "{\"warehouseId\":" + warehouse + ",\"requestId\":\"" + UUID.randomUUID() + "\"}", first, 201).path("id").asLong();
    }

    @Test
    void otherEditorCanReadButCannotAddPostOrCancelEvenWithoutAToken() throws Exception {
        JsonNode mine = pulse(first, "tab-a");
        assertThat(mine.path("editable").asBoolean()).isTrue();
        long number = jdbc.queryForObject("SELECT number FROM " + TENANT + ".tenant_member WHERE login = 'first'", Long.class);
        String signature = "Сотрудник А (first, ID " + number + ")";
        assertThat(mine.path("owner").asText()).isEqualTo(signature);
        JsonNode occupied = pulse(second, "tab-b");
        assertThat(occupied.path("editable").asBoolean()).isFalse();
        assertThat(occupied.path("owner").asText()).isEqualTo(signature);
        assertThat(occupied.path("device").asText()).isEqualTo("Chrome · Linux");
        assertThat(occupied.has("token")).isFalse();
        assertThat(occupied.toString()).doesNotContain("phone", "address", "memberId", "tab-a");
        JsonNode ownLine = send(path("/items?editorToken=tab-a"),
                item().replace("\"quantity\":1", "\"quantity\":1,\"condition\":\"NEW\""), first, 201);
        long part = ownLine.path("lines").get(0).path("partId").asLong();
        mvc.perform(get(path("")).session(second)).andExpect(status().isOk());
        for (String action : new String[]{"items", "post", "cancel", "unpost"}) {
            JsonNode refused = send(path("/" + action), action.equals("items") ? item() : "{}", second, 409);
            assertThat(refused.path("message").asText()).contains("Документ в работе у пользователя " + signature, "Редактирование недоступно");
        }
        send(path("/items?editorToken=tab-b"), "{\"partId\":" + part + ",\"quantity\":1}", second, 201);
        // Тот же сотрудник в другой вкладке тоже не обходит замок.
        send(path("/items?editorToken=wrong-tab"), item(), first, 409);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM " + TENANT + ".stock_document_line WHERE document_id = ?", Integer.class, doc)).isEqualTo(1);
    }

    @Test
    void releaseAndExpiryTransferTheLockAndOldTabCannotReleaseOrWrite() throws Exception {
        pulse(first, "tab-a");
        send(path("/editor/release"), "{\"token\":\"tab-a\"}", second, 204);
        assertThat(pulse(second, "tab-b").path("editable").asBoolean()).isFalse();
        send(path("/editor/release"), "{\"token\":\"tab-a\"}", first, 204);
        assertThat(pulse(second, "tab-b").path("editable").asBoolean()).isTrue();
        send(path("/editor/release"), "{\"token\":\"tab-a\"}", first, 204);
        send(path("/items?editorToken=tab-a"), item(), first, 409);
        send(path("/items?editorToken=tab-b"), item(), second, 201);
        // Пропавший пульс проверяем состоянием базы, без ожидания минуты и календарной даты.
        jdbc.update("UPDATE " + TENANT + ".stock_document SET editor_expires_at = clock_timestamp() - interval '1 second' WHERE id = ?", doc);
        assertThat(pulse(first, "tab-new").path("editable").asBoolean()).isTrue();
        send(path("/items?editorToken=tab-b"), item(), second, 409);
        send(path("/post?editorToken=tab-new"), "{}", first, 200);
        assertThat(pulse(second, "tab-b").path("editable").asBoolean()).isFalse();
    }

    @Test
    void successfulAddReplaysAfterLeaseTransferWithoutAnotherWrite() throws Exception {
        pulse(first, "tab-a");
        String request = item();
        JsonNode added = send(path("/items?editorToken=tab-a"), request, first, 201);
        send(path("/editor/release"), "{\"token\":\"tab-a\"}", first, 204);
        assertThat(pulse(second, "tab-b").path("editable").asBoolean()).isTrue();
        JsonNode replay = send(path("/items?editorToken=tab-a"), request, first, 201);
        assertThat(replay.path("lines")).isEqualTo(added.path("lines"));
        assertThat(replay.path("history")).isEqualTo(added.path("history"));
        assertThat(pulse(second, "tab-b").path("editable").asBoolean()).isTrue();
        send(path("/items?editorToken=tab-a"), item(), first, 409);
    }

    @Test
    void existingItemReplaysAfterTransferWithoutChangingMoneyOrLease() throws Exception {
        pulse(first, "tab-seed");
        JsonNode seed = send(path("/items?editorToken=tab-seed"),
                item().replace("\"quantity\":1", "\"quantity\":1,\"condition\":\"NEW\""), first, 201);
        long part = seed.path("lines").get(0).path("partId").asLong();
        long warehouse = jdbc.queryForObject("SELECT warehouse_id FROM " + TENANT + ".stock_document WHERE id = ?", Long.class, doc);
        doc = send("/api/intake/incomes", "{\"warehouseId\":" + warehouse + ",\"requestId\":\"" + UUID.randomUUID() + "\"}", first, 201).path("id").asLong();
        pulse(first, "tab-a");
        String request = "{\"partId\":" + part + ",\"quantity\":2,\"costPrice\":1750,\"overhead\":150,\"requestId\":\"" + UUID.randomUUID() + "\"}";
        JsonNode added = send(path("/items?editorToken=tab-a"), request, first, 201);
        send(path("/editor/release"), "{\"token\":\"tab-a\"}", first, 204);
        assertThat(pulse(second, "tab-b").path("editable").asBoolean()).isTrue();
        JsonNode replay = send(path("/items?editorToken=tab-a"), request, first, 201);
        assertThat(replay.path("lines")).isEqualTo(added.path("lines"));
        assertThat(replay.path("history")).isEqualTo(added.path("history"));
        JsonNode changedBody = send(path("/items?editorToken=tab-a"),
                request.replace("1750", "3000").replace("150", "900"), first, 201);
        assertThat(changedBody.path("lines")).isEqualTo(added.path("lines"));
        assertThat(changedBody.path("history")).isEqualTo(added.path("history"));
        assertThat(pulse(second, "tab-b").path("editable").asBoolean()).isTrue();
        // Карточка существует, но ещё не включена в документ: это новая запись.
        JsonNode another = send(path("/items?editorToken=tab-b"),
                item().replace("\"quantity\":1", "\"quantity\":1,\"condition\":\"NEW\""), second, 201);
        long otherPart = another.path("lines").get(1).path("partId").asLong();
        long previous = doc;
        doc = seed.path("id").asLong();
        send(path("/items?editorToken=tab-a"), "{\"partId\":" + otherPart + ",\"quantity\":1}", second, 409);
        doc = previous;
    }

    @Test
    void successfulUnpostReplaysWithoutTakingTheNextEditorsLease() throws Exception {
        pulse(first, "tab-a");
        send(path("/items?editorToken=tab-a"), item(), first, 201);
        send(path("/post?editorToken=tab-a"), "{}", first, 200);
        JsonNode unposted = send(path("/unpost?editorToken=tab-a"), "{}", first, 200);
        assertThat(pulse(second, "tab-b").path("editable").asBoolean()).isTrue();
        JsonNode replay = send(path("/unpost?editorToken=tab-a"), "{}", first, 200);
        assertThat(replay.path("lines")).isEqualTo(unposted.path("lines"));
        assertThat(replay.path("history")).isEqualTo(unposted.path("history"));
        assertThat(pulse(second, "tab-b").path("editable").asBoolean()).isTrue();
        send(path("/post?editorToken=tab-a"), "{}", first, 409);
        send(path("/items?editorToken=tab-b"), item(), second, 201);
        send(path("/unpost?editorToken=tab-a"), "{}", first, 409);
    }

    @Test
    void simultaneousOpenHasExactlyOneEditor() throws Exception {
        var barrier = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var a = pool.submit(() -> { barrier.await(); return pulse(first, "tab-a"); });
            var b = pool.submit(() -> { barrier.await(); return pulse(second, "tab-b"); });
            assertThat(java.util.List.of(a.get().path("editable").asBoolean(), b.get().path("editable").asBoolean()))
                    .containsExactlyInAnyOrder(true, false);
        }
    }

    private String item() {
        return "{\"rawName\":\"фара левая\",\"quantity\":1,\"requestId\":\"" + UUID.randomUUID() + "\"}";
    }

    private String path(String tail) {
        return "/api/intake/incomes/" + doc + tail;
    }

    private JsonNode pulse(MockHttpSession who, String token) throws Exception {
        return send(path("/editor"), "{\"token\":\"" + token + "\",\"device\":\"Chrome · Linux\"}", who, 200);
    }

    private MockHttpSession login(String name) throws Exception {
        return (MockHttpSession) mvc.perform(post("/api/auth/login").with(csrf()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"company\":\"editor374\",\"login\":\"" + name + "\",\"password\":\"пароль\"}"))
                .andExpect(status().isOk()).andReturn().getRequest().getSession(false);
    }

    private JsonNode send(String url, String content, MockHttpSession who, int expected) throws Exception {
        MvcResult result = mvc.perform(post(url).with(csrf()).session(who).contentType(MediaType.APPLICATION_JSON).content(content))
                .andExpect(status().is(expected)).andReturn();
        String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        return body.isEmpty() ? json.nullNode() : json.readTree(body);
    }
}
