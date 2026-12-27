package ru.partsflow.intake;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.partsflow.inventory.StockDocumentService;
import ru.partsflow.inventory.StockDocumentHistory;
import ru.partsflow.platform.security.CurrentUser;
import ru.partsflow.platform.security.MemberSignature;
import ru.partsflow.shared.NotFound;

import java.util.Objects;

/**
 * Замок открытого поступления, общий для всех экземпляров приложения (0374).
 * Строка документа удерживается только на время запроса: пульс продлевает
 * аренду на минуту, а проверка аренды и правка идут одной транзакцией.
 */
@Service
public class IncomeEditing {
    private final JdbcTemplate jdbc;
    private final IntakeService intake;
    private final StockDocumentService documents;
    private final StockDocumentHistory history;

    public IncomeEditing(JdbcTemplate jdbc, IntakeService intake, StockDocumentService documents,
                         StockDocumentHistory history) {
        this.jdbc = jdbc;
        this.intake = intake;
        this.documents = documents;
        this.history = history;
    }

    @Transactional
    public Lease pulse(long id, String token, String device) {
        requireToken(token);
        State state = locked(id);
        if (!state.draft()) {
            return new Lease(false, null, null);
        }
        if (!state.active() || owns(state, token)) {
            String shownDevice = device == null || device.isBlank() ? "Устройство не определено" : device.strip();
            if (shownDevice.length() > 300) {
                throw new IllegalArgumentException("Описание устройства слишком длинное");
            }
            jdbc.update("""
                    UPDATE stock_document SET editor_member_id = ?, editor_token = ?,
                           editor_device = ?, editor_expires_at = clock_timestamp() + interval '60 seconds'
                     WHERE id = ?""", CurrentUser.memberId(), token, shownDevice, id);
            return new Lease(true, jdbc.queryForObject("SELECT " + MemberSignature.sql("m")
                    + " FROM tenant_member m WHERE m.id = ?", String.class, CurrentUser.memberId()), shownDevice);
        }
        return new Lease(false, state.name(), state.device());
    }

    @Transactional
    public void release(long id, String token) {
        requireToken(token);
        locked(id);
        // Старый ответ вкладки не должен снять уже переданный другому замок.
        jdbc.update("""
                UPDATE stock_document SET editor_member_id = NULL, editor_token = NULL,
                       editor_device = NULL, editor_expires_at = NULL
                 WHERE id = ? AND editor_member_id = ? AND editor_token = ?""",
                id, CurrentUser.memberId(), token);
    }

    @Transactional
    public void add(long id, String token, IncomeController.ItemRequest item) {
        State state = locked(id);
        // Потерянный успешный ответ не превращаем в отказ после передачи
        // замка: известный ключ лишь перечитывает прежнюю строку, без записи.
        // Читаем в этой транзакции: REQUIRES_NEW при удержанной строке мог бы
        // исчерпать пул одновременными повторами.
        if (state.draft() && item.partId() != null && Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM stock_document_line
                 WHERE document_id = ? AND part_id = ?)
                """, Boolean.class, id, item.partId()))) {
            return;
        }
        if (item.partId() == null && item.requestId() != null && !item.requestId().isBlank()
                && Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM stock_document_line l
                  JOIN part p ON p.id = l.part_id
                 WHERE l.document_id = ? AND p.client_request_id = ?)
                """, Boolean.class, id, item.requestId().strip()))) {
            return;
        }
        requireLease(state, token);
        intake.addToDraft(id, item.toService(), item.donorId(), CurrentUser.memberId(),
                item.requestId(), item.overhead());
    }

    @Transactional
    public void act(long id, String token, String action) {
        State state = locked(id);
        // Повтор отмены проводки уже является чтением по договору сервиса.
        // Возвращаем его до проверки аренды и не снимаем замок нового редактора.
        if (state.draft() && action.equals("unpost")
                && history.lastIs(id, StockDocumentHistory.Kind.UNPOSTED)) {
            documents.unpost(id);
            return;
        }
        if (state.draft()) {
            requireLease(state, token);
        }
        switch (action) {
            case "post" -> documents.post(id);
            case "unpost" -> documents.unpost(id);
            case "cancel" -> documents.cancel(id);
            default -> throw new IllegalArgumentException("Действие с поступлением не знакомо");
        }
        if (!state.draft() || !action.equals("unpost")) {
            clearLease(id);
        }
    }

    private void clearLease(long id) {
        jdbc.update("""
                UPDATE stock_document SET editor_member_id = NULL, editor_token = NULL,
                       editor_device = NULL, editor_expires_at = NULL WHERE id = ?""", id);
    }

    private void requireLease(State state, String token) {
        if (!state.draft()) {
            // Слова о проведённом/отменённом документе остаются у его сервиса.
            return;
        }
        // Клиент до0374 не открывал редактор отдельным запросом. Его операция
        // допустима только на свободном документе, под той же блокировкой строки.
        if (!state.active() && token == null) {
            return;
        }
        if (!state.active() || !owns(state, token)) {
            throw new IllegalStateException(state.active()
                    ? "Документ в работе у пользователя " + state.name() + ". Редактирование недоступно"
                    : "Редактирование недоступно: откройте поступление заново, чтобы получить замок");
        }
    }

    private boolean owns(State state, String token) {
        return Objects.equals(state.memberId(), CurrentUser.memberId())
                && token != null && token.equals(state.token());
    }

    private static void requireToken(String token) {
        if (token == null || token.isBlank() || token.length() > 100) {
            throw new IllegalArgumentException("Не удалось определить открытую вкладку поступления — откройте её заново");
        }
    }

    private State locked(long id) {
        var ids = jdbc.queryForList("""
                SELECT id FROM stock_document WHERE id = ? AND doc_type = 'INTAKE' FOR UPDATE
                """, Long.class, id);
        if (ids.isEmpty()) {
            throw NotFound.INCOME.error(id);
        }
        // Имя читается отдельным запросом после ожидания блокировки: JOIN в
        // ожидавшем SELECT мог бы сохранить снимок прежнего владельца замка.
        var found = jdbc.query("""
                SELECT d.status, d.editor_member_id, d.editor_token, d.editor_device,
                       COALESCE(d.editor_expires_at > clock_timestamp(), false) AS active,
                       """ + MemberSignature.sql("m") + " AS owner_name\n" + """
                  FROM stock_document d LEFT JOIN tenant_member m ON m.id = d.editor_member_id
                 WHERE d.id = ? AND d.doc_type = 'INTAKE'""",
                (rs, i) -> new State("DRAFT".equals(rs.getString("status")),
                        (Long) rs.getObject("editor_member_id"), rs.getString("editor_token"),
                        rs.getString("editor_device"), rs.getBoolean("active"), rs.getString("owner_name")), id);
        if (found.isEmpty()) {
            throw NotFound.INCOME.error(id);
        }
        return found.get(0);
    }

    /** Подпись сотрудника и устройство, без контактов, внутренних ключей и чужого токена. */
    public record Lease(boolean editable, String owner, String device) { }

    private record State(boolean draft, Long memberId, String token, String device,
                         boolean active, String name) { }
}
