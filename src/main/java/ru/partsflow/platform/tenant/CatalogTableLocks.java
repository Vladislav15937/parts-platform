package ru.partsflow.platform.tenant;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Общий порядок relation locks поиска, записи применимости, смены донора и удаления схемы (0093).
 *
 * <p>DROP снимает внешние ключи арендатора и берёт AccessExclusive на общие
 * таблицы каталога. Без предварительного порядка поиск уже держал model,
 * когда DROP держал bazon_mark: сосед получал HTTP500 от deadlock.
 * Проверка применимости держала model; после INSERT пересчёт просил brand;
 * этот обратный порядок тоже воспроизведён настоящим HTTP. Смена донора
 * читала generation раньше brand и дала такой же цикл. AccessShare
 * совместим с чтением; DDL ждёт завершения начатого обращения к каталогу.
 *
 * <p>SQL совпадает с ops/restore-catalog-locks.sh, кроме режима блокировки.
 * Список спрашивается у базы: новая таблица каталога не требует второго списка.
 * Блокировки живут только до конца текущей транзакции; провайдер схем не меняется.
 */
public final class CatalogTableLocks {
    private CatalogTableLocks() {
    }

    private static final String READ_LOCKS = """
            DO $catalog_locks$
            DECLARE relation_name text;
            BEGIN
                FOR relation_name IN
                    SELECT format('%I.%I', n.nspname, c.relname)
                      FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
                     WHERE n.nspname = 'catalog' AND c.relkind IN ('r', 'p')
                     ORDER BY c.oid
                LOOP
                    EXECUTE 'LOCK TABLE ONLY ' || relation_name || ' IN ACCESS SHARE MODE';
                END LOOP;
            END
            $catalog_locks$;
            """;

    public static void beforeRead(JdbcTemplate jdbc) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Catalog locks require a transaction");
        }
        jdbc.execute(READ_LOCKS);
    }
}
