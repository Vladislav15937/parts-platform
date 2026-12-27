--liquibase formatted sql

--changeset partsflow:tenant-118-staged-moves
--comment Заявки из сделок, этапы документа и остаток в пути (0370).
-- Прежний MOVE остаётся мгновенным. Ступени уточняют DRAFT, конечное
-- состояние и время проведения по-прежнему читаются из status и completed_at.
ALTER TABLE ${tenant.schema}.stock_document
    ADD COLUMN move_stage text,
    ADD CONSTRAINT stock_document_move_stage_ck CHECK (move_stage IN ('COLLECTING','READY','IN_TRANSIT'));

-- Количество на пути к складу не входит в доступное qty - qty_reserved.
ALTER TABLE ${tenant.schema}.part_stock
    ADD COLUMN qty_in_transit numeric(12,3) NOT NULL DEFAULT 0,
    ADD CONSTRAINT part_stock_in_transit_ck CHECK (qty_in_transit >= 0 AND qty_in_transit <> 'NaN');

-- Сверка журнала исключает MOVE целиком. Отправка и приёмка, напротив,
-- должны войти в сумму дельт. Знак и остаток меняет StockLedger.
ALTER TABLE ${tenant.schema}.stock_movement DROP CONSTRAINT stock_movement_type_ck;
ALTER TABLE ${tenant.schema}.stock_movement ADD CONSTRAINT stock_movement_type_ck CHECK (movement_type IN
    ('INTAKE','MOVE','SALE','RETURN','WRITE_OFF','INVENTORY_ADJUST','MOVE_OUT','MOVE_IN'));

ALTER TABLE ${tenant.schema}.stock_document_event DROP CONSTRAINT stock_document_event_kind_ck;
ALTER TABLE ${tenant.schema}.stock_document_event ADD CONSTRAINT stock_document_event_kind_ck CHECK (kind IN
    ('CREATED','LINE_ADDED','POSTED','UNPOSTED','CANCELLED','MOVE_READY','MOVE_SENT'));

-- После отправки резерва на складе уже нет. Сверка учитывает только RESERVED.
ALTER TABLE ${tenant.schema}.deal_item DROP CONSTRAINT deal_item_status_ck;
ALTER TABLE ${tenant.schema}.deal_item ADD CONSTRAINT deal_item_status_ck CHECK (status IN
    ('DRAFT','PREORDER','RESERVED','ISSUED','RETURNED','CANCELLED','IN_TRANSIT'));

-- Снимок маршрута сохраняется и после смены склада строки сделки.
-- Несколько заявок на одну позицию могут ехать одной строкой документа.
CREATE TABLE ${tenant.schema}.move_request (
    id                bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    deal_item_id      bigint NOT NULL REFERENCES ${tenant.schema}.deal_item,
    part_id           bigint NOT NULL REFERENCES ${tenant.schema}.part,
    from_warehouse_id bigint NOT NULL REFERENCES ${tenant.schema}.warehouse,
    to_warehouse_id   bigint NOT NULL REFERENCES ${tenant.schema}.warehouse,
    qty               numeric(12,3) NOT NULL,
    requested_by      bigint REFERENCES ${tenant.schema}.tenant_member,
    requested_at      timestamptz NOT NULL DEFAULT now(),
    document_id       bigint REFERENCES ${tenant.schema}.stock_document,
    closed_at         timestamptz,
    CONSTRAINT move_request_route_ck CHECK (from_warehouse_id <> to_warehouse_id),
    CONSTRAINT move_request_qty_ck CHECK (qty > 0 AND qty <> 'NaN')
);

CREATE UNIQUE INDEX move_request_open_item_uk ON ${tenant.schema}.move_request (deal_item_id)
    WHERE closed_at IS NULL;
CREATE INDEX move_request_document_ix ON ${tenant.schema}.move_request (document_id);
CREATE INDEX move_request_queue_ix ON ${tenant.schema}.move_request (requested_at, id)
    WHERE closed_at IS NULL AND document_id IS NULL;

-- Даже незавершённое перемещение без заявки нельзя превратить в обычный
-- черновик. Проверки и возврат старых перечней идут до DROP в одной транзакции.
--rollback-теряет только пустую очередь и неиспользованные поля. Любая заявка, открытый этап, остаток в пути или новые значения в сделках и журналах запрещают откат без изменения данных.
--rollback ALTER TABLE ${tenant.schema}.move_request ADD CONSTRAINT move_request_rollback_empty_ck CHECK (false);
--rollback ALTER TABLE ${tenant.schema}.stock_document ADD CONSTRAINT move_stage_rollback_empty_ck CHECK (move_stage IS NULL);
--rollback ALTER TABLE ${tenant.schema}.part_stock ADD CONSTRAINT transit_rollback_empty_ck CHECK (qty_in_transit = 0);
--rollback ALTER TABLE ${tenant.schema}.deal_item DROP CONSTRAINT deal_item_status_ck;
--rollback ALTER TABLE ${tenant.schema}.deal_item ADD CONSTRAINT deal_item_status_ck CHECK (status IN ('DRAFT','PREORDER','RESERVED','ISSUED','RETURNED','CANCELLED'));
--rollback ALTER TABLE ${tenant.schema}.stock_document_event DROP CONSTRAINT stock_document_event_kind_ck;
--rollback ALTER TABLE ${tenant.schema}.stock_document_event ADD CONSTRAINT stock_document_event_kind_ck CHECK (kind IN ('CREATED','LINE_ADDED','POSTED','UNPOSTED','CANCELLED'));
--rollback ALTER TABLE ${tenant.schema}.stock_movement DROP CONSTRAINT stock_movement_type_ck;
--rollback ALTER TABLE ${tenant.schema}.stock_movement ADD CONSTRAINT stock_movement_type_ck CHECK (movement_type IN ('INTAKE','MOVE','SALE','RETURN','WRITE_OFF','INVENTORY_ADJUST'));
--rollback DROP TABLE ${tenant.schema}.move_request;
--rollback ALTER TABLE ${tenant.schema}.part_stock DROP COLUMN qty_in_transit;
--rollback ALTER TABLE ${tenant.schema}.stock_document DROP COLUMN move_stage;
