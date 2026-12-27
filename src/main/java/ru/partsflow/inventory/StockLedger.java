package ru.partsflow.inventory;

import jakarta.persistence.EntityManager;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.List;

/**
 * Единственный путь движения на склад: запись в журнал и её применение.
 *
 * <p>Остаток — агрегат журнала {@code stock_movement}. Раскладка по складам
 * ({@code part_stock}), общий остаток ({@code part.qty_on_hand}) и статус
 * карточки — кэш, который обязан меняться той же транзакцией, что и движение.
 * Разъехавшись, они дают склад, которого нет: документ проведён, а на полке
 * ничего.
 *
 * <p>До 3 августа 2026 кэш вёл триггер {@code stock_movement_apply}. Логика
 * переехала сюда по правилу «логика в Java, база хранит данные и связи»; тело
 * перенесено дословно, включая порядок шагов и условия статуса.
 *
 * <p><b>Чем платим.</b> Триггер нельзя было обойти: движение, вставленное
 * откуда угодно, применялось. Теперь применяет вызвавший, и путь мимо этого
 * класса оставит журнал и кэш разошедшимися. Ловится это тремя способами:
 * писателей движений немного и они перечислены в
 * {@code docs/triggers-to-java.md}; сверка {@code v_stock_discrepancy}
 * сравнивает кэш с журналом и обязана быть пустой; и
 * {@code StockLedgerTest} проверяет каждый вид движения.
 *
 * <p><b>Запросы идут через {@code EntityManager}, а не через
 * {@code JdbcTemplate}.</b> Hibernate перед нативным запросом сбрасывает
 * отложенные записи сессии; движение, сохранённое репозиторием и ещё
 * не отправленное, иначе не попало бы в базу к моменту пересчёта. Та же
 * причина, что и в {@link StockReservationRepository}.
 */
@Service
public class StockLedger {

    private final StockMovementRepository movements;
    private final EntityManager entityManager;
    private final PartChangeLog partChanges;
    private final StockNaming naming;

    public StockLedger(StockMovementRepository movements,
                       EntityManager entityManager,
                       PartChangeLog partChanges,
                       StockNaming naming) {
        this.movements = movements;
        this.entityManager = entityManager;
        this.partChanges = partChanges;
        this.naming = naming;
    }

    /**
     * Записывает движение и применяет его к остатку.
     *
     * <p>Вызывающий обязан быть в транзакции: журнал и кэш расходиться
     * не должны ни на мгновение.
     */
    public StockMovement record(StockMovement movement) {
        // Автор проставляется здесь, а не у каждого вызывающего: движение
        // пишут приёмка, продажа, возврат, пересчёт, списание и перевозка,
        // и забыть подписать можно в любом из них — а спрашивают журнал
        // ровно тогда, когда ищут, кто унёс деталь. Пусто — фоновая задача
        // или перенос: вошедшего там нет и быть не может.
        if (movement.getCreatedBy() == null) {
            movement.setCreatedBy(ru.partsflow.platform.security.CurrentUser.memberId());
        }
        StockMovement saved = movements.saveAndFlush(movement);
        apply(saved);
        restoreOnReceipt(saved);
        // Остаток и статус уехали в прайс — площадке надо сообщить.
        partChanges.changed(saved.getPartId());
        return saved;
    }

    /** Проведённый приход возвращает архивную позицию в работу (native R2). */
    private void restoreOnReceipt(StockMovement movement) {
        if (movement.getMovementType() != MovementType.INTAKE
                || movement.getFromWarehouseId() != null
                || movement.getToWarehouseId() == null
                || movement.getQtyDelta().signum() <= 0) {
            return;
        }
        // applyToPart уже обновил и запер part до конца той же транзакции.
        // Сохраняем порядок stock → part; обратный порядок дал бы deadlock.
        // refresh нужен для ранее загруженной JPA-карточки: native UPDATE
        // уже пересчитал статус/остаток, их нельзя затереть старой сущностью.
        Part part = entityManager.find(Part.class, movement.getPartId());
        entityManager.refresh(part);
        if (part.isArchived()) {
            part.archive(false);
            part.touchedBy(movement.getCreatedBy());
            // Слушатель пишет прежнюю неизменяемую историю; отказ любого
            // следующего шага откатывает её вместе с движением и outbox.
            entityManager.flush();
        }
    }

    /**
     * Встречное движение удаления выполненного документа (задача 0367):
     * снимает со склада {@code fromWarehouseId} не больше свободного
     * и пишет движение ровно на снятое.
     *
     * <p><b>Снимается только свободное, и это одна инструкция.</b> Решение
     * владельца 23.10.2026 (tasks/0367, п. 2): проданное или отложенное
     * остаётся на складе, а сколько не снято, называется человеку. «Прочитать
     * свободное, вычесть, записать» отдало бы отложенную деталь второй раз —
     * между чтением и записью встанет продавец с резервом. Поэтому сколько
     * снять, считает сама инструкция под блокировкой строки раскладки
     * ({@code FOR UPDATE} во вложенном запросе перечитывает строку после
     * чужой фиксации), и условие «есть что снять» стоит в её {@code WHERE};
     * снятое возвращается {@code RETURNING}. Движение пишется после —
     * на то количество, которое инструкция сняла, а не на запрошенное.
     *
     * @param fromWarehouseId откуда снять; {@code null} — снимать нечего,
     *                        движение только приходное (удалённое списание
     *                        возвращает списанное целиком)
     * @param toWarehouseId   куда положить снятое; {@code null} — никуда
     *                        (удалённое поступление)
     * @return сколько снято (или возвращено); ноль — движение не записано
     */
    public BigDecimal reverse(Long partId, MovementType type, BigDecimal wanted,
                              Long fromWarehouseId, Long toWarehouseId, Long documentId) {
        return reverse(partId, type, wanted, fromWarehouseId, toWarehouseId, documentId,
                StockMovement.DOCUMENT_DELETED, "Удаление документа");
    }

    /**
     * То же встречное движение с заданной ссылкой — для «Отменить проводку»
     * (задача 0360, {@link StockMovement#DOCUMENT_UNPOSTED}). Снимается так же
     * только свободное и одной инструкцией; хватило ли, решает вызывающий
     * по возвращённому числу — отмена проводки частичной не бывает.
     */
    public BigDecimal reverse(Long partId, MovementType type, BigDecimal wanted,
                              Long fromWarehouseId, Long toWarehouseId, Long documentId,
                              String refType, String reason) {
        BigDecimal taken = wanted;
        if (fromWarehouseId != null) {
            @SuppressWarnings("unchecked")
            List<Object> rows = entityManager.createNativeQuery("""
                            UPDATE part_stock s
                               SET qty = s.qty - t.take, updated_at = now()
                              FROM (SELECT part_id, warehouse_id,
                                           least(CAST(:wanted AS numeric), qty - qty_reserved) AS take
                                      FROM part_stock
                                     WHERE part_id = :part AND warehouse_id = :warehouse
                                       FOR UPDATE) t
                             WHERE s.part_id = t.part_id AND s.warehouse_id = t.warehouse_id
                               AND t.take > 0
                            RETURNING t.take""")
                    .setParameter("wanted", wanted)
                    .setParameter("part", partId)
                    .setParameter("warehouse", fromWarehouseId)
                    .getResultList();
            taken = rows.isEmpty() ? BigDecimal.ZERO : (BigDecimal) rows.get(0);
            if (taken.signum() <= 0) {
                return BigDecimal.ZERO;
            }
        }

        StockMovement movement = StockMovement.reversal(
                partId, type, taken, fromWarehouseId, toWarehouseId, documentId, refType, reason);
        if (movement.getCreatedBy() == null) {
            movement.setCreatedBy(ru.partsflow.platform.security.CurrentUser.memberId());
        }
        StockMovement saved = movements.saveAndFlush(movement);
        if (toWarehouseId != null) {
            putTo(saved);
        }
        applyToPartAfterReversal(saved);
        partChanges.changed(saved.getPartId());
        return taken;
    }

    /** В пути товар ещё не доступен для продажи и не входит в физический остаток. */
    public void transit(StockDocument doc, StockDocumentLine line, boolean receipt) {
        int changed = entityManager.createNativeQuery(receipt ? """
            UPDATE part_stock SET qty_in_transit=qty_in_transit-:qty, updated_at=now()
             WHERE part_id=:part AND warehouse_id=:dest AND qty_in_transit>=:qty
            """ : """
            INSERT INTO part_stock(part_id,warehouse_id,qty,qty_in_transit)
            VALUES (:part,:dest,0,:qty)
            ON CONFLICT(part_id,warehouse_id) DO UPDATE
               SET qty_in_transit=part_stock.qty_in_transit+:qty, updated_at=now()
            """).setParameter("part",line.getPartId()).setParameter("dest",doc.getToWarehouseId())
                .setParameter("qty",line.getQty()).executeUpdate();
        if (changed != 1) throw new IllegalStateException("Количество в пути изменилось");
        record(StockMovement.shipment(line.getPartId(), receipt ? doc.getToWarehouseId() : doc.getWarehouseId(),
                line.getQty(), doc.getId(), receipt));
    }

    /** Пачка движений одной транзакцией: приёмка и проведение документа. */
    public List<StockMovement> record(List<StockMovement> batch) {
        return batch.stream().map(this::record).toList();
    }

    /**
     * Применяет движение: сначала списание со склада-источника, потом приход
     * на склад-приёмник, потом пересчёт карточки.
     *
     * <p>Порядок обязателен. Перемещение между складами — это одно движение
     * с обоими складами, и, поменяв шаги местами, мы на мгновение удвоим
     * остаток; а списание, выполненное после прихода, скроет нехватку.
     */
    private void apply(StockMovement movement) {
        if (movement.isReshelve()) {
            reshelve(movement);
            return;
        }

        if (movement.getFromWarehouseId() != null) {
            // Условие «хватает свободного» стоит в WHERE, а не проверяется
            // раньше отдельным чтением: между чтением и записью встаёт второй
            // кладовщик, и одну и ту же деталь списывают дважды. Вызывающие
            // проверяют остаток заранее ради внятного текста, но сторожем
            // остаётся эта инструкция — то же правило, что у резерва
            // в StockReservationRepository.
            //
            // Свободный, а не общий: уронив qty ниже qty_reserved, мы обещали
            // бы покупателю деталь, которой уже нет. Оба неравенства стоят
            // и в схеме (part_stock_qty_ck, part_stock_reserved_ck), но
            // нарушение схемы приезжает наружу пятисоткой, которую
            // офлайн-очередь повторяет вечно.
            int updated = entityManager.createNativeQuery("""
                            UPDATE part_stock
                               SET qty = qty - abs(:delta), updated_at = now()
                             WHERE part_id = :part AND warehouse_id = :warehouse
                               AND qty - qty_reserved >= abs(:delta)""")
                    .setParameter("delta", movement.getQtyDelta())
                    .setParameter("part", movement.getPartId())
                    .setParameter("warehouse", movement.getFromWarehouseId())
                    .executeUpdate();

            if (updated == 0) {
                throw shortage(movement);
            }
        }

        if (movement.getToWarehouseId() != null) {
            putTo(movement);
        }

        applyToPart(movement);
    }

    /** Приход на склад-приёмник: общий шаг обычного движения и встречного. */
    private void putTo(StockMovement movement) {
        entityManager.createNativeQuery("""
                        INSERT INTO part_stock (part_id, warehouse_id, qty, cell_id)
                        VALUES (:part, :warehouse, abs(:delta), :cell)
                        ON CONFLICT (part_id, warehouse_id) DO UPDATE
                            SET qty = part_stock.qty + abs(:delta),
                                cell_id = COALESCE(EXCLUDED.cell_id, part_stock.cell_id),
                                updated_at = now()""")
                .setParameter("part", movement.getPartId())
                .setParameter("warehouse", movement.getToWarehouseId())
                .setParameter("delta", movement.getQtyDelta())
                .setParameter("cell", movement.getToCellId())
                .executeUpdate();
    }

    /**
     * Карточка после встречного движения удаления документа (задача 0367).
     *
     * <p>Остаток — та же сумма по складам. Статус, когда остаток есть, —
     * «в наличии», как всегда. <b>Когда встречное движение обнулило остаток,
     * статус — тот, каким он был бы без удалённого документа</b>: по последнему
     * уходу товара со склада мимо удалённых документов (продажа — «продано»,
     * списание или недостача — «списано»), а ухода не было — «черновик»,
     * то есть «на склад не приходовалась». Общее правило {@link #applyToPart}
     * тут неверно в обе стороны: по виду {@code INTAKE} оно оставило бы
     * «в наличии» при нуле (позиция в прайсе при пустой полке), а по
     * {@code WRITE_OFF} — «списано» деталь, которой просто не было. Какой
     * статус хочет здесь владелец, — вопрос ему, названный в PR задачи 0367;
     * это наименее удивляющее из того, что можно вывести из журнала.
     */
    private void applyToPartAfterReversal(StockMovement movement) {
        entityManager.createNativeQuery("""
                        UPDATE part p
                           SET qty_on_hand = stock.qty,
                               updated_at = now(),
                               status = CASE
                                   WHEN stock.qty > 0 THEN 'IN_STOCK'
                                   ELSE coalesce(
                                       (SELECT CASE WHEN m.movement_type = 'SALE'
                                                    THEN 'SOLD' ELSE 'WRITTEN_OFF' END
                                          FROM stock_movement m
                                          LEFT JOIN stock_document d ON d.id = m.document_id
                                         WHERE m.part_id = p.id
                                           AND (m.movement_type IN ('SALE', 'WRITE_OFF')
                                                OR (m.movement_type = 'INVENTORY_ADJUST'
                                                    AND m.qty_delta < 0))
                                           AND (m.document_id IS NULL
                                                OR (d.deleted_at IS NULL AND d.id <> :document))
                                         ORDER BY m.created_at DESC, m.id DESC
                                         LIMIT 1),
                                       'DRAFT')
                               END
                          FROM (SELECT COALESCE(sum(qty), 0) AS qty
                                  FROM part_stock WHERE part_id = :part) stock
                         WHERE p.id = :part""")
                .setParameter("document", movement.getDocumentId())
                .setParameter("part", movement.getPartId())
                .executeUpdate();
    }

    /**
     * Перестановка на другую полку того же склада: остаток не трогаем,
     * меняем адрес.
     *
     * <p><b>Своей веткой, а не общими шагами расхода и прихода.</b> Общий
     * приход бережёт прежний адрес (`COALESCE(EXCLUDED.cell_id, …)`) — иначе
     * приёмка без ячейки стирала бы полку, поставленную раньше, — а здесь
     * снятый адрес обязан записаться NULL'ом: «без адреса» это «не заведено»,
     * а не «оставить как было». Та же природа, что у снятого штрихкода.
     *
     * <p>{@code part} тут не трогается вовсе: остаток и статус не менялись,
     * а {@code part.storage_cell_id} — одно поле на весь товар, и писать его
     * можно только когда склад у позиции один. Это решает вызывающий, который
     * знает склад; см. {@code PartService.changeCell}.
     */
    private void reshelve(StockMovement movement) {
        int updated = entityManager.createNativeQuery("""
                        UPDATE part_stock SET cell_id = :cell, updated_at = now()
                         WHERE part_id = :part AND warehouse_id = :warehouse""")
                .setParameter("cell", movement.getToCellId())
                .setParameter("part", movement.getPartId())
                .setParameter("warehouse", movement.getToWarehouseId())
                .executeUpdate();

        if (updated == 0) {
            // Строки раскладки нет — значит позиции на этом складе нет вовсе,
            // и переставлять нечего. Вызывающий проверяет это раньше ради
            // внятного текста, но сторожем остаётся эта инструкция: журнал
            // не должен помнить перекладку на складе, где детали не было.
            throw new IllegalStateException(
                    "На складе %s нет остатка: %s — переставлять нечего"
                            .formatted(naming.warehouse(movement.getToWarehouseId()),
                                    naming.part(movement.getPartId())));
        }
    }

    /**
     * Объясняет, почему списание не прошло.
     *
     * <p>«Строки раскладки нет вовсе» и «свободного не хватило» — разные
     * причины и разные действия: в первом случае деталь ищут на другом
     * складе, во втором смотрят, кому она обещана. Один текст на оба
     * отправлял бы кладовщика не туда.
     */
    private RuntimeException shortage(StockMovement movement) {
        @SuppressWarnings("unchecked")
        List<Object[]> rows = entityManager.createNativeQuery("""
                        SELECT qty, qty_reserved FROM part_stock
                         WHERE part_id = :part AND warehouse_id = :warehouse""")
                .setParameter("part", movement.getPartId())
                .setParameter("warehouse", movement.getFromWarehouseId())
                .getResultList();

        if (rows.isEmpty()) {
            // Молча пропустив, мы получили бы журнал, по которому со склада
            // уносили то, чего там нет.
            return new IllegalStateException(
                    "На складе %s нет остатка: %s — списывать нечего"
                            .formatted(naming.warehouse(movement.getFromWarehouseId()),
                                    naming.part(movement.getPartId())));
        }

        BigDecimal qty = (BigDecimal) rows.get(0)[0];
        BigDecimal reserved = (BigDecimal) rows.get(0)[1];
        return new StockReservationRepository.InsufficientStockException(
                "На складе %s свободно %s, а требуется %s: %s"
                        .formatted(naming.warehouse(movement.getFromWarehouseId()),
                                plain(qty.subtract(reserved)),
                                plain(movement.getQtyDelta().abs()),
                                naming.part(movement.getPartId())),
                null);
    }

    private static String plain(BigDecimal value) {
        return value.stripTrailingZeros().toPlainString();
    }

    /**
     * Пересчитывает карточку по раскладке.
     *
     * <p>Остаток берётся суммой по складам, а не приращением: так карточка
     * не разъедется с раскладкой даже если движение окажется странным.
     *
     * <p><b>Статус — производное, и правила у него разные для нуля.</b>
     * Есть остаток — «в наличии». Обнулила продажа — «продано», списание
     * или недостача — «списано». Корректировка инвентаризации в плюс статус
     * не трогает: она не говорит, куда делась деталь.
     */
    private void applyToPart(StockMovement movement) {
        entityManager.createNativeQuery("""
                        UPDATE part p
                           SET qty_on_hand = stock.qty,
                               updated_at = now(),
                               storage_cell_id = COALESCE(:cell, p.storage_cell_id),
                               status = CASE
                                   WHEN stock.qty > 0 THEN 'IN_STOCK'
                                   WHEN :type = 'SALE' THEN 'SOLD'
                                   WHEN :type = 'WRITE_OFF' THEN 'WRITTEN_OFF'
                                   WHEN :type = 'INVENTORY_ADJUST' AND :delta < 0
                                       THEN 'WRITTEN_OFF'
                                   ELSE p.status
                               END
                          FROM (SELECT COALESCE(sum(qty), 0) AS qty
                                  FROM part_stock WHERE part_id = :part) stock
                         WHERE p.id = :part""")
                .setParameter("cell", movement.getToCellId())
                .setParameter("type", movement.getMovementType().name())
                .setParameter("delta", movement.getQtyDelta())
                .setParameter("part", movement.getPartId())
                .executeUpdate();
    }

    /**
     * Пересчитывает карточки по журналу целиком — для массовых операций.
     *
     * <p>Перенос из прежней системы пишет десятки тысяч движений своим
     * соединением, вне JPA; применять их по одному значило бы столько же
     * обращений к базе. Статус при этом выводится из остатка, а не из вида
     * последнего движения: у переехавшего склада все движения — приход.
     *
     * @return сколько карточек пересчитано
     */
    public int recomputeAll() {
        entityManager.createNativeQuery("""
                        INSERT INTO part_stock (part_id, warehouse_id, qty)
                        SELECT part_id, warehouse, sum(delta)
                          FROM (
                              SELECT part_id, to_warehouse_id AS warehouse, abs(qty_delta) AS delta
                                FROM stock_movement WHERE to_warehouse_id IS NOT NULL
                              UNION ALL
                              SELECT part_id, from_warehouse_id, -abs(qty_delta)
                                FROM stock_movement WHERE from_warehouse_id IS NOT NULL
                          ) m
                         GROUP BY part_id, warehouse
                        ON CONFLICT (part_id, warehouse_id) DO UPDATE
                            SET qty = EXCLUDED.qty, updated_at = now()""")
                .executeUpdate();

        return entityManager.createNativeQuery("""
                        UPDATE part p
                           SET qty_on_hand = COALESCE(stock.qty, 0),
                               updated_at = now(),
                               status = CASE WHEN COALESCE(stock.qty, 0) > 0
                                             THEN 'IN_STOCK' ELSE p.status END
                          FROM (SELECT part_id, sum(qty) AS qty
                                  FROM part_stock GROUP BY part_id) stock
                         WHERE p.id = stock.part_id
                           AND (p.qty_on_hand IS DISTINCT FROM COALESCE(stock.qty, 0)
                                OR (COALESCE(stock.qty, 0) > 0 AND p.status <> 'IN_STOCK'))""")
                .executeUpdate();
    }

    /** Свободный остаток по складу — для проверок перед уносом со склада. */
    public BigDecimal onHand(Long partId, Long warehouseId) {
        Object found = entityManager.createNativeQuery("""
                        SELECT COALESCE(sum(qty), 0) FROM part_stock
                         WHERE part_id = :part AND warehouse_id = :warehouse""")
                .setParameter("part", partId)
                .setParameter("warehouse", warehouseId)
                .getSingleResult();
        return found == null ? BigDecimal.ZERO : (BigDecimal) found;
    }
}
