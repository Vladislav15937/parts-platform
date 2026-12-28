package ru.partsflow.platform.config;

import net.javacrumbs.shedlock.core.LockProvider;
import net.javacrumbs.shedlock.provider.jdbctemplate.JdbcTemplateLockProvider;
import net.javacrumbs.shedlock.spring.annotation.EnableSchedulerLock;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;

/**
 * ShedLock нужен с первого дня, а не «когда появится второй инстанс».
 * Без него два экземпляра приложения будут одновременно пересобирать фиды
 * и переливать outbox — клиент получит дубли объявлений на площадке,
 * а разбираться с этим придётся вручную через модерацию.
 */
@Configuration
@EnableSchedulerLock(defaultLockAtMostFor = "10m")
public class SchedulerConfig {

    @Bean
    public LockProvider lockProvider(DataSource dataSource) {
        return cellLockProvider(dataSource);
    }

    /**
     * Замок ячейки — одной настройкой на всех, кто его берёт.
     *
     * <p>Второй потребитель — контекст режима «привести схему и выйти»
     * ({@code SchemaSyncConfig}). Замок работает ровно потому, что обе
     * стороны смотрят в одну таблицу и считают время одинаково; разойдись
     * настройки — контейнер миграций и работающее приложение взяли бы
     * разные замки и спокойно пошли бы по одной схеме вдвоём.
     */
    public static LockProvider cellLockProvider(DataSource dataSource) {
        // При заморозке получить замок нельзя. Для ShedLock это штатный
        // пропуск прохода. Остальные отказы пусть различает сам Spring.
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        var translator = jdbc.getExceptionTranslator();
        jdbc.setExceptionTranslator((task, sql, failure) -> WriteFreeze.isFrozen(failure)
                ? new CannotAcquireLockException("Запись заморожена на время выкладки", failure)
                : translator.translate(task, sql, failure));
        return new JdbcTemplateLockProvider(
                JdbcTemplateLockProvider.Configuration.builder()
                        .withJdbcTemplate(jdbc)
                        .withTableName("public.shedlock")
                        .usingDbTime()
                        .build());
    }
}
