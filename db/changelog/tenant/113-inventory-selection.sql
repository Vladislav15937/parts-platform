--liquibase formatted sql

--changeset platform:tenant-113-inventory-selection
--comment Условия пересчёта нельзя восстановить из его строк: один набор товаров мог получиться разными отборами, а названия и расположение позже меняются.
ALTER TABLE ${tenant.schema}.inventory_session
    ADD COLUMN selection jsonb;

ALTER TABLE ${tenant.schema}.inventory_session
    ADD CONSTRAINT inventory_session_selection_ck
    CHECK (selection IS NULL OR jsonb_typeof(selection) = 'object');

COMMENT ON COLUMN ${tenant.schema}.inventory_session.selection IS
    'Исходный отбор и подпись-снимок пересчёта; NULL — прежний документ, точные условия неизвестны. Поля и режимы проверяет Java.';

--rollback-теряет сохранённые условия отбора и подписи участков пересчёта; сами пересчёты, строки и комментарии остаются
--rollback ALTER TABLE ${tenant.schema}.inventory_session DROP CONSTRAINT inventory_session_selection_ck;
--rollback ALTER TABLE ${tenant.schema}.inventory_session DROP COLUMN selection;
