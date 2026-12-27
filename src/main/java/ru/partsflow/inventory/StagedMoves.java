package ru.partsflow.inventory;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.partsflow.platform.features.FeatureFlags;
import ru.partsflow.platform.audit.AuditJournal;
import ru.partsflow.platform.outbox.DomainEvent;
import ru.partsflow.platform.outbox.DomainEventPublisher;
import ru.partsflow.platform.outbox.EventPayloads;
import ru.partsflow.platform.security.CurrentUser;
import ru.partsflow.platform.security.Permission;
import ru.partsflow.platform.security.PathRightRefusal;
import ru.partsflow.platform.security.RightsRefusal;
import ru.partsflow.platform.security.MemberSignature;
import ru.partsflow.sales.DealMoves;
import ru.partsflow.shared.NotFound;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;

@Service
@Transactional
public class StagedMoves {
    private final FeatureFlags flags;
    private final AuditJournal audit;
    private final JdbcTemplate jdbc;
    private final DealMoves requests;
    private final StockDocumentRepository docs;
    private final StockDocumentService documents;
    private final StockDocumentHistory history;
    private final StockLedger ledger;
    private final StockReservationRepository stock;
    private final DomainEventPublisher events;
    private final MoveJournalService journal;

    public StagedMoves(FeatureFlags flags, JdbcTemplate jdbc, DealMoves requests, StockDocumentRepository docs,
                       StockDocumentService documents, StockDocumentHistory history, StockLedger ledger,
                       StockReservationRepository stock, DomainEventPublisher events, MoveJournalService journal,
                       AuditJournal audit) {
        this.audit = audit;
        this.flags = flags;
        this.jdbc = jdbc;
        this.requests = requests;
        this.docs = docs;
        this.documents = documents;
        this.history = history;
        this.ledger = ledger;
        this.stock = stock;
        this.events = events;
        this.journal = journal;
    }

    public record QueueRow(long id, long fromWarehouseId, String fromWarehouse, long toWarehouseId,
                           String toWarehouse, BigDecimal qty, String title, String condition, String primaryOem,
                           long number, long dealNumber, long partId) { }

    public List<QueueRow> queue() {
        flags.requireMoves();
        return rows(null);
    }

    // После разделения сделки номер в документе остаётся прежним.
    private static final String DEAL_NUMBER =
            "coalesce((e.payload->'dealNumbers'->>CAST(r.id AS text))::bigint,d.number)";

    private List<QueueRow> rows(Long document) {
        return jdbc.query("""
            SELECT r.id,r.from_warehouse_id,a.name,r.to_warehouse_id,b.name,r.qty,p.title,p.condition,
            """ + " " + PartNaming.primaryOemSql("p") + """
            ,p.number,
            """ + DEAL_NUMBER + """
            ,p.id
              FROM move_request r JOIN deal_item i ON i.id=r.deal_item_id JOIN deal d ON d.id=i.deal_id
              JOIN part p ON p.id=r.part_id JOIN warehouse a ON a.id=r.from_warehouse_id
              JOIN warehouse b ON b.id=r.to_warehouse_id
              LEFT JOIN document_event e ON e.document_type='STOCK_DOCUMENT'
                    AND e.document_id=r.document_id AND e.event_type='MOVE_REQUESTS'
             WHERE r.document_id IS NOT DISTINCT FROM CAST(? AS bigint)
               AND (r.document_id IS NOT NULL OR r.closed_at IS NULL)
             ORDER BY r.requested_at,r.id
            """, (rs,n) -> new QueueRow(rs.getLong(1),rs.getLong(2),rs.getString(3),rs.getLong(4),
                rs.getString(5),rs.getBigDecimal(6),rs.getString(7),rs.getString(8),rs.getString(9),
                rs.getLong(10),rs.getLong(11),rs.getLong(12)), document);
    }

    public record Header(long id, long number, Instant createdAt, String fromWarehouse, String toWarehouse,
                         String stage, String note, String author, boolean deleted) { }

    public List<Header> list() {
        flags.requireMoves();
        return headers(null);
    }

    private List<Header> headers(Long id) {
        return jdbc.query("""
            SELECT d.id,d.number,d.created_at,a.name,b.name,coalesce(d.move_stage,d.status),d.note,
            """ + " " + MemberSignature.sql("m") + """
            ,d.deleted_at IS NOT NULL
              FROM stock_document d JOIN warehouse a ON a.id=d.warehouse_id
              JOIN warehouse b ON b.id=d.to_warehouse_id
              LEFT JOIN tenant_member m ON m.id=d.created_by
             WHERE d.doc_type='MOVE' AND (d.move_stage IS NOT NULL OR d.status IN ('DONE','CANCELLED'))
               AND (CAST(? AS bigint) IS NULL OR d.id=?)
             ORDER BY d.created_at DESC,d.id DESC
            """, (rs,n) -> new Header(rs.getLong(1),rs.getLong(2),rs.getTimestamp(3).toInstant(),
                rs.getString(4),rs.getString(5),rs.getString(6),rs.getString(7),rs.getString(8),rs.getBoolean(9)), id,id);
    }

    public record Detail(Header header, List<MoveJournalService.MoveLine> lines, List<QueueRow> requests,
                         List<StockDocumentHistory.Entry> history) { }

    // И для просмотра, и для CSV — одно право на чтение документа.
    public Header header(long id) {
        if (!CurrentUser.require().can(Permission.STOCK_MOVE)) {
            throw new RightsRefusal(PathRightRefusal.words(List.of(Permission.STOCK_MOVE)));
        }
        flags.requireMoves();
        return headers(id).stream().findFirst().orElseThrow(() -> NotFound.STOCK_DOCUMENT.error(id));
    }

    public Detail detail(long id) {
        return new Detail(header(id), journal.lines(id), rows(id), history.of(id));
    }

    // Курсор по первичному ключу строк сохраняет порядок MoveJournalService.lines.
    // Номера сделок собираем только у выбранных позиций, в порядке заявок.
    @Transactional(readOnly = true)
    public List<MoveTable.Line> tablePage(Header document, boolean wheels, long after) {
        return jdbc.query("""
            WITH page AS (
                SELECT l.id, l.part_id, p.number, p.title, p.condition, l.qty,
                """ + PartNaming.primaryOemSql("p") + "\n" + """
                  FROM stock_document_line l JOIN part p ON p.id=l.part_id
                 WHERE l.document_id=? AND p.product_line=? AND l.id>?
                 ORDER BY l.id LIMIT ?
            ), deals AS (
                SELECT r.part_id, array_agg(
                """ + DEAL_NUMBER + " ORDER BY r.requested_at, r.id) AS numbers\n" + """
                  FROM page JOIN move_request r ON r.part_id=page.part_id
                  JOIN deal_item i ON i.id=r.deal_item_id JOIN deal d ON d.id=i.deal_id
                  LEFT JOIN document_event e ON e.document_type='STOCK_DOCUMENT'
                       AND e.document_id=r.document_id AND e.event_type='MOVE_REQUESTS'
                 WHERE r.document_id=?
                 GROUP BY r.part_id
            )
            SELECT page.*, deals.numbers FROM page LEFT JOIN deals USING (part_id) ORDER BY page.id
            """, (rs, n) -> {
                var numbers = rs.getArray("numbers");
                return new MoveTable.Line(rs.getLong("id"), rs.getLong("number"), rs.getString("title"),
                        rs.getString("condition"), rs.getString(PartNaming.OEM_COLUMN), rs.getBigDecimal("qty"),
                        numbers == null ? List.of() : Arrays.asList((Long[]) numbers.getArray()));
            }, document.id(), wheels ? "WHEEL" : "PART", after, MoveTable.PAGE_SIZE, document.id());
    }

    public record Item(@NotNull Long partId, @NotNull @Positive @Digits(integer=9,fraction=3) BigDecimal quantity) { }
    public record Create(@NotNull UUID requestId, @NotNull Long fromWarehouseId, @NotNull Long toWarehouseId,
                         @NotNull List<@NotNull Long> requests, @NotNull List<@Valid @NotNull Item> items,
                         String note) { }
    public record Result(long id, String stage) { }

    public Result create(Create input) {
        flags.requireMoves();
        String key = "move:" + input.requestId();
        // Одновременный повтор должен вернуть документ до повторного захвата заявок.
        jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(?,0))", (rs,n) -> 0,key);
        var previous = docs.findByClientRequestId(key);
        if (previous.isPresent()) {
            var d = previous.get();
            if (d.getDocType() != StockDocument.DocumentType.MOVE) throw new IllegalStateException("Повтор другого документа");
            return new Result(d.getId(),d.stage());
        }
        var doc = StockDocument.move(input.fromWarehouseId(),input.toWarehouseId());
        var chosen = requests.lock(input.requests(),null,input.fromWarehouseId(),input.toWarehouseId(),false);
        if (jdbc.queryForList("SELECT id FROM warehouse WHERE id IN (?,?) AND is_active ORDER BY id FOR SHARE",
                Long.class,input.fromWarehouseId(),input.toWarehouseId()).size()!=2) {
            throw new IllegalArgumentException("Выберите действующие склады");
        }
        Map<Long, BigDecimal> free = new TreeMap<>();
        for (var item : input.items()) free.merge(item.partId(), item.quantity(), BigDecimal::add);
        Map<Long, BigDecimal> totals = new TreeMap<>(free);
        for (var line : chosen) totals.merge(line.part(),line.qty(),BigDecimal::add);
        if (totals.isEmpty()) throw new IllegalArgumentException("Документ пуст");
        documents.requireMovable(input.fromWarehouseId(), free, totals.keySet());
        totals.forEach((part,qty) -> {
            if (qty.precision()-qty.scale()>9) throw new IllegalArgumentException("Слишком большое количество");
            doc.addLine(part,qty,null);
        });
        doc.setCreatedBy(CurrentUser.memberId());
        doc.setClientRequestId(key);
        doc.setNote(input.note());
        doc.startMove();
        documents.save(doc);
        history.record(doc.getId(),StockDocumentHistory.Kind.CREATED);
        totals.keySet().forEach(p -> history.lineAdded(doc.getId(),p));
        requests.assign(chosen, doc.getId());
        return publish(doc);
    }

    public Result advance(long id, String target) {
        flags.requireMoves();
        var doc = docs.findByIdForUpdate(id).filter(d -> d.getDocType()==StockDocument.DocumentType.MOVE)
                .orElseThrow(() -> NotFound.STOCK_DOCUMENT.error(id));
        if (!doc.advance(target)) return new Result(id,doc.stage());
        boolean receiving = target.equals("DONE");
        var chosen = requests.lock(List.of(),id,doc.getWarehouseId(),doc.getToWarehouseId(),receiving);
        if (target.equals("IN_TRANSIT") || receiving) {
            if (!receiving && requests.hasClosed(id)) {
                throw new IllegalStateException("Резерв снят, отмените перемещение и создайте новое");
            }
            // Встречные маршруты должны брать обе клетки в одном порядке.
            jdbc.queryForList("""
                SELECT part_id FROM part_stock WHERE warehouse_id IN (?,?)
                   AND part_id IN (SELECT part_id FROM stock_document_line WHERE document_id=?)
                 ORDER BY part_id, warehouse_id FOR UPDATE
                """, Long.class, doc.getWarehouseId(), doc.getToWarehouseId(), id);
            if (!receiving) {
                for (var line : chosen) stock.release(line.part(),doc.getWarehouseId(),line.qty());
            }
            for (var line : doc.getLines()) ledger.transit(doc,line,receiving);
            if (receiving) {
                for (var line : chosen) stock.reserveForExistingPreorder(line.part(),doc.getToWarehouseId(),line.qty());
            }
        }
        if (!target.equals("READY")) requests.transition(chosen,id,doc.getToWarehouseId(),target);
        history.record(id,switch (target) {
            case "READY" -> StockDocumentHistory.Kind.MOVE_READY;
            case "IN_TRANSIT" -> StockDocumentHistory.Kind.MOVE_SENT;
            case "DONE" -> StockDocumentHistory.Kind.POSTED;
            case "CANCELLED" -> StockDocumentHistory.Kind.CANCELLED;
            default -> throw new IllegalArgumentException("Неизвестный этап перемещения");
        });
        docs.saveAndFlush(doc);
        return publish(doc);
    }

    private Result publish(StockDocument doc) {
        String stage = switch (doc.stage()) {
            case "COLLECTING" -> "Собирается";
            case "READY" -> "Ждет отправки";
            case "IN_TRANSIT" -> "Перемещается";
            case "DONE" -> "Выполнен";
            case "CANCELLED" -> "Отменено";
            default -> throw new IllegalStateException("Неизвестный этап перемещения");
        };
        Map<Long, AuditJournal.Change> changes = new LinkedHashMap<>();
        for (var line : doc.getLines()) {
            String text = "№" + doc.getNumber() + " · " + stage + " · " + line.getQty().stripTrailingZeros().toPlainString();
            changes.put(line.getPartId(), new AuditJournal.Change(Map.of(), Map.of("movement", text)));
        }
        audit.changedEach("part", changes);
        var result = new Result(doc.getId(),doc.stage());
        events.publish(DomainEvent.of("stock_document", doc.getId(), "stock.movement.v1",EventPayloads.write(result)));
        return result;
    }
}
