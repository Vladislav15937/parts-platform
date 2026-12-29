--liquibase formatted sql

--changeset partsflow:tenant-121-sale-period
--comment При частичном возврате прежний код менял closed_at. Для сделки без даты выдачи используем сохранившийся момент закрытия.
DROP VIEW ${tenant.schema}.v_manager_sales;
CREATE VIEW ${tenant.schema}.v_manager_sales AS
SELECT dl.manager_id,
       tm.display_name,
       date_trunc('month', coalesce(dl.issued_at, dl.closed_at))          AS period,
       count(DISTINCT dl.id)                      AS deals_count,
       sum(sold.revenue)                          AS revenue,
       sum(sold.revenue - di.cost_price_snapshot * sold.quantity)
           FILTER (WHERE di.cost_price_snapshot IS NOT NULL) AS margin,
       count(*) FILTER (WHERE di.cost_price_snapshot IS NULL) AS items_without_cost
FROM ${tenant.schema}.deal dl
JOIN ${tenant.schema}.v_net_sold_item sold ON sold.deal_id = dl.id
JOIN ${tenant.schema}.deal_item di ON di.id = sold.deal_item_id
LEFT JOIN ${tenant.schema}.tenant_member tm ON tm.id = dl.manager_id
WHERE coalesce(dl.issued_at, dl.closed_at) IS NOT NULL
GROUP BY dl.manager_id, tm.display_name, date_trunc('month', coalesce(dl.issued_at, dl.closed_at));

DROP VIEW ${tenant.schema}.v_sales_by_source;
CREATE VIEW ${tenant.schema}.v_sales_by_source AS
SELECT dl.deal_source_id,
       ds.name                                    AS source_name,
       date_trunc('month', coalesce(dl.issued_at, dl.closed_at))          AS period,
       count(DISTINCT dl.id)                      AS deals_count,
       sum(sold.revenue)                          AS revenue,
       sum(sold.revenue - di.cost_price_snapshot * sold.quantity)
           FILTER (WHERE di.cost_price_snapshot IS NOT NULL) AS margin,
       count(*) FILTER (WHERE di.cost_price_snapshot IS NULL) AS items_without_cost
FROM ${tenant.schema}.deal dl
JOIN ${tenant.schema}.v_net_sold_item sold ON sold.deal_id = dl.id
JOIN ${tenant.schema}.deal_item di ON di.id = sold.deal_item_id
LEFT JOIN ${tenant.schema}.deal_source ds ON ds.id = dl.deal_source_id
WHERE coalesce(dl.issued_at, dl.closed_at) IS NOT NULL
GROUP BY dl.deal_source_id, ds.name, date_trunc('month', coalesce(dl.issued_at, dl.closed_at));

--rollback DROP VIEW ${tenant.schema}.v_manager_sales;
--rollback CREATE VIEW ${tenant.schema}.v_manager_sales AS
--rollback SELECT dl.manager_id,
--rollback        tm.display_name,
--rollback        date_trunc('month', dl.closed_at)          AS period,
--rollback        count(DISTINCT dl.id)                      AS deals_count,
--rollback        sum(sold.revenue)                          AS revenue,
--rollback        sum(sold.revenue - di.cost_price_snapshot * sold.quantity)
--rollback            FILTER (WHERE di.cost_price_snapshot IS NOT NULL) AS margin,
--rollback        count(*) FILTER (WHERE di.cost_price_snapshot IS NULL) AS items_without_cost
--rollback FROM ${tenant.schema}.deal dl
--rollback JOIN ${tenant.schema}.v_net_sold_item sold ON sold.deal_id = dl.id
--rollback JOIN ${tenant.schema}.deal_item di ON di.id = sold.deal_item_id
--rollback LEFT JOIN ${tenant.schema}.tenant_member tm ON tm.id = dl.manager_id
--rollback WHERE dl.closed_at IS NOT NULL
--rollback GROUP BY dl.manager_id, tm.display_name, date_trunc('month', dl.closed_at);
--rollback DROP VIEW ${tenant.schema}.v_sales_by_source;
--rollback CREATE VIEW ${tenant.schema}.v_sales_by_source AS
--rollback SELECT dl.deal_source_id,
--rollback        ds.name                                    AS source_name,
--rollback        date_trunc('month', dl.closed_at)          AS period,
--rollback        count(DISTINCT dl.id)                      AS deals_count,
--rollback        sum(sold.revenue)                          AS revenue,
--rollback        sum(sold.revenue - di.cost_price_snapshot * sold.quantity)
--rollback            FILTER (WHERE di.cost_price_snapshot IS NOT NULL) AS margin,
--rollback        count(*) FILTER (WHERE di.cost_price_snapshot IS NULL) AS items_without_cost
--rollback FROM ${tenant.schema}.deal dl
--rollback JOIN ${tenant.schema}.v_net_sold_item sold ON sold.deal_id = dl.id
--rollback JOIN ${tenant.schema}.deal_item di ON di.id = sold.deal_item_id
--rollback LEFT JOIN ${tenant.schema}.deal_source ds ON ds.id = dl.deal_source_id
--rollback WHERE dl.closed_at IS NOT NULL
--rollback GROUP BY dl.deal_source_id, ds.name, date_trunc('month', dl.closed_at);
