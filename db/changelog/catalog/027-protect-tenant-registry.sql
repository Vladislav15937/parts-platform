--liquibase formatted sql

--changeset platform:catalog-027-protect-tenant-registry
--comment Откат общей схемы при живых клиентах запрещён: реестр не восстанавливается из seed.
-- Выпущенные 006 и 008 неизменяемы: их откаты удаляют реестр и коды входа.
-- Защита стоит выше них и проверяет данные самой базы под блокировкой ALTER,
-- чтобы между проверкой и отказом не проскочило заведение компании.
-- Пустая ячейка по-прежнему разворачивается; отказ не переводит клиентов
-- в выдуманный статус и не сохраняет их реестр в обход Liquibase.
SELECT 1;
--rollback ALTER TABLE public.tenant_registry ADD CONSTRAINT tenant_registry_rollback_requires_empty CHECK (false);
--rollback ALTER TABLE public.tenant_registry DROP CONSTRAINT tenant_registry_rollback_requires_empty;
