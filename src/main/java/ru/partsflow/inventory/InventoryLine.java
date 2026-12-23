package ru.partsflow.inventory;

import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import java.math.BigDecimal;

/** Прежняя одиночная строка: таблица и UNIQUE остаются неизменными. */
@Entity
@Table(name = "inventory_line")
public class InventoryLine extends InventoryCountLine {
    protected InventoryLine() {
    }

    InventoryLine(Long partId, BigDecimal qtyExpected, Long cellId) {
        super(partId, qtyExpected, cellId);
    }

    @Override
    public Long getWarehouseId() {
        return null;
    }
}
