--liquibase formatted sql

--changeset partsflow:catalog-029-staged-moves
--comment Многоступенчатые перемещения включаются после обновления приложения (0370).
INSERT INTO public.feature_flag (feature_key, title, mode, owner, review_on)
    VALUES ('staged_moves', 'Перемещения', 'DISABLED', 'Владелец сервиса', CURRENT_DATE + 90);

-- Как у 028, наличие клиента запрещает откат до первого изменения данных.
-- Ссылки пилотов и журнала дополнительно защищают использованный признак.
--rollback-теряет настройку включения перемещений на пустой ячейке. При наличии компаний, истории или пилотов откат запрещён, повторный накат начинает с выключенного режима.
--rollback ALTER TABLE public.tenant_registry ADD CONSTRAINT tenant_registry_rollback_requires_empty CHECK (false);
--rollback ALTER TABLE public.tenant_registry DROP CONSTRAINT tenant_registry_rollback_requires_empty;
--rollback DELETE FROM public.feature_flag WHERE feature_key = 'staged_moves';
