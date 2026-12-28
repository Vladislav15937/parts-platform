package ru.partsflow.platform.session.legacy;

import org.springframework.security.authentication.AbstractAuthenticationToken;
import ru.partsflow.platform.security.TenantPrincipal;

import java.io.InvalidObjectException;
import java.io.Serial;

/**
 * Форма токена до появления отдельных прав. Java сверяет простое имя класса и UID,
 * а состояние входа и details по-прежнему читает его штатный предок Spring Security.
 */
final class TenantAuthenticationToken extends AbstractAuthenticationToken {

    @Serial
    static final long serialVersionUID = 1819503741924627431L;

    private final Object principal;

    private TenantAuthenticationToken(Object principal) {
        super(null);
        this.principal = principal;
    }

    @Override
    public Object getPrincipal() {
        return principal;
    }

    @Override
    public Object getCredentials() {
        return null;
    }

    @Serial
    private Object readResolve() throws InvalidObjectException {
        if (!isAuthenticated() || !(principal instanceof TenantPrincipal member)) {
            throw new InvalidObjectException("В сессии ожидался вошедший сотрудник");
        }
        var token = new ru.partsflow.platform.security.TenantAuthenticationToken(member, member.getAuthorities());
        token.setDetails(getDetails());
        return token;
    }
}
