--liquibase formatted sql

--changeset partsflow:tenant-116-stock-document-editor
--comment Держатель редактирования черновика поступления (задача 0374).
-- Прежний образ не знает замка: новые поля допускают NULL и старые INSERT
-- остаются законными. Захват, продление и истечение выполняет Java под
-- блокировкой строки документа; часы и условия гонки в CHECK не прячем.
-- Токен принадлежит вкладке, а имя держателя читается по ссылке на сотрудника.
ALTER TABLE ${tenant.schema}.stock_document
    ADD COLUMN editor_member_id bigint REFERENCES ${tenant.schema}.tenant_member(id),
    ADD COLUMN editor_token varchar(100),
    ADD COLUMN editor_device varchar(300),
    ADD COLUMN editor_expires_at timestamptz,
    ADD CONSTRAINT stock_document_editor_ck CHECK (
        (editor_member_id IS NULL AND editor_token IS NULL
            AND editor_device IS NULL AND editor_expires_at IS NULL)
        OR
        (editor_member_id IS NOT NULL AND editor_token IS NOT NULL
            AND editor_device IS NOT NULL AND editor_expires_at IS NOT NULL)
    );

--rollback-теряет держателя, вкладку, устройство и срок замка черновика поступления; документы, строки и история остаются, после повторного наката замки пусты
--rollback ALTER TABLE ${tenant.schema}.stock_document DROP CONSTRAINT stock_document_editor_ck;
--rollback ALTER TABLE ${tenant.schema}.stock_document DROP COLUMN editor_expires_at, DROP COLUMN editor_device, DROP COLUMN editor_token, DROP COLUMN editor_member_id;
