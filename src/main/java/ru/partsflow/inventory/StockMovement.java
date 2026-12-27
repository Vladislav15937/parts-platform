package ru.partsflow.inventory;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.math.BigDecimal;
import java.time.Instant;

/**
 * Движение товара — неизменяемый факт.
 *
 * <p>Остаток есть сумма движений; {@code part.qty_on_hand} — лишь кэш.
 * С изменяемым полем «количество» любое расхождение (инвентаризация, возврат,
 * отмена сделки, ошибка сотрудника) неразбираемо задним числом: видно только
 * текущее значение и неизвестно, как оно таким стало. Для разборок, которые
 * покупают систему в том числе от воровства, это принципиально.
 *
 * <p>Правки и удаления запрещены триггером в БД. Исправление — только
 * компенсирующим движением.
 */
@org.hibernate.annotations.Immutable
@Entity
@Table(name = "stock_movement")
public class StockMovement {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "part_id", nullable = false)
    private Long partId;

    @Enumerated(EnumType.STRING)
    @Column(name = "movement_type", nullable = false)
    private MovementType movementType;

    /**
     * Со знаком: приход положительный, расход отрицательный.
     * Исключение — {@link MovementType#MOVE}: там это перемещаемое количество,
     * всегда положительное, см. {@link #move}.
     */
    @Column(name = "qty_delta", nullable = false)
    private BigDecimal qtyDelta;

    /**
     * Склады-источник и приёмник. Именно по ним триггер раскладывает остаток
     * в {@code part_stock}: приход указывает только {@code to}, расход только
     * {@code from}, перемещение — оба.
     */
    @Column(name = "from_warehouse_id")
    private Long fromWarehouseId;

    @Column(name = "to_warehouse_id")
    private Long toWarehouseId;

    @Column(name = "from_cell_id")
    private Long fromCellId;

    @Column(name = "to_cell_id")
    private Long toCellId;

    /** Документ, проведение которого породило движение. */
    @Column(name = "document_id")
    private Long documentId;

    @Column(name = "ref_type")
    private String refType;

    @Column(name = "ref_id")
    private Long refId;

    private String reason;

    @Column(name = "created_by")
    private Long createdBy;

    @Column(name = "created_at", insertable = false, updatable = false)
    private Instant createdAt;

    protected StockMovement() {
    }

    public StockMovement(Long partId, MovementType movementType, BigDecimal qtyDelta) {
        this.partId = partId;
        this.movementType = movementType;
        this.qtyDelta = qtyDelta;
    }

    public static StockMovement intake(Long partId, BigDecimal quantity,
                                       Long toWarehouseId, Long toCellId) {
        StockMovement movement = new StockMovement(partId, MovementType.INTAKE, quantity);
        movement.toWarehouseId = toWarehouseId;
        movement.toCellId = toCellId;
        return movement;
    }

    public static StockMovement sale(Long partId, BigDecimal quantity,
                                     Long fromWarehouseId, Long dealId) {
        StockMovement movement = new StockMovement(partId, MovementType.SALE, quantity.negate());
        movement.fromWarehouseId = fromWarehouseId;
        movement.refType = "DEAL";
        movement.refId = dealId;
        return movement;
    }

    /**
     * Корректировка по инвентаризации.
     *
     * <p>Знак задаёт направление: минус — недостача, плюс — излишек. Сторона
     * склада выбирается по знаку, потому что триггер остатка смотрит не на знак,
     * а на пару складов: расход идёт по {@code from}, приход по {@code to}.
     *
     * @param delta расхождение, отличное от нуля — сошедшуюся позицию
     *              корректировать нечем, и БД такое движение отвергнет
     */
    public static StockMovement inventoryAdjust(Long partId, BigDecimal delta, Long warehouseId,
                                                Long sessionId) {
        if (delta == null || delta.signum() == 0) {
            throw new IllegalArgumentException(
                    "Корректировка на ноль бессмысленна: позиция сошлась");
        }
        StockMovement movement =
                new StockMovement(partId, MovementType.INVENTORY_ADJUST, delta);
        // Ссылка на сессию обязательна: у продажи в журнале стоит сделка,
        // у возврата — возврат, у списания и перевозки — документ, а недостача
        // до этого не объяснялась ничем. «Куда делась деталь» спрашивают
        // именно про неё, и ответ «остаток уменьшился на два» без указания
        // пересчёта не отвечает ни на что.
        movement.refType = "INVENTORY";
        movement.refId = sessionId;
        if (delta.signum() < 0) {
            movement.fromWarehouseId = warehouseId;
        } else {
            movement.toWarehouseId = warehouseId;
        }
        return movement;
    }

    /**
     * Списание: бой, недостача, разукомплектация.
     *
     * <p>Отдельный тип, а не продажа с нулевой ценой: списанное не должно
     * попадать в выручку и в отчёты по менеджерам.
     */
    public static StockMovement writeOff(Long partId, BigDecimal quantity, Long fromWarehouseId) {
        StockMovement movement =
                new StockMovement(partId, MovementType.WRITE_OFF, quantity.abs().negate());
        movement.fromWarehouseId = fromWarehouseId;
        return movement;
    }

    /**
     * Возврат от клиента.
     *
     * <p>Ссылается на документ возврата, а не на сделку: склад возврата не
     * обязан совпадать со складом выдачи, и по журналу должно быть видно,
     * каким документом деталь вернулась.
     */
    public static StockMovement returned(Long partId, BigDecimal quantity,
                                        Long toWarehouseId, Long returnId) {
        StockMovement movement = new StockMovement(partId, MovementType.RETURN, quantity.abs());
        movement.toWarehouseId = toWarehouseId;
        movement.refType = "RETURN";
        movement.refId = returnId;
        return movement;
    }

    /**
     * Перемещение между складами.
     *
     * <p>Здесь {@code qtyDelta} — перемещаемое количество, положительное:
     * знак не несёт смысла, потому что для одного склада это расход, а для
     * другого приход. Триггер смотрит не на знак, а на пару складов, и общий
     * остаток по детали в итоге не меняется.
     */
    static StockMovement shipment(Long part, Long warehouse, BigDecimal qty, Long document, boolean receipt) {
        StockMovement m = new StockMovement(part, receipt ? MovementType.MOVE_IN : MovementType.MOVE_OUT,
                receipt ? qty : qty.negate());
        if (receipt) m.toWarehouseId = warehouse;
        else m.fromWarehouseId = warehouse;
        m.documentId = document;
        return m;
    }

    public static StockMovement move(Long partId, BigDecimal quantity,
                                     Long fromWarehouseId, Long toWarehouseId, Long toCellId) {
        if (fromWarehouseId.equals(toWarehouseId)) {
            throw new IllegalArgumentException("Перемещение на тот же склад бессмысленно");
        }
        StockMovement movement = new StockMovement(partId, MovementType.MOVE, quantity.abs());
        movement.fromWarehouseId = fromWarehouseId;
        movement.toWarehouseId = toWarehouseId;
        movement.toCellId = toCellId;
        return movement;
    }

    /**
     * Перестановка на другую полку того же склада.
     *
     * <p>Остаток не меняется — меняется адрес, — поэтому {@code qty_delta}
     * ноль. Схема такое движение разрешает прямо и с самого начала:
     * {@code CHECK (qty_delta <> 0 OR movement_type = 'MOVE')}, и перекладка
     * со стеллажа на стеллаж — ровно тот случай, ради которого оговорка
     * в ней стоит.
     *
     * <p><b>Отдельным методом, а не {@link #move} с одинаковыми складами.</b>
     * Тот отбивает совпадение намеренно: «перевезти на тот же склад» —
     * это опечатка в документе перевозки, и снять там проверку значило бы
     * молча разрешить её всем вызывающим. Операции разные, и имена у них
     * разные: перевозка меняет склад, перестановка — полку.
     *
     * <p>Идёт она через {@link StockLedger}, как и всё остальное, что трогает
     * {@code part_stock}: след «деталь ушла с А-01-1 на А-02-1» обязан быть
     * в журнале склада — его и спрашивают, когда деталь не нашли на полке.
     *
     * @param fromCellId прежняя полка; {@code null} — «адреса не было»
     * @param toCellId   новая; {@code null} — «без адреса», это снятие
     */
    public static StockMovement reshelve(Long partId, Long warehouseId,
                                         Long fromCellId, Long toCellId) {
        StockMovement movement = new StockMovement(partId, MovementType.MOVE, BigDecimal.ZERO);
        movement.fromWarehouseId = warehouseId;
        movement.toWarehouseId = warehouseId;
        movement.fromCellId = fromCellId;
        movement.toCellId = toCellId;
        return movement;
    }

    /**
     * Ссылка встречного движения удаления документа (задача 0367): по ней
     * лента позиции отличает «пришло поступлением» от «снято удалением того же
     * поступления», а ответ на повтор удаления пересчитывает, сколько снято.
     */
    public static final String DOCUMENT_DELETED = "DOCUMENT_DELETED";

    /**
     * Встречное движение удаления выполненного документа.
     *
     * <p><b>Тот же вид, что у исходного, обратного направления.</b> Поступление
     * снимается движением {@code INTAKE} с минусом со своего склада, списание
     * возвращается {@code WRITE_OFF} с плюсом на свой, перемещение едет
     * {@code MOVE} обратно. Так сумма журнала по виду — то, что читают
     * «Поступило» и «Списано» в отчётах и «сколько осталось принять»
     * у ожидаемой позиции, — означает «сколько поступило и не удалено».
     * Отдельного вида схема не знает ({@code stock_movement_type_ck}),
     * а корректировка пересчёта сказала бы «недостача», которой не было.
     *
     * <p>Исходное движение не трогается: журнал неизменяем, и «пришло, потом
     * документ удалили» остаётся видно обоими движениями.
     *
     * @param quantity сколько реально снято или возвращено, больше нуля
     */
    public static StockMovement reversal(Long partId, MovementType type, BigDecimal quantity,
                                         Long fromWarehouseId, Long toWarehouseId,
                                         Long documentId) {
        return reversal(partId, type, quantity, fromWarehouseId, toWarehouseId, documentId,
                DOCUMENT_DELETED, "Удаление документа");
    }

    /**
     * Ссылка встречного движения «Отменить проводку» (задача 0360): документ
     * не удалён, а снова черновик, и при следующем проведении напишет приход
     * заново. Своя ссылка, а не {@link #DOCUMENT_DELETED}: итог удаления
     * суммирует встречные движения документа по ссылке, и отменённая раньше
     * проводка посчиталась бы снятым при удалении.
     */
    public static final String DOCUMENT_UNPOSTED = "DOCUMENT_UNPOSTED";

    /** Встречное движение с заданной ссылкой: удаление документа или отмена проводки. */
    public static StockMovement reversal(Long partId, MovementType type, BigDecimal quantity,
                                         Long fromWarehouseId, Long toWarehouseId,
                                         Long documentId, String refType, String reason) {
        BigDecimal delta = switch (type) {
            case INTAKE -> quantity.abs().negate();
            case WRITE_OFF, MOVE -> quantity.abs();
            default -> throw new IllegalArgumentException(
                    "Встречное движение удаления бывает у поступления, списания и перемещения");
        };
        StockMovement movement = new StockMovement(partId, type, delta);
        movement.fromWarehouseId = fromWarehouseId;
        movement.toWarehouseId = toWarehouseId;
        movement.documentId = documentId;
        movement.refType = refType;
        movement.refId = documentId;
        movement.reason = reason;
        return movement;
    }

    /** Встречное движение — удаления документа или отмены проводки, а не обычное. */
    public boolean isReversal() {
        return DOCUMENT_DELETED.equals(refType) || DOCUMENT_UNPOSTED.equals(refType);
    }

    /** Перестановка на полку того же склада — движение без остатка. */
    public boolean isReshelve() {
        return movementType == MovementType.MOVE
                && fromWarehouseId != null
                && fromWarehouseId.equals(toWarehouseId);
    }

    public Long getId() {
        return id;
    }

    public Long getPartId() {
        return partId;
    }

    public MovementType getMovementType() {
        return movementType;
    }

    public BigDecimal getQtyDelta() {
        return qtyDelta;
    }

    public Long getFromWarehouseId() {
        return fromWarehouseId;
    }

    public Long getToWarehouseId() {
        return toWarehouseId;
    }

    public Long getDocumentId() {
        return documentId;
    }

    public void setDocumentId(Long documentId) {
        this.documentId = documentId;
    }

    public Long getFromCellId() {
        return fromCellId;
    }

    public void setFromCellId(Long fromCellId) {
        this.fromCellId = fromCellId;
    }

    public Long getToCellId() {
        return toCellId;
    }

    public void setToCellId(Long toCellId) {
        this.toCellId = toCellId;
    }

    public String getRefType() {
        return refType;
    }

    public Long getRefId() {
        return refId;
    }

    public String getReason() {
        return reason;
    }

    public void setReason(String reason) {
        this.reason = reason;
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
}
