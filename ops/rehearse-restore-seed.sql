-- Только собственная одноразовая схема репетиции. Это данные прогона,
-- не миграция и не обход StockLedger в работающей ячейке.
BEGIN;
SET LOCAL search_path TO ${schema}, public;
CREATE TEMP TABLE rehearsal_parts AS
    SELECT id, row_number() OVER (ORDER BY id) AS n FROM part;
CREATE TEMP TABLE rehearsal_context AS
    SELECT min(warehouse_id) AS warehouse_id FROM part_stock;
INSERT INTO deal (number, manager_id, created_by, warehouse_id, status,
                  total_amount, paid_amount, issued_at, closed_at, note)
SELECT n, (SELECT min(id) FROM tenant_member), (SELECT min(id) FROM tenant_member),
       warehouse_id, 'ISSUED', 1000, 1000, now(), now(), 'Репетиция восстановления ' || n
FROM generate_series(1, ${deals}) AS n CROSS JOIN rehearsal_context;
SELECT setval('deal_number_seq', ${deals});
INSERT INTO deal_item (deal_id, part_id, quantity, price, cost_price_snapshot, status, warehouse_id)
SELECT d.id, p.id, 1, 1000, 100, 'ISSUED', c.warehouse_id
FROM deal d JOIN rehearsal_parts p ON p.n=d.number CROSS JOIN rehearsal_context c;
INSERT INTO payment (deal_id, payment_type, amount)
SELECT id, 'CASH', 1000 FROM deal;
INSERT INTO stock_movement (part_id, movement_type, qty_delta, from_warehouse_id, ref_type, ref_id)
SELECT i.part_id, 'SALE', -1, i.warehouse_id, 'DEAL', i.deal_id FROM deal_item i;
UPDATE part p SET qty_on_hand=qty_on_hand-1
FROM rehearsal_parts r WHERE p.id=r.id AND r.n <= ${deals};
UPDATE part_stock ps SET qty=qty-1
FROM rehearsal_parts r WHERE ps.part_id=r.id AND r.n <= ${deals};
-- Пары RETURN/SALE увеличивают историю, не меняя итоговый остаток.
INSERT INTO stock_movement (part_id, movement_type, qty_delta,
                            from_warehouse_id, to_warehouse_id, ref_type)
SELECT p.id, CASE WHEN g.n%2=1 THEN 'RETURN' ELSE 'SALE' END,
       CASE WHEN g.n%2=1 THEN 1 ELSE -1 END,
       CASE WHEN g.n%2=0 THEN c.warehouse_id END,
       CASE WHEN g.n%2=1 THEN c.warehouse_id END, 'REHEARSAL'
FROM generate_series(1, ${movements}-${parts}-${deals}) AS g(n)
CROSS JOIN rehearsal_context c JOIN rehearsal_parts p ON p.n=1;
-- Метаданные полного объёма ссылаются только на существующий образец объектов.
INSERT INTO part_photo (part_id, s3_key, sort_order, bytes, status)
SELECT p.id, '${schema}/parts/' || lpad((((g.n-1)%${objects})+1)::text,8,'0') || '.bin',
       (g.n-1)/${parts}, ${object_bytes}, 'UPLOADED'
FROM generate_series(1, ${photos}) AS g(n)
JOIN rehearsal_parts p ON p.n=((g.n-1)%${parts})+1;
-- Аудит хранит снимки карточки целиком. Короткий JSON оставлял те же
-- 143364 строки, но занижал физический объём: 171 МБ вместо 398 МБ 0084.
INSERT INTO audit_log (table_name, record_id, operation, old_value, new_value)
SELECT 'part', p.id, 'UPDATE',
       to_jsonb(p) || jsonb_build_object('rehearsal', g.n-1, 'note', md5((g.n-1)::text)),
       to_jsonb(p) || jsonb_build_object('rehearsal', g.n, 'note', md5(g.n::text))
FROM generate_series(1, GREATEST(0, ${audits}-(SELECT count(*)::int FROM audit_log))) AS g(n)
JOIN rehearsal_parts r ON r.n=((g.n-1)%${parts})+1
JOIN part p ON p.id=r.id;
COMMIT;
