--liquibase formatted sql

--changeset partsflow:tenant-120-return-lines
--сужение deal_return_id_deal_uk: в релизе da70d1c028302cd325eff1b6c9d9c18a9d73b0e9 id возврата уже первичный ключ, совпадение пары у двух документов невозможно.
--сужение deal_item_id_deal_part_uk: в релизе da70d1c028302cd325eff1b6c9d9c18a9d73b0e9 id строки продажи уже первичный ключ, совпадение тройки у двух строк невозможно.
--сужение deal_return_item_document_fk: в релизе da70d1c028302cd325eff1b6c9d9c18a9d73b0e9 прежний писатель оставляет новую deal_id пустой, составная ссылка не проверяется.
--сужение deal_return_item_sale_fk: в релизе da70d1c028302cd325eff1b6c9d9c18a9d73b0e9 прежний писатель оставляет новые deal_item_id и deal_id пустыми, составная ссылка не проверяется.
--comment Конкретная строка продажи у нового возврата и ключ повторной отправки (0403).
ALTER TABLE ${tenant.schema}.deal_return
    ADD COLUMN request_id uuid,
    ADD COLUMN request_fingerprint varchar(64),
    ADD CONSTRAINT deal_return_request_ck CHECK (
        (request_id IS NULL) = (request_fingerprint IS NULL)
        AND (request_fingerprint IS NULL OR request_fingerprint ~ '^[0-9a-f]{64}$')
    ),
    ADD CONSTRAINT deal_return_id_deal_uk UNIQUE (id, deal_id);
CREATE UNIQUE INDEX deal_return_request_uk ON ${tenant.schema}.deal_return (deal_id, request_id)
    WHERE request_id IS NOT NULL;
ALTER TABLE ${tenant.schema}.deal_item
    ADD CONSTRAINT deal_item_id_deal_part_uk UNIQUE (id, deal_id, part_id);
ALTER TABLE ${tenant.schema}.deal_return_item
    ADD COLUMN deal_id bigint,
    ADD COLUMN deal_item_id bigint,
    ADD CONSTRAINT deal_return_item_link_ck CHECK ((deal_id IS NULL) = (deal_item_id IS NULL)),
    ADD CONSTRAINT deal_return_item_document_fk FOREIGN KEY (return_id, deal_id)
        REFERENCES ${tenant.schema}.deal_return (id, deal_id) ON DELETE CASCADE,
    ADD CONSTRAINT deal_return_item_sale_fk FOREIGN KEY (deal_item_id, deal_id, part_id)
        REFERENCES ${tenant.schema}.deal_item (id, deal_id, part_id);
CREATE INDEX deal_return_item_sale_ix ON ${tenant.schema}.deal_return_item (deal_item_id)
    WHERE deal_item_id IS NOT NULL;


-- Сверка включает записи прежнего приложения во время поэтапной выкладки.
CREATE VIEW ${tenant.schema}.deal_return_item_resolution AS
WITH resolved AS (
    SELECT i.id AS return_item_id, r.id AS return_id, r.deal_id, i.part_id,
           coalesce(i.deal_item_id, c.only_id) AS sale_line, c.matches,
           i.quantity, i.amount, i.restocked, r.status, r.amount AS document_amount,
           sum(i.amount) OVER (PARTITION BY i.return_id) AS items_amount
    FROM ${tenant.schema}.deal_return_item i
    JOIN ${tenant.schema}.deal_return r ON r.id = i.return_id
    LEFT JOIN LATERAL (
        SELECT CASE WHEN count(*) = 1 THEN min(candidate.id) END AS only_id, count(*) AS matches
        FROM (
            SELECT di.id FROM ${tenant.schema}.deal_item di
            WHERE i.deal_item_id IS NULL AND di.deal_id = r.deal_id AND di.part_id = i.part_id
            LIMIT 2
        ) candidate
    ) c ON true
), checked AS (
    SELECT r.*, CASE
        -- При расхождении известна только общая сумма документа. Этот признак
        -- получают все его строки, чтобы в сверке взять сумму шапки один раз.
        WHEN r.status = 'DONE' AND r.document_amount <> r.items_amount THEN 'AMOUNT_MISMATCH'
        WHEN r.sale_line IS NULL AND r.matches > 1 THEN 'AMBIGUOUS'
        WHEN r.sale_line IS NULL THEN 'MISSING'
        WHEN (r.status = 'DONE' AND di.status NOT IN ('ISSUED','RETURNED'))
            OR r.quantity = 'NaN' OR di.quantity = 'NaN' OR r.amount = 'NaN' OR r.amount < 0
            OR r.quantity > di.quantity OR (r.status = 'DONE'
                AND sum(r.quantity) FILTER (WHERE r.status = 'DONE') OVER (PARTITION BY r.sale_line) > di.quantity)
            THEN 'INVALID'
        ELSE NULL END AS issue
    FROM resolved r
    LEFT JOIN ${tenant.schema}.deal_item di ON di.id = r.sale_line
)
SELECT return_item_id, return_id, deal_id, part_id, CASE WHEN issue IS NULL THEN sale_line END AS deal_item_id,
       quantity, amount, restocked, status, issue, document_amount
FROM checked
UNION ALL
-- Самая ранняя модель хранила позицию в шапке; выставленный миграцией DRAFT
-- не доказывает ни завершения, ни отсутствия старого возврата.
SELECT NULL::bigint, r.id, r.deal_id, r.part_id, NULL::bigint, r.quantity, r.amount, r.restocked, r.status, 'INVALID', r.amount
FROM ${tenant.schema}.deal_return r
WHERE (r.part_id IS NOT NULL OR r.status = 'DONE')
  AND NOT EXISTS (SELECT FROM ${tenant.schema}.deal_return_item i WHERE i.return_id = r.id);

CREATE VIEW ${tenant.schema}.v_net_sold_item AS
WITH relevant_returns AS (
    SELECT * FROM ${tenant.schema}.deal_return_item_resolution
    WHERE status = 'DONE' OR (return_item_id IS NULL AND status <> 'CANCELLED')
), done AS (
    SELECT deal_item_id, sum(quantity) AS quantity, sum(amount) AS amount
    FROM relevant_returns
    WHERE issue IS NULL
    GROUP BY deal_item_id
), balances AS (
    SELECT di.id AS deal_item_id, di.deal_id, di.part_id,
           di.quantity - coalesce(r.quantity,0) AS quantity,
           di.price * di.quantity - di.discount AS sale_amount, coalesce(r.amount,0) AS refunded
    FROM ${tenant.schema}.deal_item di
    JOIN ${tenant.schema}.deal d ON d.id=di.deal_id
    LEFT JOIN done r ON r.deal_item_id=di.id
    WHERE d.status IN ('ISSUED','RETURNED') AND di.status IN ('ISSUED','RETURNED')
      AND ((d.status='ISSUED' AND di.status='ISSUED') OR r.deal_item_id IS NOT NULL)
      AND NOT EXISTS (
          SELECT FROM relevant_returns problem
          WHERE problem.deal_id=di.deal_id AND (problem.part_id IS NULL OR problem.part_id=di.part_id)
            AND problem.issue IS NOT NULL
      )
)
-- Проданные доли сохраняют исходную точность до итогового суммирования.
-- При полном возврате сравниваем деньги в копейках, как при выплате клиенту.
SELECT deal_item_id, deal_id, part_id, quantity,
       CASE WHEN quantity = 0 THEN round(sale_amount,2) ELSE sale_amount END - refunded AS revenue
FROM balances
WHERE quantity > 0 OR round(sale_amount,2) <> refunded;

DROP VIEW ${tenant.schema}.v_donor_profitability;
CREATE VIEW ${tenant.schema}.v_donor_profitability AS
SELECT d.id AS donor_id,
       d.public_code,
       d.legacy_code,
       d.note,
       d.vin,
       d.year,
       COALESCE(c.total_cost, 0)                          AS total_cost,
       COALESCE(s.revenue, 0)                             AS revenue,
       COALESCE(s.revenue, 0) - COALESCE(c.total_cost, 0) AS profit,
       COALESCE(p.parts_total, 0)                         AS parts_total,
       COALESCE(p.parts_sold, 0)                          AS parts_sold,
       COALESCE(p.stock_value, 0)                         AS stock_value
FROM ${tenant.schema}.donor d
LEFT JOIN (
    SELECT donor_id, sum(amount) AS total_cost
    FROM ${tenant.schema}.donor_cost
    GROUP BY donor_id
) c ON c.donor_id = d.id
LEFT JOIN (
    SELECT pt.donor_id,
           sum(sold.revenue) AS revenue
    FROM ${tenant.schema}.v_net_sold_item sold
    JOIN ${tenant.schema}.part pt ON pt.id = sold.part_id
    GROUP BY pt.donor_id
) s ON s.donor_id = d.id
LEFT JOIN (
    SELECT donor_id,
           count(*)                                                    AS parts_total,
           count(*) FILTER (WHERE status = 'SOLD')                     AS parts_sold,
           sum(price * qty_on_hand) FILTER (WHERE status = 'IN_STOCK') AS stock_value
    FROM ${tenant.schema}.part
    WHERE donor_id IS NOT NULL
    GROUP BY donor_id
) p ON p.donor_id = d.id;

DROP VIEW ${tenant.schema}.v_manager_sales;
CREATE VIEW ${tenant.schema}.v_manager_sales AS
SELECT dl.manager_id,
       tm.display_name,
       date_trunc('month', dl.closed_at)          AS period,
       count(DISTINCT dl.id)                      AS deals_count,
       sum(sold.revenue)                          AS revenue,
       sum(sold.revenue - di.cost_price_snapshot * sold.quantity)
           FILTER (WHERE di.cost_price_snapshot IS NOT NULL) AS margin,
       count(*) FILTER (WHERE di.cost_price_snapshot IS NULL) AS items_without_cost
FROM ${tenant.schema}.deal dl
JOIN ${tenant.schema}.v_net_sold_item sold ON sold.deal_id = dl.id
JOIN ${tenant.schema}.deal_item di ON di.id = sold.deal_item_id
LEFT JOIN ${tenant.schema}.tenant_member tm ON tm.id = dl.manager_id
WHERE dl.closed_at IS NOT NULL
GROUP BY dl.manager_id, tm.display_name, date_trunc('month', dl.closed_at);

DROP VIEW ${tenant.schema}.v_sales_by_source;
CREATE VIEW ${tenant.schema}.v_sales_by_source AS
SELECT dl.deal_source_id,
       ds.name                                    AS source_name,
       date_trunc('month', dl.closed_at)          AS period,
       count(DISTINCT dl.id)                      AS deals_count,
       sum(sold.revenue)                          AS revenue,
       sum(sold.revenue - di.cost_price_snapshot * sold.quantity)
           FILTER (WHERE di.cost_price_snapshot IS NOT NULL) AS margin,
       count(*) FILTER (WHERE di.cost_price_snapshot IS NULL) AS items_without_cost
FROM ${tenant.schema}.deal dl
JOIN ${tenant.schema}.v_net_sold_item sold ON sold.deal_id = dl.id
JOIN ${tenant.schema}.deal_item di ON di.id = sold.deal_item_id
LEFT JOIN ${tenant.schema}.deal_source ds ON ds.id = dl.deal_source_id
WHERE dl.closed_at IS NOT NULL
GROUP BY dl.deal_source_id, ds.name, date_trunc('month', dl.closed_at);

--rollback-теряет только пустые ссылки и ключи повтора. При наличии записанных значений откат останавливается до смены отчётов и удаления колонок.
--rollback ALTER TABLE ${tenant.schema}.deal_return_item ADD CONSTRAINT return_link_rollback_ck CHECK (deal_item_id IS NULL);
--rollback ALTER TABLE ${tenant.schema}.deal_return ADD CONSTRAINT return_request_rollback_ck CHECK (request_id IS NULL);
--rollback DROP VIEW ${tenant.schema}.v_sales_by_source;
--rollback CREATE VIEW ${tenant.schema}.v_sales_by_source AS
--rollback SELECT dl.deal_source_id,
--rollback        ds.name                                    AS source_name,
--rollback        date_trunc('month', dl.closed_at)          AS period,
--rollback        count(DISTINCT dl.id)                      AS deals_count,
--rollback        sum(di.price * di.quantity - di.discount)  AS revenue,
--rollback        sum((di.price - di.cost_price_snapshot) * di.quantity - di.discount)
--rollback            FILTER (WHERE di.cost_price_snapshot IS NOT NULL) AS margin,
--rollback        count(*) FILTER (WHERE di.cost_price_snapshot IS NULL) AS items_without_cost
--rollback FROM ${tenant.schema}.deal dl
--rollback JOIN ${tenant.schema}.deal_item di ON di.deal_id = dl.id
--rollback LEFT JOIN ${tenant.schema}.deal_source ds ON ds.id = dl.deal_source_id
--rollback WHERE dl.status = 'ISSUED'
--rollback   AND di.status = 'ISSUED'
--rollback   AND dl.closed_at IS NOT NULL
--rollback GROUP BY dl.deal_source_id, ds.name, date_trunc('month', dl.closed_at);
--rollback DROP VIEW ${tenant.schema}.v_manager_sales;
--rollback CREATE VIEW ${tenant.schema}.v_manager_sales AS
--rollback SELECT dl.manager_id,
--rollback        tm.display_name,
--rollback        date_trunc('month', dl.closed_at)          AS period,
--rollback        count(DISTINCT dl.id)                      AS deals_count,
--rollback        sum(di.price * di.quantity - di.discount)  AS revenue,
--rollback        sum((di.price - di.cost_price_snapshot) * di.quantity - di.discount)
--rollback            FILTER (WHERE di.cost_price_snapshot IS NOT NULL) AS margin,
--rollback        count(*) FILTER (WHERE di.cost_price_snapshot IS NULL) AS items_without_cost
--rollback FROM ${tenant.schema}.deal dl
--rollback JOIN ${tenant.schema}.deal_item di ON di.deal_id = dl.id
--rollback LEFT JOIN ${tenant.schema}.tenant_member tm ON tm.id = dl.manager_id
--rollback WHERE dl.status = 'ISSUED'
--rollback   AND di.status = 'ISSUED'
--rollback   AND dl.closed_at IS NOT NULL
--rollback GROUP BY dl.manager_id, tm.display_name, date_trunc('month', dl.closed_at);
--rollback DROP VIEW ${tenant.schema}.v_donor_profitability;
--rollback CREATE VIEW ${tenant.schema}.v_donor_profitability AS
--rollback SELECT d.id AS donor_id,
--rollback        d.public_code,
--rollback        d.legacy_code,
--rollback        d.note,
--rollback        d.vin,
--rollback        d.year,
--rollback        COALESCE(c.total_cost, 0)                          AS total_cost,
--rollback        COALESCE(s.revenue, 0)                             AS revenue,
--rollback        COALESCE(s.revenue, 0) - COALESCE(c.total_cost, 0) AS profit,
--rollback        COALESCE(p.parts_total, 0)                         AS parts_total,
--rollback        COALESCE(p.parts_sold, 0)                          AS parts_sold,
--rollback        COALESCE(p.stock_value, 0)                         AS stock_value
--rollback FROM ${tenant.schema}.donor d
--rollback LEFT JOIN (
--rollback     SELECT donor_id, sum(amount) AS total_cost
--rollback     FROM ${tenant.schema}.donor_cost
--rollback     GROUP BY donor_id
--rollback ) c ON c.donor_id = d.id
--rollback LEFT JOIN (
--rollback     SELECT pt.donor_id,
--rollback            sum(di.price * di.quantity - di.discount) AS revenue
--rollback     FROM ${tenant.schema}.deal_item di
--rollback     JOIN ${tenant.schema}.part pt ON pt.id = di.part_id
--rollback     JOIN ${tenant.schema}.deal dl ON dl.id = di.deal_id
--rollback     WHERE dl.status = 'ISSUED' AND di.status = 'ISSUED'
--rollback     GROUP BY pt.donor_id
--rollback ) s ON s.donor_id = d.id
--rollback LEFT JOIN (
--rollback     SELECT donor_id,
--rollback            count(*)                                                    AS parts_total,
--rollback            count(*) FILTER (WHERE status = 'SOLD')                     AS parts_sold,
--rollback            sum(price * qty_on_hand) FILTER (WHERE status = 'IN_STOCK') AS stock_value
--rollback     FROM ${tenant.schema}.part
--rollback     WHERE donor_id IS NOT NULL
--rollback     GROUP BY donor_id
--rollback ) p ON p.donor_id = d.id;
--rollback DROP VIEW ${tenant.schema}.v_net_sold_item;
--rollback DROP VIEW ${tenant.schema}.deal_return_item_resolution;
--rollback ALTER TABLE ${tenant.schema}.deal_return_item DROP CONSTRAINT return_link_rollback_ck, DROP COLUMN deal_item_id, DROP COLUMN deal_id;
--rollback ALTER TABLE ${tenant.schema}.deal_item DROP CONSTRAINT deal_item_id_deal_part_uk;
--rollback ALTER TABLE ${tenant.schema}.deal_return DROP CONSTRAINT deal_return_id_deal_uk, DROP CONSTRAINT return_request_rollback_ck, DROP COLUMN request_fingerprint, DROP COLUMN request_id;
