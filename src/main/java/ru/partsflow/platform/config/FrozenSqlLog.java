package ru.partsflow.platform.config;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.turbo.TurboFilter;
import ch.qos.logback.core.spi.FilterReply;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.hibernate.engine.jdbc.spi.SqlExceptionHelper;
import org.slf4j.LoggerFactory;
import org.slf4j.Marker;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.regex.Pattern;

/**
 * Hibernate 6.5 пишет отказ дважды до возврата исключения приложению.
 * WARN содержит SQLSTATE, следующий ERROR того же потока — только текст
 * драйвера без исключения. Оставляем диагностику с кодом. При изменении
 * формата Hibernate лишняя тревога вернётся, прочие ошибки останутся видны.
 */
@Component
final class FrozenSqlLog extends TurboFilter {

    private static final String READ_ONLY = "SQL Error: 0, SQLState: " + WriteFreeze.READ_ONLY_SQL_STATE;
    // WARN может остаться без пары, если другой фильтр уже убрал ERROR
    // или Hibernate свернул повторяющиеся тексты SQLException в цепочке.
    // При неизвестной локали Postgres сохраняем оба сообщения.
    private static final Pattern REFUSAL = Pattern.compile(
            "ERROR: cannot execute (?:[A-Z ]+|nextval[(][)]|setval[(][)]) in a read-only transaction");
    private final ThreadLocal<Boolean> frozen = new ThreadLocal<>();

    @PostConstruct
    void register() {
        LoggerContext context = (LoggerContext) LoggerFactory.getILoggerFactory();
        setContext(context);
        start();
        context.addTurboFilter(this);
    }

    @PreDestroy
    void unregister() {
        ((LoggerContext) getContext()).getTurboFilterList().remove(this);
        stop();
    }

    @Override
    public FilterReply decide(Marker marker, Logger logger, Level level, String message,
                              Object[] arguments, Throwable error) {
        if (!SqlExceptionHelper.class.getName().equals(logger.getName()) || message == null) {
            return FilterReply.NEUTRAL;
        }
        boolean duplicate = frozen.get() != null;
        frozen.remove();
        if (level == Level.WARN && READ_ONLY.equals(message)
                && !TransactionSynchronizationManager.isCurrentTransactionReadOnly()) {
            frozen.set(true);
        }
        if (duplicate && level == Level.ERROR && error == null && REFUSAL.matcher(message).matches()) {
            return FilterReply.DENY;
        }
        return FilterReply.NEUTRAL;
    }
}
