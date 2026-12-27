package ru.partsflow.platform.features;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import ru.partsflow.platform.admin.ServiceAdminPrincipal;
import ru.partsflow.platform.security.RightsRefusal;
import ru.partsflow.platform.tenant.TenantContext;

import java.sql.Date;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

/** Признаки выкладки живут в public: восстановление компании не включает старый код заново. */
@Service
public class FeatureFlags {
    public static final String MOVES = "staged_moves";
    public static final String RETURNS = "sales_returns";
    private final JdbcTemplate jdbc;

    public FeatureFlags(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Без кэша: следующий запрос на любом экземпляре видит переключение. */
    public boolean enabled(String key, String schema) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM public.feature_flag f WHERE f.feature_key = ?
                   AND (f.mode = 'ENABLED' OR (f.mode = 'PILOT' AND EXISTS (
                       SELECT 1 FROM public.feature_flag_pilot p
                       JOIN public.tenant_registry t ON t.tenant_id = p.tenant_id
                       WHERE p.feature_key = f.feature_key AND t.schema_name = ?))))
                """, Boolean.class, key, schema));
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void requireMoves() {
        jdbc.query("SELECT feature_key FROM public.feature_flag WHERE feature_key = ? FOR SHARE",
                (rs, i) -> rs.getString(1), MOVES);
        if (!enabled(MOVES, TenantContext.require())) {
            throw new RightsRefusal("Перемещения временно выключены администратором сервиса");
        }
    }

    /** Блокировка согласует выключение с уже начатой записью данных и outbox. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void requireReturns() {
        jdbc.query("SELECT feature_key FROM public.feature_flag WHERE feature_key = ? FOR SHARE",
                (rs, i) -> rs.getString(1), RETURNS);
        if (!enabled(RETURNS, TenantContext.require())) {
            throw new RightsRefusal("Возвраты временно выключены администратором сервиса");
        }
    }

    @Transactional(readOnly = true)
    public List<Flag> list() {
        return jdbc.query("""
                SELECT f.*, a.display_name AS author FROM public.feature_flag f
                LEFT JOIN public.service_admin a ON a.id = f.changed_by ORDER BY f.title
                """, (rs, i) -> new Flag(rs.getString("feature_key"), rs.getString("title"),
                rs.getString("mode"), rs.getString("owner"), rs.getDate("review_on").toLocalDate(),
                rs.getTimestamp("changed_at").toInstant(), rs.getString("author"),
                pilots(rs.getString("feature_key"))));
    }

    private List<String> pilots(String key) {
        return jdbc.query("""
                SELECT t.code FROM public.feature_flag_pilot p
                JOIN public.tenant_registry t ON t.tenant_id = p.tenant_id
                WHERE p.feature_key = ? ORDER BY t.code
                """, (rs, i) -> rs.getString(1), key);
    }

    @Transactional
    public void change(String key, Change request, ServiceAdminPrincipal admin) {
        if (request.mode() == null || !List.of("ENABLED", "DISABLED", "PILOT").contains(request.mode())) {
            throw new IllegalArgumentException("Выберите режим включения возможности");
        }
        if (request.owner() == null || request.owner().isBlank() || request.owner().strip().length() > 200) {
            throw new IllegalArgumentException("Укажите владельца признака — до 200 символов");
        }
        if (request.reviewOn() == null) {
            throw new IllegalArgumentException("Укажите срок удаления признака");
        }
        List<String> codes = request.pilotCodes() == null ? List.of()
                : request.pilotCodes().stream().map(c -> c == null ? "" : c.strip()).distinct().sorted().toList();
        if (codes.size() > 500 || codes.stream().anyMatch(String::isBlank)) {
            throw new IllegalArgumentException("Выберите компании пилота из списка");
        }
        if (request.mode().equals("PILOT") && codes.isEmpty()) {
            throw new IllegalArgumentException("Для режима «Для своих» выберите хотя бы одну компанию");
        }
        var found = jdbc.query("SELECT feature_key FROM public.feature_flag WHERE feature_key = ? FOR UPDATE",
                (rs, i) -> rs.getString(1), key);
        if (found.isEmpty()) throw new IllegalArgumentException("Возможность не найдена — обновите страницу");
        List<Long> tenants = codes.stream().map(code -> {
            var ids = jdbc.query("SELECT tenant_id FROM public.tenant_registry WHERE code = ?",
                    (rs, i) -> rs.getLong(1), code);
            if (ids.isEmpty()) throw new IllegalArgumentException("Компания пилота не найдена — обновите страницу");
            return ids.getFirst();
        }).toList();
        jdbc.update("""
                UPDATE public.feature_flag SET mode = ?, owner = ?, review_on = ?,
                    changed_at = now(), changed_by = ? WHERE feature_key = ?
                """, request.mode(), request.owner().strip(), Date.valueOf(request.reviewOn()), admin.adminId(), key);
        jdbc.update("DELETE FROM public.feature_flag_pilot WHERE feature_key = ?", key);
        for (Long tenant : tenants) {
            jdbc.update("INSERT INTO public.feature_flag_pilot(feature_key, tenant_id) VALUES (?, ?)", key, tenant);
        }
        jdbc.update("""
                INSERT INTO public.feature_flag_change
                    (feature_key, mode, owner, review_on, pilot_codes, admin_id, admin_name)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """, key, request.mode(), request.owner().strip(), Date.valueOf(request.reviewOn()),
                String.join(", ", codes), admin.adminId(), admin.displayName());
    }

    @Transactional(readOnly = true)
    public History history(String key) {
        List<Entry> items = jdbc.query("""
                SELECT mode, owner, review_on, pilot_codes, changed_at, admin_name
                FROM public.feature_flag_change WHERE feature_key = ? ORDER BY id DESC LIMIT 50
                """, (rs, i) -> new Entry(rs.getString("mode"), rs.getString("owner"),
                rs.getDate("review_on").toLocalDate(), rs.getString("pilot_codes"),
                rs.getTimestamp("changed_at").toInstant(), rs.getString("admin_name")), key);
        Long total = jdbc.queryForObject("SELECT count(*) FROM public.feature_flag_change WHERE feature_key = ?",
                Long.class, key);
        return new History(items, total == null ? 0 : total);
    }

    public record Flag(String key, String title, String mode, String owner, LocalDate reviewOn,
                       Instant changedAt, String changedBy, List<String> pilotCodes) { }
    public record Change(String mode, String owner, LocalDate reviewOn, List<String> pilotCodes) { }
    public record Entry(String mode, String owner, LocalDate reviewOn, String pilotCodes,
                        Instant changedAt, String changedBy) { }
    public record History(List<Entry> items, long total) { }
}
