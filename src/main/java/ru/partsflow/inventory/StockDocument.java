package ru.partsflow.inventory;

import jakarta.persistence.CascadeType;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.OneToMany;
import jakarta.persistence.Table;
import org.hibernate.annotations.Generated;
import org.hibernate.generator.EventType;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * Складской документ над журналом движений.
 *
 * <p><b>Зачем документ, если есть журнал.</b> Кладовщик работает документами:
 * «Поступление 7163 от 01.07, склад Ткацкая, выполнен, 12 позиций». Он его
 * собирает, проверяет и печатает. Плоская строка журнала на этот вопрос
 * не отвечает — по ней не видно ни кто собирал, ни что вошло в одну операцию.
 *
 * <p><b>Движения появляются только при проведении.</b> Черновик остаток
 * не двигает: собранный, но не проведённый документ — это лист, с которым
 * ходят по складу. Журнал при этом необратим: «Отменить проводку»
 * (задача 0360) не стирает движения проведения, а пишет к ним встречные,
 * и документ снова становится черновиком.
 */
@Entity
@Table(name = "stock_document")
public class StockDocument {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** Номер для человека; генерируется последовательностью в БД. */
    @Generated(event = EventType.INSERT)
    @Column(insertable = false, updatable = false)
    private Long number;

    @Enumerated(EnumType.STRING)
    @Column(name = "doc_type", nullable = false)
    private DocumentType docType;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private DocumentStatus status = DocumentStatus.DRAFT;

    @Column(name = "move_stage")
    private String moveStage;

    void startMove() {
        if (docType != DocumentType.MOVE || !isDraft() || moveStage != null || lines.isEmpty()) {
            throw new IllegalStateException("Добавьте товары в новое перемещение");
        }
        moveStage = "COLLECTING";
    }

    String stage() {
        return moveStage != null ? moveStage : status.name();
    }

    boolean advance(String target) {
        if (target.equals(stage())) return false;
        boolean allowed = switch (stage()) {
            case "COLLECTING" -> "READY".equals(target) || "CANCELLED".equals(target);
            case "READY" -> "IN_TRANSIT".equals(target) || "CANCELLED".equals(target);
            case "IN_TRANSIT" -> "DONE".equals(target);
            default -> false;
        };
        if (!allowed) throw new IllegalStateException("Этап перемещения изменился, обновите документ");
        moveStage = null;
        switch (target) {
            case "DONE" -> complete(Instant.now());
            case "CANCELLED" -> cancel();
            default -> moveStage = target;
        }
        return true;
    }

    /** Склад операции. Для перемещения — откуда. */
    @Column(name = "warehouse_id", nullable = false)
    private Long warehouseId;

    /** Только для перемещения: куда. БД это проверяет. */
    @Column(name = "to_warehouse_id")
    private Long toWarehouseId;

    @Column(name = "supply_id")
    private Long supplyId;

    /**
     * Ключ запроса от клиента: по нему повтор офлайн-очереди узнаётся как повтор,
     * а не создаёт вторую партию. Уникален в БД.
     */
    @Column(name = "client_request_id")
    private String clientRequestId;

    private String note;

    @Column(name = "created_by")
    private Long createdBy;

    @Column(name = "created_at", insertable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "completed_at")
    private Instant completedAt;

    /**
     * Удалён ли выполненный документ (задача 0367, {@code tenant/098}): статус
     * при этом остаётся {@code DONE} — «Выполнен (Удалён)» это два факта,
     * а не третий статус. Ставит только {@link #markDeleted}.
     */
    @Column(name = "deleted_at")
    private Instant deletedAt;

    @Column(name = "deleted_by")
    private Long deletedBy;

    /** {@code nullable = false} — иначе Hibernate вставит строку без ссылки на документ. */
    @OneToMany(cascade = CascadeType.ALL, orphanRemoval = true)
    @JoinColumn(name = "document_id", nullable = false)
    private List<StockDocumentLine> lines = new ArrayList<>();

    protected StockDocument() {
    }

    public static StockDocument intake(Long warehouseId, Long supplyId) {
        StockDocument document = new StockDocument();
        document.docType = DocumentType.INTAKE;
        document.warehouseId = requireWarehouse(warehouseId);
        document.supplyId = supplyId;
        return document;
    }

    public static StockDocument writeOff(Long warehouseId) {
        StockDocument document = new StockDocument();
        document.docType = DocumentType.WRITE_OFF;
        document.warehouseId = requireWarehouse(warehouseId);
        return document;
    }

    public static StockDocument move(Long fromWarehouseId, Long toWarehouseId) {
        if (toWarehouseId == null || toWarehouseId.equals(fromWarehouseId)) {
            throw new IllegalArgumentException("Перемещение требует другого склада-приёмника");
        }
        StockDocument document = new StockDocument();
        document.docType = DocumentType.MOVE;
        document.warehouseId = requireWarehouse(fromWarehouseId);
        document.toWarehouseId = toWarehouseId;
        return document;
    }

    // ---------- поведение ----------

    public StockDocumentLine addLine(Long partId, BigDecimal qty, Long cellId) {
        requireDraft("добавить позицию");

        StockDocumentLine line = new StockDocumentLine(partId, qty, cellId);
        lines.add(line);
        return line;
    }

    /**
     * Проводит документ: с этого момента остаток изменён.
     *
     * <p>Сами движения пишет {@code StockDocumentService} — сущность не знает
     * про журнал. Здесь только состояние документа, и оно меняется в той же
     * транзакции, что и движения.
     */
    public void complete(Instant when) {
        requireDraft("провести");
        if (lines.isEmpty()) {
            throw new IllegalStateException("Пустой документ проводить нечего");
        }
        this.status = DocumentStatus.DONE;
        this.completedAt = when;
    }

    /**
     * Отменяет черновик.
     *
     * <p>Выполненный документ сразу не отменяют: он двигал остаток, и отмена
     * без встречных движений оставила бы на складе то, чего по документам нет.
     * Сначала «Отменить проводку» ({@link #unpost}) — документ снова черновик,
     * остаток снят, — потом отмена (задача 0360; слова — «Выполнен», решение
     * владельца 23.10.2026 из 0367, вопрос 4 «б»). Повтор отмены отменённого —
     * не ошибка: человек нажал второй раз, документ уже такой, какой он хочет.
     */
    public void cancel() {
        if (moveStage != null) throw new IllegalStateException("Откройте документ перемещения");
        if (status == DocumentStatus.DONE) {
            throw new IllegalStateException(
                    "Выполненный документ сразу не отменяют: сначала «Отменить проводку» — "
                            + "остаток снимется, документ станет черновиком");
        }
        this.status = DocumentStatus.CANCELLED;
    }

    /**
     * «Отменить проводку» (задача 0360): выполненный документ снова черновик.
     *
     * <p>Встречные движения пишет {@code StockDocumentService} той же
     * транзакцией — сущность про журнал не знает, как и при проведении.
     * Удалённый документ (0367) уже снят встречным движением удаления:
     * отменять у него проводку значило бы снять остаток второй раз.
     */
    public void unpost() {
        if (status != DocumentStatus.DONE) {
            throw new IllegalStateException(status == DocumentStatus.DRAFT
                    ? "Документ — черновик: отменять проводку нечего"
                    : "Документ отменён: отменять проводку нечего");
        }
        if (deletedAt != null) {
            throw new IllegalStateException("Документ удалён: его движения уже сняты, отменять проводку нечего");
        }
        this.status = DocumentStatus.DRAFT;
        this.completedAt = null;
    }

    public boolean isDraft() {
        return status == DocumentStatus.DRAFT;
    }

    /**
     * Почему документ нельзя удалить; {@code null} — можно. <b>Единственное
     * место правила</b> «что удаляется» (решение владельца 23.10.2026, задача
     * 0367, п. 3: поступление, списание, перемещение — выполненные и ещё
     * не удалённые). Его спрашивают все три поверхности: отказ сервиса
     * ({@link #requireDeletable}), кнопка в «Движении товара»
     * ({@code PartHistoryService}) и кнопка в «Перевозках»
     * ({@code MoveJournalService}) — две последние через {@link #isDeletable},
     * по полям строки запроса. Своя копия условия на любой из них разошлась бы
     * с остальными на первом новом виде документа.
     *
     * <p>Возврат и пересчёт не удаляются: возврат ведёт деньги и состав
     * сделки, пересчёт — свои корректировки, и встречное движение остатка
     * их не отменяет. Черновик не удаляют, а отменяют — остатка он не двигал.
     *
     * <p>Слова — для человека: отказ уходит 409, и по нему он должен понять,
     * что делать вместо.
     */
    static String refusalOf(DocumentType type, DocumentStatus status, boolean deleted) {
        if (type != DocumentType.INTAKE && type != DocumentType.WRITE_OFF
                && type != DocumentType.MOVE) {
            return "Удалить можно поступление, списание или перемещение — этот документ не из них";
        }
        if (status == DocumentStatus.DRAFT) {
            return "Документ ещё не выполнен: остатка он не двигал, его отменяют, а не удаляют";
        }
        if (status != DocumentStatus.DONE) {
            return "Документ отменён: удалять нечего";
        }
        if (deleted) {
            return "Документ уже удалён";
        }
        return null;
    }

    /**
     * То же правило по полям строки запроса — для лент, а не сущности.
     * Движение без документа (перенос, продажа, перестановка) удалять нечем.
     */
    public static boolean isDeletable(String docType, String status, boolean deleted) {
        if (docType == null || status == null) {
            return false;
        }
        return refusalOf(DocumentType.valueOf(docType), DocumentStatus.valueOf(status), deleted) == null;
    }

    /**
     * Отказ словами, если документ этого вида и состояния не удаляется.
     * Удалённый сюда не доходит: повтор удаления — не отказ, а итог первого
     * (см. сервис), поэтому отметка здесь не учитывается.
     */
    public void requireDeletable() {
        String refusal = refusalOf(docType, status, false);
        if (refusal != null) {
            throw new IllegalStateException(refusal);
        }
    }

    /**
     * Отметка «Удалён». Встречные движения пишет сервис через
     * {@code StockLedger} той же транзакцией — сущность про журнал не знает.
     *
     * <p>«Удалённым бывает только выполненный» схема не держит (сторож
     * совместимости отбил бы CHECK на старую колонку, {@code tenant/098}) —
     * держит эта проверка.
     */
    public void markDeleted(Instant when, Long by) {
        String refusal = refusalOf(docType, status, deletedAt != null);
        if (refusal != null) {
            throw new IllegalStateException(refusal);
        }
        if (by == null) {
            // Автор обязателен вместе с моментом (stock_document_deleted_ck):
            // «кто удалил» — ровно тот вопрос, ради которого отметку читают.
            throw new IllegalStateException("Удаление без вошедшего сотрудника не записать");
        }
        this.deletedAt = when;
        this.deletedBy = by;
    }

    public boolean isDeleted() {
        return deletedAt != null;
    }

    public Instant getDeletedAt() {
        return deletedAt;
    }

    public Long getDeletedBy() {
        return deletedBy;
    }

    private void requireDraft(String action) {
        if (moveStage != null) throw new IllegalStateException("Откройте документ перемещения");
        if (status != DocumentStatus.DRAFT) {
            // Словом, а не кодом статуса: отказ уходит человеку как есть.
            throw new IllegalStateException("Нельзя %s: документ %s".formatted(action,
                    status == DocumentStatus.DONE ? "уже выполнен" : "отменён"));
        }
    }

    private static Long requireWarehouse(Long warehouseId) {
        if (warehouseId == null) {
            throw new IllegalArgumentException("Складской документ без склада бессмыслен");
        }
        return warehouseId;
    }

    // ---------- доступ ----------

    public Long getId() {
        return id;
    }

    public Long getNumber() {
        return number;
    }

    public DocumentType getDocType() {
        return docType;
    }

    public DocumentStatus getStatus() {
        return status;
    }

    public Long getWarehouseId() {
        return warehouseId;
    }

    public Long getToWarehouseId() {
        return toWarehouseId;
    }

    public Long getSupplyId() {
        return supplyId;
    }

    public String getClientRequestId() {
        return clientRequestId;
    }

    public void setClientRequestId(String clientRequestId) {
        this.clientRequestId = clientRequestId;
    }

    public String getNote() {
        return note;
    }

    public void setNote(String note) {
        this.note = note;
    }

    public Long getCreatedBy() {
        return createdBy;
    }

    public void setCreatedBy(Long createdBy) {
        this.createdBy = createdBy;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getCompletedAt() {
        return completedAt;
    }

    public List<StockDocumentLine> getLines() {
        return List.copyOf(lines);
    }

    public enum DocumentType {
        INTAKE,
        MOVE,
        WRITE_OFF,
        RETURN,
        INVENTORY
    }

    public enum DocumentStatus {
        DRAFT,
        DONE,
        CANCELLED
    }

    /**
     * Момент последней правки. До 4 августа 2026 его ставил триггер
     * {@code touch_updated_at}; теперь — приложение, как и всё остальное.
     *
     * <p>{@code @PreUpdate}, а не присваивание в каждом сеттере: полей
     * у сущности десятки, и забыть один из них — вопрос времени.
     */
    @Column(name = "updated_at", insertable = false)
    private java.time.Instant updatedAt;

    @jakarta.persistence.PreUpdate
    void touchUpdatedAt() {
        this.updatedAt = java.time.Instant.now();
    }

    public java.time.Instant getUpdatedAt() {
        return updatedAt;
    }

}
