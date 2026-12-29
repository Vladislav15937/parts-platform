package ru.partsflow.sales;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.math.BigDecimal;

/**
 * Позиция сделки.
 *
 * <p>Себестоимость фиксируется снимком в момент выдачи: переоценка донора
 * задним числом не должна переписывать прибыль прошлых месяцев.
 */
@Entity
@Table(name = "deal_item")
public class DealItem {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "part_id", nullable = false)
    private Long partId;

    @Column(nullable = false)
    private BigDecimal quantity = BigDecimal.ONE;

    @Column(nullable = false)
    private BigDecimal price;

    @Column(nullable = false)
    private BigDecimal discount = BigDecimal.ZERO;

    /** Склад, с которого уйдёт именно эта позиция. */
    @Column(name = "warehouse_id")
    private Long warehouseId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private DealItemStatus status = DealItemStatus.RESERVED;

    @Column(name = "cost_price_snapshot")
    private BigDecimal costPriceSnapshot;

    /**
     * Позиция родилась предзаказом (задача 0260). Ставится в {@link #markPreorder}
     * и после прихода не снимается: приход превращает {@code PREORDER} в обычный
     * {@code RESERVED}, а срок, названный клиенту, от этого не меняется — по нему
     * {@link PreorderExpiryService} отличает такую позицию от обычного резерва,
     * который снимается только руками.
     */
    @Column(name = "from_preorder", nullable = false)
    private boolean fromPreorder;

    protected DealItem() {
    }

    DealItem(Long partId, BigDecimal quantity, BigDecimal price, Long warehouseId) {
        if (quantity == null || quantity.signum() <= 0) {
            throw new IllegalArgumentException("Количество в позиции должно быть больше нуля");
        }
        if (price == null || price.signum() < 0) {
            throw new IllegalArgumentException("Цена не может быть отрицательной");
        }
        this.partId = partId;
        this.quantity = quantity;
        this.price = price;
        this.warehouseId = warehouseId;
    }

    public BigDecimal lineTotal() {
        return price.multiply(quantity).subtract(discount);
    }

    void issue() {
        if (status == DealItemStatus.RESERVED) {
            status = DealItemStatus.ISSUED;
        }
    }

    void cancel() {
        // Черновая отменяется наравне с зарезервированной: склад под неё
        // ничего не откладывал, но в документе она есть, и оставить её
        // висеть значит показать отменённый заказ живым.
        if (status == DealItemStatus.RESERVED || status == DealItemStatus.DRAFT
                || status == DealItemStatus.PREORDER || status == DealItemStatus.IN_TRANSIT) {
            status = DealItemStatus.CANCELLED;
        }
    }

    /**
     * Отмечает, что склад под позицию ничего не отложил.
     *
     * <p>Зовётся, когда заказ с площадки записан, но обеспечить его нечем.
     */
    void markUnreserved() {
        status = DealItemStatus.DRAFT;
    }

    /**
     * Позиция отложена под клиента из ожидаемой поставки: склад ничего не
     * откладывал, деталь придёт. См. {@link DealItemStatus#PREORDER}.
     */
    void markPreorder() {
        status = DealItemStatus.PREORDER;
        fromPreorder = true;
    }

    /**
     * Поставка принята и резерв на складе поставлен: предзаказ становится
     * обычным резервом. Склад пишется фактический — тот, где деталь легла,
     * а не обещанный при оформлении.
     */
    void confirmPreorder(Long actualWarehouseId) {
        if (status != DealItemStatus.PREORDER) {
            throw new IllegalStateException(
                    "Превратить в резерв можно только предзаказ, а позиция в состоянии " + status);
        }
        this.warehouseId = actualWarehouseId;
        this.status = DealItemStatus.RESERVED;
    }

    void updateReturnStatus(BigDecimal remaining) {
        if (status != DealItemStatus.ISSUED && status != DealItemStatus.RETURNED) {
            throw new IllegalStateException("Вернуть можно только выданное");
        }
        status = remaining.signum() > 0 ? DealItemStatus.ISSUED : DealItemStatus.RETURNED;
    }

    /**
     * Себестоимость запоминается один раз — в момент выдачи. Повторный вызов
     * молча игнорируется: перезапись означала бы ровно ту переоценку задним
     * числом, от которой снимок и защищает.
     */
    void captureCost(BigDecimal costPrice) {
        if (costPriceSnapshot == null) {
            costPriceSnapshot = costPrice;
        }
    }

    public Long getId() {
        return id;
    }

    public boolean isFromPreorder() {
        return fromPreorder;
    }

    /** Предзаказ до прихода либо резерв, в который его превратил приход, и он ещё открыт. */
    boolean isOpenPreorderBorn() {
        return status == DealItemStatus.PREORDER
                || ((status == DealItemStatus.RESERVED || status == DealItemStatus.IN_TRANSIT) && fromPreorder);
    }

    public Long getPartId() {
        return partId;
    }

    public BigDecimal getQuantity() {
        return quantity;
    }

    public BigDecimal getPrice() {
        return price;
    }

    public BigDecimal getDiscount() {
        return discount;
    }

    public void setDiscount(BigDecimal discount) {
        this.discount = discount == null ? BigDecimal.ZERO : discount;
    }

    public Long getWarehouseId() {
        return warehouseId;
    }

    public DealItemStatus getStatus() {
        return status;
    }

    public BigDecimal getCostPriceSnapshot() {
        return costPriceSnapshot;
    }
}
