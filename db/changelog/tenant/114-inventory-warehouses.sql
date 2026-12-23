--liquibase formatted sql

--changeset platform:tenant-114-inventory-warehouses
--comment Один пересчёт всех складов использует отдельные строки; прежние строки и UNIQUE не меняются.
ALTER TABLE ${tenant.schema}.inventory_session ALTER COLUMN warehouse_id DROP NOT NULL;

CREATE TABLE ${tenant.schema}.inventory_warehouse_line (
    id           bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    session_id   bigint        NOT NULL REFERENCES ${tenant.schema}.inventory_session ON DELETE CASCADE,
    warehouse_id bigint        NOT NULL REFERENCES ${tenant.schema}.warehouse,
    part_id      bigint        NOT NULL REFERENCES ${tenant.schema}.part,
    cell_id      bigint        REFERENCES ${tenant.schema}.storage_cell,
    qty_expected numeric(12,3) NOT NULL,
    qty_counted  numeric(12,3),
    counted_by   bigint        REFERENCES ${tenant.schema}.tenant_member,
    counted_at   timestamptz,
    applied_at   timestamptz,
    CONSTRAINT inventory_warehouse_line_uk UNIQUE (session_id, part_id, warehouse_id)
);

COMMENT ON TABLE ${tenant.schema}.inventory_warehouse_line IS
    'Строки одного общего пересчёта: отдельный снимок позиции на каждом складе';
COMMENT ON COLUMN ${tenant.schema}.inventory_session.warehouse_id IS
    'Склад одиночного пересчёта; NULL — один общий документ всех складов';

--rollback-теряет данные не удаляются: общий заголовок или любая новая строка запрещают откат; повторный накат возвращает пустую таблицу общих строк.
--rollback ALTER TABLE ${tenant.schema}.inventory_session ALTER COLUMN warehouse_id SET NOT NULL;
--rollback ALTER TABLE ${tenant.schema}.inventory_warehouse_line ADD CONSTRAINT inventory_warehouse_line_rollback_empty_ck CHECK (false);
--rollback DROP TABLE ${tenant.schema}.inventory_warehouse_line;
--rollback COMMENT ON COLUMN ${tenant.schema}.inventory_session.warehouse_id IS NULL;
