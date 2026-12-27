package ru.partsflow.sales;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.partsflow.platform.audit.AuditJournal;
import ru.partsflow.platform.features.FeatureFlags;
import ru.partsflow.platform.outbox.DomainEvent;
import ru.partsflow.platform.outbox.DomainEventPublisher;
import ru.partsflow.platform.outbox.EventPayloads;
import ru.partsflow.platform.security.CurrentUser;
import ru.partsflow.shared.NotFound;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

@Service
public class DealMoves {
    private final DocumentEventRepository history;
    private final JdbcTemplate jdbc;
    private final FeatureFlags features;
    private final AuditJournal journal;
    private final DomainEventPublisher events;

    public DealMoves(DocumentEventRepository history, JdbcTemplate jdbc, FeatureFlags features, AuditJournal journal, DomainEventPublisher events) {
        this.history = history;
        this.jdbc = jdbc;
        this.features = features;
        this.journal = journal;
        this.events = events;
    }

    public record State(boolean requested, boolean assigned) { }

    @Transactional
    public State state(long id) {
        features.requireMoves();
        return jdbc.queryForObject("""
            SELECT count(*)>0, count(r.document_id)>0 FROM move_request r
            JOIN deal_item i ON i.id=r.deal_item_id WHERE i.deal_id=? AND r.closed_at IS NULL
            """, (rs, n) -> new State(rs.getBoolean(1), rs.getBoolean(2)), id);
    }

    @Transactional
    public State request(long id, boolean cancel) {
        features.requireMoves();
        var rows = jdbc.queryForList("SELECT status FROM deal WHERE id=? FOR UPDATE", String.class, id);
        if (rows.isEmpty()) throw NotFound.DEAL.error(id);
        if (!"RESERVED".equals(rows.getFirst())) throw new IllegalStateException("Нет резерва для перемещения");
        State current = state(id);
        if (cancel) {
            if (current.assigned()) throw new IllegalStateException("Товар уже в документе перемещения");
            if (jdbc.update("""
                UPDATE move_request SET closed_at=now() WHERE closed_at IS NULL AND document_id IS NULL
                AND deal_item_id IN (SELECT id FROM deal_item WHERE deal_id=?)
                """, id) > 0) journalMove(id, "Заявка на перемещение отменена");
        } else {
            int created = jdbc.update("""
                INSERT INTO move_request(deal_item_id,part_id,from_warehouse_id,to_warehouse_id,qty,requested_by)
                SELECT i.id,i.part_id,i.warehouse_id,d.warehouse_id,i.quantity,?
                  FROM deal_item i JOIN deal d ON i.deal_id=d.id
                  JOIN warehouse w ON w.id=d.warehouse_id AND w.is_active
                 WHERE d.id=? AND i.status='RESERVED' AND i.warehouse_id<>d.warehouse_id
                 ORDER BY i.id ON CONFLICT (deal_item_id) WHERE closed_at IS NULL DO NOTHING
                """, CurrentUser.memberId(), id);
            if (created > 0) journalMove(id, "Запрошено перемещение");
            else if (!current.requested()) throw new IllegalStateException("Нет товаров для перемещения");
        }
        return state(id);
    }

    private void journalMove(long deal, String action) {
        history.save(DocumentEvent.forDeal(deal,"MOVEMENT",action,CurrentUser.memberId()));
        journal.changed("deal", deal, Map.of(), Map.of("movement", action));
        events.publish(DomainEvent.of("deal", deal, "deal.movement.v1",
                EventPayloads.write(Map.of("dealId", deal, "action", action))));
    }

    public record Reservation(long request, long deal, long item, long part, BigDecimal qty, long dealNumber) { }

    // И выдача, и робот истечения запирают сделку до работы с резервом.
    // Держим тот же порядок, даже если в документе несколько сделок.
    @Transactional
    public List<Reservation> lock(List<Long> ids, Long document, long from, long to, boolean receiving) {
        if (document == null && ids.isEmpty()) return List.of();
        String where = document == null ? "r.id=ANY(?)" : "r.document_id=?";
        Object key = document == null ? ids.toArray(Long[]::new) : document;
        jdbc.queryForList("SELECT d.id FROM deal d WHERE d.id IN (SELECT i.deal_id FROM deal_item i"
                + " JOIN move_request r ON r.deal_item_id=i.id WHERE " + where
                + ") ORDER BY d.id FOR UPDATE", Long.class, key);
        var found = jdbc.query("""
            SELECT r.id, i.deal_id, i.id, i.part_id, i.quantity, d.number
              FROM move_request r JOIN deal_item i ON i.id=r.deal_item_id JOIN deal d ON d.id=i.deal_id
             WHERE r.closed_at IS NULL AND r.document_id IS NOT DISTINCT FROM CAST(? AS bigint)
               AND d.status='RESERVED' AND i.status=? AND i.warehouse_id=r.from_warehouse_id
               AND d.warehouse_id=r.to_warehouse_id AND i.part_id=r.part_id AND i.quantity=r.qty
               AND r.from_warehouse_id=? AND r.to_warehouse_id=? AND
            """ + " " + where + " ORDER BY i.part_id, i.id FOR UPDATE OF r,i",
                (rs,n) -> new Reservation(rs.getLong(1),rs.getLong(2),rs.getLong(3),
                        rs.getLong(4),rs.getBigDecimal(5),rs.getLong(6)),
                document, receiving ? "IN_TRANSIT" : "RESERVED", from, to, key);
        int expected = document == null ? ids.size() : jdbc.queryForObject(
                "SELECT count(*) FROM move_request WHERE document_id=? AND closed_at IS NULL",
                Integer.class, document);
        if (found.size() != expected) throw new IllegalStateException("Заявка изменилась, обновите очередь");
        return found;
    }

    @Transactional
    public boolean hasClosed(long document) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM move_request WHERE document_id=? AND closed_at IS NOT NULL)",
                Boolean.class, document));
    }

    @Transactional
    public void assign(List<Reservation> lines, long document) {
        if (lines.isEmpty()) return;
        Map<Long, Long> numbers = new java.util.LinkedHashMap<>();
        for (var line : lines) {
            if (jdbc.update("UPDATE move_request SET document_id=? WHERE id=? AND document_id IS NULL AND closed_at IS NULL",
                    document, line.request()) != 1) throw new IllegalStateException("Заявка уже занята");
            numbers.put(line.request(), line.dealNumber());
        }
        history.save(DocumentEvent.movement(document, numbers, CurrentUser.memberId()));
    }

    @Transactional
    public void transition(List<Reservation> lines, long document, long destination, String stage) {
        for (var line : lines) {
            if ("CANCELLED".equals(stage)) {
                // История отменённого документа должна сохранить номер сделки.
                // Возвращаем в очередь открытый экземпляр с прежним временем и автором.
                if (jdbc.update("""
                        WITH previous AS (
                            UPDATE move_request SET closed_at=now()
                             WHERE id=? AND document_id=? AND closed_at IS NULL RETURNING *
                        )
                        INSERT INTO move_request(deal_item_id,part_id,from_warehouse_id,to_warehouse_id,
                                                 qty,requested_by,requested_at)
                        SELECT deal_item_id,part_id,from_warehouse_id,to_warehouse_id,qty,requested_by,requested_at
                          FROM previous
                        """, line.request(),document) != 1) throw new IllegalStateException("Заявка уже закрыта");
            } else {
                boolean arrive = "DONE".equals(stage);
                String old = arrive ? "IN_TRANSIT" : "RESERVED";
                String next = arrive ? "RESERVED" : "IN_TRANSIT";
                if (jdbc.update("""
                    UPDATE deal_item SET status=?, warehouse_id=CASE WHEN ? THEN ? ELSE warehouse_id END
                     WHERE id=? AND deal_id=? AND status=?
                    """,next,arrive,destination,line.item(),line.deal(),old) != 1) {
                    throw new IllegalStateException("Состав сделки изменился");
                }
                journal.changed("deal_item",line.item(), Map.of("status",arrive ? "В пути" : "Резерв"), Map.of("status",arrive ? "Резерв" : "В пути"));
                if (arrive && jdbc.update("UPDATE move_request SET closed_at=now() WHERE id=? AND document_id=? AND closed_at IS NULL",
                        line.request(),document) != 1) throw new IllegalStateException("Заявка уже закрыта");
            }
        }
        for (long deal : lines.stream().map(Reservation::deal).distinct().toList()) {
            jdbc.update("UPDATE deal SET version=version+1 WHERE id=?", deal);
            journalMove(deal, switch (stage) {
                case "DONE" -> "Перемещение завершено";
                case "CANCELLED" -> "Перемещение отменено";
                default -> "Отправлено";
            });
        }
    }
}
