package ru.partsflow.platform.features;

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
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import ru.partsflow.inventory.StockLedger;
import ru.partsflow.inventory.StockMovement;
import ru.partsflow.platform.admin.ServiceAdminPrincipal;
import ru.partsflow.platform.security.TenantPrincipal;
import ru.partsflow.platform.tenant.TenantContext;
import ru.partsflow.sales.SalesService;
import ru.partsflow.support.PostgresTestBase;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = "spring.jpa.hibernate.ddl-auto=none")
@AutoConfigureMockMvc
class FeatureFlagsTest extends PostgresTestBase {
    private static final String TENANT = "t_004101";
    private static final String OTHER = "t_004102";
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    @Autowired TransactionTemplate tx;
    @Autowired StockLedger ledger;
    @Autowired SalesService sales;
    @Autowired PasswordEncoder passwords;
    private long adminId;
    private long memberId;
    private long warehouse;
    private long part;

    @BeforeAll static void migrate() { provisionTenants(TENANT, OTHER); }

    @BeforeEach void fixture() {
        jdbc.update("INSERT INTO public.tenant_registry(tenant_id, schema_name, company_name, code)"
                + " VALUES (4101, ?, 'Пилот возвратов', 'flags-pilot'), (4102, ?, 'Сосед', 'flags-other')"
                + " ON CONFLICT (tenant_id) DO NOTHING", TENANT, OTHER);
        var admins = jdbc.queryForList("SELECT id FROM public.service_admin WHERE login = 'flags-admin'", Long.class);
        adminId = admins.isEmpty() ? jdbc.queryForObject("""
                INSERT INTO public.service_admin(login,password_hash,display_name)
                VALUES ('flags-admin', ?, 'Оператор признаков') RETURNING id
                """, Long.class, passwords.encode("пароль-длинный")) : admins.getFirst();
        restore();
        tenant(() -> {
            var members = jdbc.queryForList("SELECT id FROM tenant_member WHERE login = 'flags-owner'", Long.class);
            memberId = members.isEmpty() ? jdbc.queryForObject("""
                    INSERT INTO tenant_member(login,password_hash,display_name,role)
                    VALUES ('flags-owner', ?, 'Владелец', 'OWNER') RETURNING id
                    """, Long.class, passwords.encode("пароль-длинный")) : members.getFirst();
            Long branch = jdbc.queryForObject("INSERT INTO branch(name) VALUES ('Филиал') RETURNING id", Long.class);
            warehouse = jdbc.queryForObject("INSERT INTO warehouse(branch_id,name) VALUES (?, 'Склад') RETURNING id", Long.class, branch);
            part = jdbc.queryForObject("INSERT INTO part(category_id,title,price) VALUES (1,'Фара',0) RETURNING id", Long.class);
            ledger.record(StockMovement.intake(part, BigDecimal.ONE, warehouse, null));
            return null;
        });
    }

    @AfterEach void restore() {
        jdbc.update("DELETE FROM public.feature_flag_pilot WHERE feature_key = 'sales_returns'");
        jdbc.update("UPDATE public.feature_flag SET mode='ENABLED', owner='Владелец сервиса', review_on=current_date+90, changed_by=null WHERE feature_key='sales_returns'");
    }

    @Test void switchWithoutDeployAndAudit() throws Exception {
        mvc.perform(get("/api/admin/features").with(operator())).andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.key == 'sales_returns')].title").value("Возвраты"));
        change("DISABLED", List.of());
        mvc.perform(get("/api/features").with(owner(TENANT,4101))).andExpect(status().isOk())
                .andExpect(jsonPath("$.returns").value(false));
        // Реальный адрес чтения должен быть закрыт: снятие guard делает здесь 200.
        mvc.perform(get("/api/deals/returns").with(owner(TENANT,4101))).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message").value(containsString("выключены")));
        mvc.perform(post("/api/deals/999/returns").with(owner(TENANT,4101)).with(csrf())
                .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/admin/features/sales_returns/history").with(operator()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].changedBy").value("Оператор признаков"))
                .andExpect(jsonPath("$.items[0].changedAt").isNotEmpty()).andExpect(jsonPath("$.items[0].mode").value("DISABLED"));
        change("ENABLED", List.of());
        mvc.perform(get("/api/deals/returns").with(owner(TENANT,4101))).andExpect(status().isOk());
    }

    @Test void pilotIsTenantScopedAndClientsCannotSwitch() throws Exception {
        change("PILOT", List.of("flags-pilot"));
        mvc.perform(get("/api/deals/returns").with(owner(TENANT,4101))).andExpect(status().isOk());
        mvc.perform(get("/api/deals/returns").with(owner(OTHER,4102))).andExpect(status().isForbidden());
        mvc.perform(put("/api/admin/features/sales_returns").with(owner(TENANT,4101)).with(csrf())
                .contentType(MediaType.APPLICATION_JSON).content(body("ENABLED",List.of())))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/admin/features").with(owner(TENANT,4101))).andExpect(status().isForbidden());
        mvc.perform(put("/api/admin/features/sales_returns").with(operator()).with(csrf())
                .contentType(MediaType.APPLICATION_JSON).content(body("PILOT",List.of("missing-company"))))
                .andExpect(status().isBadRequest());
        mvc.perform(get("/api/features").with(owner(OTHER,4102))).andExpect(jsonPath("$.returns").value(false));
    }

    @Test void disabledReturnWritesNeitherMoneyStockNorEventAndServiceAlsoGuards() throws Exception {
        JsonNode deal = json.readTree(mvc.perform(post("/api/deals").with(owner(TENANT,4101)).with(csrf())
                .contentType(MediaType.APPLICATION_JSON).content("""
                    {"items":[{"partId":%d,"quantity":1,"warehouseId":%d}]}
                    """.formatted(part,warehouse))).andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString());
        long dealId = deal.get("id").asLong();
        long item = deal.get("items").get(0).get("id").asLong();
        mvc.perform(post("/api/deals/"+dealId+"/issue").with(owner(TENANT,4101)).with(csrf()))
                .andExpect(status().isOk());
        change("DISABLED",List.of());
        String request = """
                {"warehouseId":%d,"items":[{"dealItemId":%d,"restocked":true}],"refundToAccount":false}
                """.formatted(warehouse,item);
        mvc.perform(post("/api/deals/"+dealId+"/returns").with(owner(TENANT,4101)).with(csrf())
                .contentType(MediaType.APPLICATION_JSON).content(request)).andExpect(status().isForbidden());
        assertThatThrownBy(() -> tenant(() -> sales.registerReturn(dealId,warehouse,
                List.of(SalesService.ReturnRequest.whole(item)),null,false,null,memberId)))
                .isInstanceOf(ru.partsflow.platform.security.RightsRefusal.class);
        assertThat(tenant(() -> jdbc.queryForObject("SELECT count(*) FROM outbox WHERE event_type='deal.returned.v1'",Long.class))).isZero();
        assertThat(tenant(() -> jdbc.queryForObject("SELECT count(*) FROM deal_return WHERE deal_id=?",Long.class,dealId))).isZero();
        assertThat(tenant(() -> jdbc.queryForObject("SELECT qty FROM part_stock WHERE part_id=? AND warehouse_id=?",BigDecimal.class,part,warehouse))).isEqualByComparingTo("0");
        change("ENABLED",List.of());
        mvc.perform(post("/api/deals/"+dealId+"/returns").with(owner(TENANT,4101)).with(csrf())
                .contentType(MediaType.APPLICATION_JSON).content(request)).andExpect(status().isCreated());
        assertThat(tenant(() -> jdbc.queryForObject("SELECT count(*) FROM outbox WHERE event_type='deal.returned.v1' AND aggregate_id=?",Long.class,dealId))).isEqualTo(1);
        assertThat(tenant(() -> jdbc.queryForObject("SELECT qty FROM part_stock WHERE part_id=? AND warehouse_id=?",BigDecimal.class,part,warehouse))).isEqualByComparingTo("1");
    }

    private void change(String mode,List<String> codes) throws Exception {
        mvc.perform(put("/api/admin/features/sales_returns").with(operator()).with(csrf())
                .contentType(MediaType.APPLICATION_JSON).content(body(mode,codes))).andExpect(status().isNoContent());
    }
    private String body(String mode,List<String> codes) throws Exception {
        return json.writeValueAsString(new FeatureFlags.Change(mode,"Ответственный за возвраты",LocalDate.now().plusDays(30),codes));
    }
    private RequestPostProcessor operator() { return user(new ServiceAdminPrincipal(adminId,"flags-admin","Оператор признаков")); }
    private RequestPostProcessor owner(String schema,long id) {
        return user(new TenantPrincipal(schema,id,memberId,"flags-owner","Владелец","OWNER",true,true,Set.of()));
    }
    private <T> T tenant(Supplier<T> action) {
        TenantContext.set(TENANT);
        try { return tx.execute(status -> action.get()); } finally { TenantContext.clear(); }
    }
}
