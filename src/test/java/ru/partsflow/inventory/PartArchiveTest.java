package ru.partsflow.inventory;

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
import ru.partsflow.support.PostgresTestBase;
import ru.partsflow.platform.security.Permission;

import java.sql.Timestamp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = "spring.jpa.hibernate.ddl-auto=none")
@AutoConfigureMockMvc
class PartArchiveTest extends PostgresTestBase {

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

    private long owner;
    private long partId;

    @BeforeAll
    static void migrate() {
        provisionTenants(TENANT);
    }

    @BeforeEach
    void fixtures() {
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
