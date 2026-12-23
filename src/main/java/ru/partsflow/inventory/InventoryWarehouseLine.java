package ru.partsflow.inventory;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import java.math.BigDecimal;

/** Строка одного общего документа: склад обязателен и не выводится из порядка строк. */
@Entity
@Table(name = "inventory_warehouse_line")
public class InventoryWarehouseLine extends InventoryCountLine {
    @Column(name = "warehouse_id", nullable = false)
    private Long warehouseId;

    protected InventoryWarehouseLine() {
    }

    InventoryWarehouseLine(Long partId, BigDecimal qtyExpected, Long cellId, Long warehouseId) {
        super(partId, qtyExpected, cellId);
        if (warehouseId == null) {
            throw new IllegalArgumentException("Выберите склад строки общего пересчёта");
        }
        this.warehouseId = warehouseId;
    }

    @Override
    public Long getWarehouseId() {
        return warehouseId;
    }
}
