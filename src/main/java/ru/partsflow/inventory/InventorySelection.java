package ru.partsflow.inventory;

import java.util.Objects;
import java.util.Set;

/** Исходные условия и серверная подпись-снимок; строки пересчёта их не восстанавливают. */
public record InventorySelection(int version, Mode mode, Long cellId,
                                 Integer zone, Integer row, Integer section, Integer shelf,
                                 Long partNameId, String sideFr, String sideLr, String wheelKind,
                                 String description) {
    public enum Mode { LOCATION, PARTS, WHEELS }

    public InventorySelection {
        version = 1;
        mode = mode == null ? Mode.LOCATION : mode;
        Integer[] address = {zone, row, section, shelf};
        for (int i = 0; i < address.length; i++) {
            if (address[i] != null && (address[i] < 0 || address[i] > 99)) {
                throw new IllegalArgumentException("Части адреса — целые числа от 0 до 99");
            }
            if (i > 0 && address[i] != null && address[i - 1] == null) {
                throw new IllegalArgumentException("Выберите предыдущую часть адреса");
            }
        }
        if (cellId != null && (cellId < 0 || zone != null)) {
            throw new IllegalArgumentException("Выберите либо ячейку, либо части адреса");
        }
        if (sideFr != null && !Set.of("FRONT", "REAR").contains(sideFr)) {
            throw new IllegalArgumentException("Расположение — переднее или заднее");
        }
        if (sideLr != null && !Set.of("LEFT", "RIGHT").contains(sideLr)) {
            throw new IllegalArgumentException("Расположение — левое или правое");
        }
        if (wheelKind != null && !Set.of("TYRE", "DISC", "ASSEMBLY").contains(wheelKind)) {
            throw new IllegalArgumentException("Выберите шину, диск или колесо");
        }
        if ((mode != Mode.LOCATION && (cellId != null || zone != null))
                || (mode != Mode.PARTS && (partNameId != null || sideFr != null || sideLr != null))
                || (mode != Mode.WHEELS && wheelKind != null)) {
            throw new IllegalArgumentException("Условия относятся к разным типам инвентаризации");
        }
    }

    static InventorySelection location(Long cellId) {
        return new InventorySelection(1, Mode.LOCATION, cellId, null, null, null, null,
                null, null, null, null, null);
    }

    InventorySelection withCell(Long requested) {
        if (requested == null) return this;
        if (cellId != null && !Objects.equals(cellId, requested)) {
            throw new IllegalArgumentException("Указаны разные ячейки пересчёта");
        }
        return new InventorySelection(1, mode, requested, zone, row, section, shelf,
                partNameId, sideFr, sideLr, wheelKind, description);
    }

    InventorySelection described(String words) {
        return new InventorySelection(1, mode, cellId, zone, row, section, shelf,
                partNameId, sideFr, sideLr, wheelKind, words);
    }

    boolean sameConditions(InventorySelection other) {
        return described(null).equals(other.described(null));
    }
}
