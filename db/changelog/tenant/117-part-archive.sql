--liquibase formatted sql

--changeset partsflow:tenant-117-part-archive
--comment Архив позиции не меняет остаток и статус (задача 0040).
-- Прежний образ не знает признака: существующие и новые строки без него
-- остаются рабочими. Продажа и списание не назначают архив через базу.
ALTER TABLE ${tenant.schema}.part
    ADD COLUMN is_archived boolean NOT NULL DEFAULT false;

--rollback-теряет ручные отметки архива позиций; позиции, остатки, статусы и история сохраняются, повторный накат делает все позиции неархивными
--rollback ALTER TABLE ${tenant.schema}.part DROP COLUMN is_archived;
