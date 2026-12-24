--liquibase formatted sql

--changeset partsflow:tenant-115-donor-legacy-status-backfill
--comment Статусы уже перенесённых машин из Bazon в список клиента без замены его выбора (задача 0388)

-- Прежний BazonImporter до PR 542 писал «Статус» в donor.location.
-- 110 выбрал status_id по состоянию приёмки, поэтому непустое location
-- переносится только при всё ещё выбранном прежнем пункте. NULL и другой
-- пункт — выбор человека, их не угадываем. Место и номер машины не трогаем.
--
-- След нужен откату: по одному location невозможно отличить назначенное
-- этим накатом от выбранного человеком или новый пункт от прежнего пункта
-- клиента. Ссылок намеренно нет: технический след не запрещает удалить
-- машину или освободившийся статус после наката. Само приложение его не ведёт.
CREATE TABLE IF NOT EXISTS ${tenant.schema}.donor_legacy_status_created (
    status_id bigint PRIMARY KEY,
    name text NOT NULL
);
CREATE TABLE IF NOT EXISTS ${tenant.schema}.donor_legacy_status_restore (
    donor_id bigint PRIMARY KEY,
    migrated_status_id bigint NOT NULL
);

WITH legacy_names AS (
    SELECT DISTINCT ON (lower(btrim(location)))
           btrim(location) AS name, id AS first_donor_id
      FROM ${tenant.schema}.donor
     WHERE legacy_code IS NOT NULL AND location ~ '\S'
     ORDER BY lower(btrim(location)), id
), missing AS (
    SELECT n.*
      FROM legacy_names n
     WHERE NOT EXISTS (SELECT 1 FROM ${tenant.schema}.donor_status s
                        WHERE lower(btrim(s.name)) = lower(n.name))
), inserted AS (
    INSERT INTO ${tenant.schema}.donor_status (name, sort_order)
    SELECT name, coalesce((SELECT max(sort_order) FROM ${tenant.schema}.donor_status), 0)
                 + row_number() OVER (ORDER BY first_donor_id)
      FROM missing
     ORDER BY first_donor_id
    ON CONFLICT DO NOTHING
    RETURNING id, name
)
INSERT INTO ${tenant.schema}.donor_legacy_status_created (status_id, name)
SELECT id, name FROM inserted;

-- Изменение и запись его следа — одна инструкция: правка человека между
-- чтением кандидатов и UPDATE не должна попасть в журнал нашего отката.
WITH moved AS (
    UPDATE ${tenant.schema}.donor d
       SET status_id = target.id
      FROM ${tenant.schema}.donor_status previous, ${tenant.schema}.donor_status target
     WHERE d.legacy_code IS NOT NULL AND d.location ~ '\S'
       AND d.status_id = previous.id
       AND previous.name = CASE d.status
             WHEN 'PURCHASED' THEN 'Куплена' WHEN 'DISMANTLING' THEN 'В разборе'
             WHEN 'DISMANTLED' THEN 'Разобрана' WHEN 'WRITTEN_OFF' THEN 'Списана' END
       AND lower(btrim(target.name)) = lower(btrim(d.location))
       AND target.id <> previous.id
       AND NOT EXISTS (SELECT 1 FROM ${tenant.schema}.donor_legacy_status_restore r
                        WHERE r.donor_id = d.id)
    RETURNING d.id, d.status_id
)
INSERT INTO ${tenant.schema}.donor_legacy_status_restore (donor_id, migrated_status_id)
SELECT id, status_id FROM moved;

COMMENT ON TABLE ${tenant.schema}.donor_legacy_status_created IS
    'Технический след 0388: только пункты статусов, созданные 115; нужен для локального отката';
COMMENT ON TABLE ${tenant.schema}.donor_legacy_status_restore IS
    'Технический след 0388: только машины, изменённые 115, и назначенный им статус; нужен для локального отката';

-- Снимаем только свои назначения, пока человек не заменил их другим пунктом.
-- Прежний пункт мог освободиться и быть удалён: перед возвратом заводим его
-- заново. Имена сравниваются как уникальный индекс списка, чтобы переименование
-- только регистром не мешало откату. Пункт, созданный 115, оставляем, если
-- человек его переименовал или успел выбрать у другой машины.
--rollback-теряет назначенные накатом статусы старых машин возвращаются к состоянию приёмки (как 110); созданные накатом пункты удаляются, если ещё не переименованы и никем не выбраны; последующий выбор человека, прежние пункты списка, место и номер донора сохраняются. Повторный накат восстановит статусы из неизменённого location
--rollback WITH needed AS (SELECT DISTINCT CASE d.status WHEN 'PURCHASED' THEN 'Куплена' WHEN 'DISMANTLING' THEN 'В разборе' WHEN 'DISMANTLED' THEN 'Разобрана' WHEN 'WRITTEN_OFF' THEN 'Списана' END AS name FROM ${tenant.schema}.donor d JOIN ${tenant.schema}.donor_legacy_status_restore r ON r.donor_id = d.id AND r.migrated_status_id = d.status_id), missing AS (SELECT n.name FROM needed n WHERE NOT EXISTS (SELECT 1 FROM ${tenant.schema}.donor_status s WHERE lower(btrim(s.name)) = lower(n.name))) INSERT INTO ${tenant.schema}.donor_status(name, sort_order) SELECT name, coalesce((SELECT max(sort_order) FROM ${tenant.schema}.donor_status), 0) + row_number() OVER (ORDER BY name) FROM missing ON CONFLICT DO NOTHING;
--rollback UPDATE ${tenant.schema}.donor d SET status_id = s.id FROM ${tenant.schema}.donor_legacy_status_restore r, ${tenant.schema}.donor_status s WHERE d.id = r.donor_id AND d.status_id = r.migrated_status_id AND lower(btrim(s.name)) = lower(CASE d.status WHEN 'PURCHASED' THEN 'Куплена' WHEN 'DISMANTLING' THEN 'В разборе' WHEN 'DISMANTLED' THEN 'Разобрана' WHEN 'WRITTEN_OFF' THEN 'Списана' END);
--rollback DELETE FROM ${tenant.schema}.donor_status s USING ${tenant.schema}.donor_legacy_status_created c WHERE s.id = c.status_id AND s.name = c.name AND NOT EXISTS (SELECT 1 FROM ${tenant.schema}.donor d WHERE d.status_id = s.id);
--rollback DROP TABLE ${tenant.schema}.donor_legacy_status_restore;
--rollback DROP TABLE ${tenant.schema}.donor_legacy_status_created;
