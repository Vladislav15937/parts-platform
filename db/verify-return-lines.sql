-- Старый и новый писатели работают на одной схеме. Пробные продажи откатываются.
BEGIN;
SET LOCAL search_path = t_000042, public;
DO $$
DECLARE
    sale bigint;
    other_sale bigint;
    part_key bigint := (SELECT id FROM part LIMIT 1);
    wh bigint := (SELECT id FROM warehouse LIMIT 1);
    line bigint;
    other_line bigint;
    donor_key bigint;
    other_part bigint;
    doc bigint;
    legacy_line bigint;
    key uuid := gen_random_uuid();
BEGIN
    INSERT INTO donor DEFAULT VALUES RETURNING id INTO donor_key;
    UPDATE part SET donor_id=donor_key, supply_id=NULL WHERE id=part_key;
    INSERT INTO part(title, category_id, donor_id, price, status) VALUES ('Вторая', 1, donor_key, 100, 'IN_STOCK') RETURNING id INTO other_part;
    INSERT INTO deal (status, closed_at) VALUES ('RETURNED', now()) RETURNING id INTO sale;
    INSERT INTO deal (status) VALUES ('ISSUED') RETURNING id INTO other_sale;
    INSERT INTO deal_item (deal_id, part_id, quantity, price, discount, status, warehouse_id)
        VALUES (sale, part_key, 3, 100, 10, 'RETURNED', wh) RETURNING id INTO line;
    INSERT INTO deal_item (deal_id, part_id, price, warehouse_id) VALUES (other_sale, part_key, 75, wh) RETURNING id INTO other_line;
    INSERT INTO deal_return (deal_id, amount, status) VALUES (sale, 95.01, 'DONE') RETURNING id INTO doc;
    INSERT INTO deal_return_item (return_id, part_id, quantity, amount, restocked)
        VALUES (doc, part_key, 1, 95.01, false) RETURNING id INTO legacy_line;
    IF NOT EXISTS (SELECT FROM v_manager_sales WHERE revenue=194.99) OR
       NOT EXISTS (SELECT FROM v_sales_by_source WHERE revenue=194.99) OR
       NOT EXISTS (SELECT FROM v_donor_profitability WHERE donor_id=donor_key AND revenue=194.99) THEN
        RAISE EXCEPTION 'Суммы продаж по менеджерам, источникам или донорам разошлись';
    END IF;
    IF NOT EXISTS (SELECT FROM v_net_sold_item WHERE deal_item_id=line AND quantity=2 AND revenue=194.99) THEN
        RAISE EXCEPTION 'Частичный возврат старого писателя потерял оставшиеся две единицы или фактические деньги';
    END IF;
    -- Прежний код закрывал сделку датой возврата; выдача осталась в ноябре.
    UPDATE deal SET issued_at='2026-11-15', closed_at='2026-12-03' WHERE id=sale;
    IF NOT EXISTS (SELECT FROM v_manager_sales WHERE period='2026-11-01' AND revenue=194.99) OR
       NOT EXISTS (SELECT FROM v_sales_by_source WHERE period='2026-11-01' AND revenue=194.99) OR
       EXISTS (SELECT FROM v_manager_sales WHERE period='2026-12-01') OR
       EXISTS (SELECT FROM v_sales_by_source WHERE period='2026-12-01') THEN
        RAISE EXCEPTION 'Декабрьский возврат перенёс ноябрьскую продажу';
    END IF;
    UPDATE deal SET closed_at=NULL WHERE id=sale;
    IF NOT EXISTS (SELECT FROM v_manager_sales WHERE period='2026-11-01' AND revenue=194.99) OR
       NOT EXISTS (SELECT FROM v_sales_by_source WHERE period='2026-11-01' AND revenue=194.99) THEN
        RAISE EXCEPTION 'Выдача без даты закрытия пропала из отчёта';
    END IF;
    UPDATE deal SET issued_at=NULL, closed_at='2026-12-03' WHERE id=sale;
    IF NOT EXISTS (SELECT FROM v_manager_sales WHERE period='2026-12-01' AND revenue=194.99) OR
       NOT EXISTS (SELECT FROM v_sales_by_source WHERE period='2026-12-01' AND revenue=194.99) THEN
        RAISE EXCEPTION 'Продажа без даты выдачи потеряла прежний период закрытия';
    END IF;
    INSERT INTO deal_item (deal_id, part_id, price, status, warehouse_id) VALUES (sale, part_key, 80, 'ISSUED', wh);
    IF NOT EXISTS (SELECT FROM deal_return_item_resolution WHERE return_item_id=legacy_line
                    AND deal_item_id IS NULL AND issue='AMBIGUOUS') OR
       EXISTS (SELECT FROM v_net_sold_item WHERE deal_id=sale) THEN
        RAISE EXCEPTION 'Старый возврат произвольно отнесён к одной из двух строк';
    END IF;
    UPDATE deal_return_item SET deal_id=sale, deal_item_id=line WHERE id=legacy_line;
    BEGIN
        UPDATE deal_return_item SET deal_item_id=other_line WHERE id=legacy_line;
        RAISE EXCEPTION 'Связь со строкой другой продажи прошла';
    EXCEPTION WHEN foreign_key_violation THEN NULL;
    END;
    BEGIN
        UPDATE deal_return_item SET deal_item_id=other_line, deal_id=other_sale WHERE id=legacy_line;
        RAISE EXCEPTION 'Связь со строкой чужого документа прошла';
    EXCEPTION WHEN foreign_key_violation THEN NULL;
    END;
    BEGIN
        UPDATE deal_return_item SET part_id=other_part WHERE id=legacy_line;
        RAISE EXCEPTION 'Чужая деталь у привязанной строки прошла';
    EXCEPTION WHEN foreign_key_violation THEN NULL;
    END;
    BEGIN
        UPDATE deal_return_item SET deal_id=NULL WHERE id=legacy_line;
        RAISE EXCEPTION 'Половина составной ссылки прошла';
    EXCEPTION WHEN check_violation THEN NULL;
    END;
    BEGIN
        INSERT INTO deal_return (deal_id, amount, request_id) VALUES (sale, 0, key);
        RAISE EXCEPTION 'Ключ запроса без отпечатка прошёл';
    EXCEPTION WHEN check_violation THEN NULL;
    END;
    INSERT INTO deal_return (deal_id, amount, status, request_id, request_fingerprint) VALUES (sale, 100, 'DONE', key, repeat('a', 64)) RETURNING id INTO doc;
    INSERT INTO deal_return_item (return_id, deal_id, deal_item_id, part_id, quantity, amount)
        VALUES (doc, sale, line, part_key, 1, 100);
    BEGIN
        INSERT INTO deal_return (deal_id, amount, request_id, request_fingerprint) VALUES (sale, 100, key, repeat('a', 64));
        RAISE EXCEPTION 'Повтор ключа в одной продаже прошёл';
    EXCEPTION WHEN unique_violation THEN NULL;
    END;
    INSERT INTO deal_return (deal_id, amount, request_id, request_fingerprint) VALUES (other_sale, 100, key, repeat('b', 64));
    INSERT INTO deal_return (deal_id, amount, status) VALUES (sale, 95, 'CANCELLED') RETURNING id INTO doc;
    INSERT INTO deal_return_item (return_id, deal_id, deal_item_id, part_id, quantity, amount)
        VALUES (doc, sale, line, part_key, 1, 95);
    IF NOT EXISTS (SELECT FROM v_net_sold_item WHERE deal_item_id=line AND quantity=1 AND revenue=94.99) THEN
        RAISE EXCEPTION 'Два завершённых возврата и отменённый возврат посчитаны неверно';
    END IF;
    UPDATE deal_return SET status='DONE' WHERE id=doc;
    IF NOT EXISTS (SELECT FROM v_net_sold_item WHERE deal_item_id=line AND quantity=0 AND revenue=-0.01) THEN
        RAISE EXCEPTION 'После полного возврата потеряна разница фактических сумм';
    END IF;
    UPDATE deal_return SET amount=94.98 WHERE id=doc;
    IF NOT EXISTS (SELECT FROM deal_return_item_resolution WHERE return_id=doc AND issue='AMOUNT_MISMATCH'
                    AND deal_item_id IS NULL AND document_amount=94.98 AND amount=95)
       OR EXISTS (SELECT FROM v_net_sold_item WHERE deal_item_id=line) THEN
        RAISE EXCEPTION 'Деньги в документе расходятся со строками, но выручка показана как достоверная';
    END IF;
    UPDATE deal_return SET amount=95 WHERE id=doc;
    UPDATE deal_return_item SET quantity=2 WHERE return_id=doc;
    IF (SELECT count(*) FROM deal_return_item_resolution
         WHERE deal_id=sale AND issue='INVALID' AND deal_item_id IS NULL) <> 3 THEN
        RAISE EXCEPTION 'Сумма количеств трёх возвратов выше выданного не выявлена';
    END IF;
    INSERT INTO deal_return (deal_id, amount, status) VALUES (other_sale, 25, 'DONE') RETURNING id INTO doc;
    INSERT INTO deal_return_item (return_id, part_id, quantity, amount) VALUES (doc, part_key, 1, 25);
    DELETE FROM deal_item WHERE id=other_line;
    IF NOT EXISTS (SELECT FROM deal_return_item_resolution WHERE return_id=doc AND issue='MISSING') THEN
        RAISE EXCEPTION 'Пропала строка возврата без соответствующей продажи';
    END IF;
    INSERT INTO deal_return (deal_id, part_id, quantity, amount) VALUES (sale, part_key, 1, 25) RETURNING id INTO doc;
    IF NOT EXISTS (SELECT FROM deal_return_item_resolution WHERE return_id=doc AND return_item_id IS NULL AND issue='INVALID') THEN
        RAISE EXCEPTION 'Шапка прежней модели без строк исчезла из сверки';
    END IF;
    INSERT INTO deal(status, closed_at) VALUES ('ISSUED', now()) RETURNING id INTO sale;
    INSERT INTO deal_item(deal_id, part_id, quantity, price, status, warehouse_id)
        VALUES (sale, part_key, 0.335, 1, 'ISSUED', wh), (sale, part_key, 0.335, 1, 'ISSUED', wh);
    IF (SELECT round(sum(revenue), 2) FROM v_net_sold_item WHERE deal_id=sale) IS DISTINCT FROM 0.67 THEN
        RAISE EXCEPTION 'До первого возврата две дробные строки должны стоить 0,67 рубля в сумме';
    END IF;
END $$;
ROLLBACK;
