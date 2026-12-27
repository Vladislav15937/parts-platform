-- Проверка на данных шага 5. Откат не оставляет ссылок на пробную деталь.
BEGIN;
SET LOCAL search_path = t_000042, public;
DO $$
DECLARE
    src bigint := (SELECT id FROM warehouse WHERE name = 'Основной');
    dst bigint := (SELECT id FROM warehouse WHERE name = 'Второй');
    item bigint := (SELECT id FROM part LIMIT 1);
    doc bigint;
    sale bigint;
    line bigint;
BEGIN
    IF NOT EXISTS (SELECT FROM public.feature_flag WHERE feature_key = 'staged_moves' AND mode = 'DISABLED') THEN
        RAISE EXCEPTION 'Отсутствует выключенный признак перемещений';
    END IF;
    INSERT INTO stock_document (doc_type, warehouse_id, to_warehouse_id)
        VALUES ('MOVE', src, dst) RETURNING id INTO doc;
    IF EXISTS (SELECT FROM stock_document WHERE id = doc AND move_stage IS NOT NULL)
       OR EXISTS (SELECT FROM part_stock WHERE qty_in_transit IS DISTINCT FROM 0) THEN
        RAISE EXCEPTION 'Старый INSERT не должен открывать перевозку в пути';
    END IF;
    BEGIN
        UPDATE part_stock SET qty_in_transit = -1 WHERE part_id = item AND warehouse_id = src;
        RAISE EXCEPTION 'Допущен отрицательный остаток в пути';
    EXCEPTION WHEN check_violation THEN NULL;
    END;
    INSERT INTO deal (warehouse_id, status) VALUES (dst, 'RESERVED') RETURNING id INTO sale;
    INSERT INTO deal_item (deal_id, part_id, warehouse_id, price)
        VALUES (sale, item, src, 100) RETURNING id INTO line;
    BEGIN
        INSERT INTO move_request (deal_item_id, part_id, from_warehouse_id, to_warehouse_id, qty)
            VALUES (line, item, src, src, 1);
        RAISE EXCEPTION 'Путь на тот же склад прошёл';
    EXCEPTION WHEN check_violation THEN NULL;
    END;
    INSERT INTO move_request (deal_item_id, part_id, from_warehouse_id, to_warehouse_id, qty)
        VALUES (line, item, src, dst, 1);
    BEGIN
        INSERT INTO move_request (deal_item_id, part_id, from_warehouse_id, to_warehouse_id, qty)
            VALUES (line, item, src, dst, 1);
        RAISE EXCEPTION 'Повтор открытой заявки прошёл';
    EXCEPTION WHEN unique_violation THEN NULL;
    END;
    UPDATE stock_document SET move_stage = 'COLLECTING' WHERE id = doc;
    UPDATE move_request SET document_id = doc WHERE deal_item_id = line;
    INSERT INTO stock_document_line (document_id, part_id, qty) VALUES (doc, item, 1);
    UPDATE stock_document SET move_stage = 'READY' WHERE id = doc;
    INSERT INTO stock_document_event (document_id, kind) VALUES (doc, 'MOVE_READY'), (doc, 'MOVE_SENT');
    UPDATE deal_item SET status = 'IN_TRANSIT' WHERE id = line;
    UPDATE stock_document SET move_stage = 'IN_TRANSIT' WHERE id = doc;
    UPDATE part_stock SET qty_reserved = 0, qty = 0 WHERE part_id = item AND warehouse_id = src;
    INSERT INTO part_stock (part_id, warehouse_id, qty_in_transit) VALUES (item, dst, 1);
    INSERT INTO stock_movement (part_id, movement_type, qty_delta, document_id)
        VALUES (item, 'INTAKE', 1, NULL), (item, 'MOVE_OUT', -1, doc);
    IF EXISTS (SELECT FROM v_stock_discrepancy) OR EXISTS (SELECT FROM v_reservation_discrepancy) THEN
        RAISE EXCEPTION 'Отправка не сошлась с журналом';
    END IF;
    UPDATE part_stock SET qty = 1, qty_reserved = 1, qty_in_transit = 0 WHERE part_id = item AND warehouse_id = dst;
    UPDATE part SET qty_on_hand = 1 WHERE id = item;
    INSERT INTO stock_movement (part_id, movement_type, qty_delta, document_id)
        VALUES (item, 'MOVE_IN', 1, doc);
    UPDATE stock_document SET status = 'DONE', completed_at = now(), move_stage = NULL WHERE id = doc;
    UPDATE deal_item SET status = 'RESERVED', warehouse_id = dst WHERE id = line;
    UPDATE move_request SET closed_at = now() WHERE document_id = doc;
    IF EXISTS (SELECT FROM v_stock_discrepancy) OR EXISTS (SELECT FROM v_reservation_discrepancy) THEN
        RAISE EXCEPTION 'Приёмка не сошлась с журналом';
    END IF;
END $$;
ROLLBACK;
