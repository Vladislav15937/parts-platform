package ru.partsflow.platform.session;

import org.junit.jupiter.api.Test;
import org.springframework.security.core.context.SecurityContext;
import ru.partsflow.platform.security.TenantAuthenticationToken;
import ru.partsflow.platform.security.TenantPrincipal;
import ru.partsflow.platform.session.legacy.SessionAttributeDeserializer;

import java.io.InputStream;
import java.io.ObjectStreamClass;

import static org.assertj.core.api.Assertions.assertThat;

class SessionAttributeCompatibilityTest {

    /**
     * Байты SPRING_SECURITY_CONTEXT сняты после обычного HTTP-входа сотрудника compat
     * на сборке из имени файла. Здесь нет cookie, идентификатора сессии или пароля.
     * Текущий конструктор не воспроизвёл бы UID и состав полей обеих прежних версий.
     */
    @Test
    void readsSessionFromBeforePermissions() throws Exception {
        TenantPrincipal member = readMember("7e721f2");
        assertThat(member.permissions()).as("права предстоит дочитать в LegacySessionUpgrade").isNull();
        assertThat(member.getAuthorities()).isEmpty();
    }

    @Test
    void readsAndKeepsWritingReleasedPermissionFormat() throws Exception {
        TenantPrincipal member = readMember("ce2b467");
        assertThat(member.permissions()).contains("journal.view", "deal.sell").doesNotContain("customer.view");
        assertThat(ObjectStreamClass.lookup(TenantAuthenticationToken.class).getSerialVersionUID())
                .as("новые записи должен читать и уже выпущенный ce2b467")
                .isEqualTo(-882723780739058627L);
    }

    private static TenantPrincipal readMember(String version) throws Exception {
        try (InputStream source = SessionAttributeCompatibilityTest.class.getResourceAsStream(
                "/session/security-context-" + version + ".ser")) {
            assertThat(source).as("контекст штатного входа на %s", version).isNotNull();
            SecurityContext context = (SecurityContext) new SessionAttributeDeserializer().deserialize(source);
            var token = (TenantAuthenticationToken) context.getAuthentication();
            var member = (TenantPrincipal) token.getPrincipal();
            assertThat(token.isAuthenticated()).isTrue();
            assertThat(token.getCredentials()).isNull();
            assertThat(member.tenantSchema()).isEqualTo("t_000203");
            assertThat(member.tenantId()).isEqualTo(203);
            assertThat(member.memberId()).isEqualTo(780001);
            assertThat(member.login()).isEqualTo("compat");
            assertThat(member.owner()).isFalse();
            assertThat(token.getAuthorities()).containsExactlyElementsOf(member.getAuthorities());
            return member;
        }
    }
}
