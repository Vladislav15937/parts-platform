package ru.partsflow.platform.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import ru.partsflow.inventory.StockReservationRepository;
import ru.partsflow.platform.health.DatabaseWriteProbe;

import java.util.stream.Collectors;

/**
 * Доменные нарушения превращаются в коды ответа.
 *
 * <p><b>Зачем это нужно именно офлайн-очереди.</b> Приёмка с телефона повторяет
 * неудачные запросы, и повторять надо только то, что имеет шанс: сеть отвалилась,
 * приложение перезапускается. Нарушение правила повторять бессмысленно — «пароль
 * короткий» или «донор списан» через час будут ровно теми же. Пока такие ошибки
 * приезжали как 500, очередь считала их временными и переотправляла вечно,
 * забивая себя одной битой записью.
 *
 * <p>Отсюда разделение: 400 — запрос неверен, 409 — состояние не позволяет,
 * 500 — сломались мы. Первые два очередь помечает «требует внимания», третье
 * повторяет.
 */
@RestControllerAdvice
public class ApiExceptionHandler {

    private final DatabaseWriteProbe writes;

    public ApiExceptionHandler(DatabaseWriteProbe writes) {
        this.writes = writes;
    }

    private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);

    /**
     * Роль не позволяет операцию.
     *
     * <p>Обработчик обязателен и должен стоять раньше общего: перехватчик
     * контроллеров срабатывает прежде, чем Spring Security превратит
     * {@code AccessDeniedException} в 403, и без этого метода продавец, пытаясь
     * создать владельца, получал бы 500 — то есть «повторите позже» вместо
     * «вам нельзя».
     */
    @ExceptionHandler(org.springframework.security.access.AccessDeniedException.class)
    public ResponseEntity<ApiError> forbidden(
            org.springframework.security.access.AccessDeniedException e,
            jakarta.servlet.http.HttpServletRequest request) {
        // Отказ-правило называет причину сам (задача 0044: «выдать можно только
        // свои права» — какие именно права лишние). Отказ пути называет право,
        // которого нет, по аннотации самого пути (PathRightRefusal); не вышло
        // назвать — прежние общие слова.
        String message = e instanceof ru.partsflow.platform.security.RightsRefusal
                ? e.getMessage()
                : ru.partsflow.platform.security.PathRightRefusal.of(request.getAttribute(
                        org.springframework.web.servlet.HandlerMapping.BEST_MATCHING_HANDLER_ATTRIBUTE))
                        .orElse("Недостаточно прав");
        return ResponseEntity.status(HttpStatus.FORBIDDEN).body(new ApiError(message));
    }

    /** Неверные данные в запросе: количество, роль, пустое наименование. */
    /**
     * Ответ, который код выбрал сам.
     *
     * <p>Обязателен и стоит рано: перехватчик {@code Exception} иначе съедает
     * и {@code ResponseStatusException} тоже, превращая осознанный 404 в 500.
     * Ошибиться тут легко и заметно не сразу — сообщение об ошибке при этом
     * выглядит правдоподобно.
     */
    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<ApiError> chosenStatus(ResponseStatusException e) {
        return ResponseEntity.status(e.getStatusCode())
                .body(new ApiError(e.getReason() == null ? "Запрос отклонён" : e.getReason()));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<ApiError> badRequest(IllegalArgumentException e) {
        return ResponseEntity.badRequest().body(new ApiError(e.getMessage()));
    }

    /**
     * Состояние не позволяет операцию: выданную сделку не отменяют, проведённый
     * документ не отменяют, разбор нельзя начать дважды. Повтор не поможет,
     * поэтому 409, а не 500.
     */
    @ExceptionHandler(IllegalStateException.class)
    public ResponseEntity<ApiError> conflict(IllegalStateException e) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(new ApiError(e.getMessage()));
    }

    /**
     * Свободного остатка не хватило — деталь успел забрать другой продавец.
     * Это тоже конфликт состояния, и клиенту надо показать, а не повторять.
     */
    @ExceptionHandler(StockReservationRepository.InsufficientStockException.class)
    public ResponseEntity<ApiError> insufficientStock(
            StockReservationRepository.InsufficientStockException e) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(new ApiError(e.getMessage()));
    }

    /**
     * Провижининг упёрся в предел частоты — 429, а не 500 и не 403.
     *
     * <p>Код выбран так, чтобы по нему было видно: это <b>предел</b>, а не
     * поломка и не «вам нельзя». 403 сказал бы, что секрет не тот, и оператор
     * подключения пошёл бы искать опечатку в секрете; 500 отправил бы его
     * искать сломанный сервер. Текст называет сам предел и настройку, которой
     * он поднимается, — иначе следующий шаг непонятен.
     *
     * <p>{@code Retry-After} — это длина окна, то есть <b>верхняя</b> граница
     * ожидания: место освободится не позже, чем через час, а обычно раньше.
     */
    @ExceptionHandler(ru.partsflow.platform.tenant.ProvisioningLimits.TooManyRequests.class)
    public ResponseEntity<ApiError> tooManyRequests(
            ru.partsflow.platform.tenant.ProvisioningLimits.TooManyRequests e) {
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                .header(org.springframework.http.HttpHeaders.RETRY_AFTER,
                        String.valueOf(
                                ru.partsflow.platform.tenant.ProvisioningLimits.WINDOW
                                        .toSeconds()))
                .body(new ApiError(e.getMessage()));
    }

    /**
     * Ячейка заполнена до потолка — 409 со словами.
     *
     * <p>Это состояние, а не частота: повтор через час не поможет, поможет
     * следующая ячейка или поднятый потолок. Тот же код, что у остальных
     * «состояние не позволяет», и по той же причине — повторять нечего.
     */
    @ExceptionHandler(ru.partsflow.platform.tenant.ProvisioningLimits.CellFull.class)
    public ResponseEntity<ApiError> cellFull(
            ru.partsflow.platform.tenant.ProvisioningLimits.CellFull e) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(new ApiError(e.getMessage()));
    }

    /** Ошибки разбора тела запроса: собираем все поля сразу, а не по одному. */
    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ApiError> invalidBody(MethodArgumentNotValidException e) {
        String message = e.getBindingResult().getFieldErrors().stream()
                .map(error -> error.getField() + ": " + error.getDefaultMessage())
                .collect(Collectors.joining("; "));
        return ResponseEntity.badRequest().body(new ApiError(message));
    }

    /**
     * Тело запроса, которое не разбирается.
     *
     * <p>Это ошибка клиента, а не поломка сервера: строка вместо числа,
     * объект вместо строки, обрезанный JSON. Пока такое ехало пятисоткой,
     * офлайн-очередь приёмки повторяла бы его вечно — вместо того чтобы
     * один раз пометить «требует внимания». Та же причина, по которой
     * отдельно отображены 404 на опечатку в пути и 405 на чужой метод.
     *
     * <p>Текст разбора наружу не отдаётся: в нём имена полей и классов.
     */
    @ExceptionHandler(org.springframework.http.converter.HttpMessageNotReadableException.class)
    public ResponseEntity<ApiError> unreadableBody(
            org.springframework.http.converter.HttpMessageNotReadableException e) {
        log.warn("Тело запроса не разобрано: {}", e.getMostSpecificCause().getMessage());
        return ResponseEntity.badRequest().body(new ApiError("Запрос не разобран"));
    }

    /**
     * Правило, которое стережёт база.
     *
     * <p>Остаток, резерв и неизменяемость журнала защищены триггерами, а не
     * проверками в коде: проверка в приложении пропускает второго продавца,
     * пришедшего в ту же миллисекунду. Наружу такое нарушение обязано ехать
     * как 409 — это отказ по правилу, а не поломка сервера. Пока оно ехало
     * пятисоткой, офлайн-очередь приёмки повторяла бы его вечно, а человек
     * шёл искать сломанный сервер.
     *
     * <p>Текст отдаётся только для {@code P0001} — это {@code RAISE EXCEPTION}
     * наших триггеров, написанный по-русски и для человека. Нарушения ключей
     * и ссылок уходят общей формулировкой: в них лежат имена таблиц
     * и колонок, то есть подсказки тому, кто ищет способ забраться внутрь.
     *
     * <p><b>Типов исключения два, и это не перестраховка.</b> Трансляция
     * в спринговое {@code DataIntegrityViolationException} происходит
     * у репозиториев и {@code JdbcTemplate}, а нативный запрос через
     * {@code EntityManager} бросает своё, хибернейтовское — оно шло мимо
     * обработчика и приезжало пятисоткой. Так отвечала гонка двух
     * кладовщиков за последней деталью: склад схема отстояла, а наружу
     * ушла «внутренняя ошибка».
     */
    @ExceptionHandler({
            org.springframework.dao.DataIntegrityViolationException.class,
            org.hibernate.exception.ConstraintViolationException.class})
    public ResponseEntity<ApiError> integrityViolation(Exception e) {

        log.warn("Нарушение целостности", e);
        String message = raiseMessage(e);
        return ResponseEntity.status(HttpStatus.CONFLICT).body(new ApiError(
                message != null ? message : "Операция нарушает целостность данных"));
    }

    /** Текст нашего триггера, если это он. Иначе — пусто. */
    private static String raiseMessage(Throwable e) {
        for (Throwable cause = e; cause != null; cause = cause.getCause()) {
            if (cause instanceof java.sql.SQLException sql
                    && "P0001".equals(sql.getSQLState())) {
                String text = sql.getMessage();
                // Драйвер добавляет к тексту «Где: PL/pgSQL function...» —
                // человеку это лишнее.
                int at = text.indexOf("\n");
                return at < 0 ? text : text.substring(0, at);
            }
        }
        return null;
    }

    /**
     * Не хватает параметра запроса.
     *
     * <p>Это ошибка вызывающего, а не наша: без обработчика она попадала
     * в общий {@code Exception} и уезжала пятисоткой. Шаг развёртывания,
     * забывший передать секрет, видел «внутреннюю ошибку» и шёл искать
     * поломку в приложении — вместо «нет параметра token».
     */
    @ExceptionHandler(org.springframework.web.bind.MissingServletRequestParameterException.class)
    public ResponseEntity<ApiError> missingParameter(
            org.springframework.web.bind.MissingServletRequestParameterException e) {
        return ResponseEntity.badRequest()
                .body(new ApiError("Не указан параметр запроса: " + e.getParameterName()));
    }

    /**
     * Запрос не тем типом или без файла — 400, а не 500.
     *
     * <p>Перенос из прежней системы принимает два файла формой, и запрос
     * без них (или с телом в JSON) отвечал «внутренней ошибкой»: владелец,
     * подавший файлы не тем способом, шёл искать поломку сервера. Ошибка
     * при этом его, а не наша, и сказать надо именно это.
     *
     * <p>Отдельно от {@code MissingServletRequestParameterException}: там
     * нет параметра в адресе, здесь запрос вообще не форма — Spring бросает
     * разные исключения, а до общего {@code Exception} доводить нельзя ни то
     * ни другое.
     */
    @ExceptionHandler({org.springframework.web.multipart.MultipartException.class,
                       org.springframework.web.multipart.support.MissingServletRequestPartException.class})
    public ResponseEntity<ApiError> badUpload(Exception e) {
        log.warn("Загрузка файла не разобрана: {}", e.getMessage());
        return ResponseEntity.badRequest().body(new ApiError(
                "Файлы не переданы: запрос должен быть формой с файлами, а не телом JSON"));
    }

    /**
     * Документ изменил кто-то ещё, пока с ним работали, — 409.
     *
     * <p>На разборке это обычное дело: клиент звонит одному продавцу
     * и приезжает к другому, а сделка одна. Проигравший должен прочитать,
     * что произошло, а не «нечего снимать с резерва» — иначе он пойдёт
     * искать поломку склада, которой нет.
     *
     * <p>Именно 409, а не 500: офлайн-очередь приёмки повторяет только 5xx,
     * а повторять сюда нечего — нужно открыть документ заново и посмотреть,
     * что с ним стало.
     */
    @ExceptionHandler(org.springframework.dao.OptimisticLockingFailureException.class)
    public ResponseEntity<ApiError> concurrentChange(
            org.springframework.dao.OptimisticLockingFailureException e) {
        log.info("Одновременное изменение документа", e);
        return ResponseEntity.status(HttpStatus.CONFLICT).body(new ApiError(
                "Документ изменил другой сотрудник, пока вы с ним работали. "
                        + "Откройте его заново"));
    }

    /**
     * Файл больше предела — 413, а не 500.
     *
     * <p>Владелец, переносящий склад, получал «внутреннюю ошибку» и не мог
     * узнать, что дело в размере: ни в ответе, ни на экране про это ничего
     * не было. Предел назван в сообщении — иначе следующий шаг непонятен.
     */
    @ExceptionHandler(org.springframework.web.multipart.MaxUploadSizeExceededException.class)
    public ResponseEntity<ApiError> tooLarge(
            org.springframework.web.multipart.MaxUploadSizeExceededException e) {
        log.warn("Загрузка превысила предел", e);
        return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE).body(new ApiError(
                "Файл больше допустимого: предел — 64 МБ на файл и 128 МБ на запрос"));
    }

    /**
     * Несуществующий адрес — 404, а не 500.
     *
     * <p>Обработчик {@code Exception} иначе съедает и это: опечатка в пути
     * превращалась во «внутреннюю ошибку сервера». Для офлайн-очереди приёмки
     * разница не косметическая — она повторяет только 5xx, и запрос
     * по несуществующему адресу переотправлялся бы вечно вместо того, чтобы
     * честно лечь в «требует внимания».
     */
    @ExceptionHandler(org.springframework.web.servlet.resource.NoResourceFoundException.class)
    public ResponseEntity<ApiError> notFound(
            org.springframework.web.servlet.resource.NoResourceFoundException e) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND)
                .body(new ApiError("Адрес не найден"));
    }

    /**
     * Адрес есть, а метод не тот — 405, а не 500.
     *
     * <p>Та же причина, что и у 404 выше: очередь приёмки повторяет только
     * 5xx, и запрос неверным методом переотправлялся бы вечно. Всплыло
     * появлением {@code PUT /api/parts/{id}}: до него такой путь был
     * неизвестен вовсе и честно отвечал 404, а с ним POST по тому же адресу
     * стал «методом не поддержан» — и уехал пятисоткой.
     */
    @ExceptionHandler(org.springframework.web.HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<ApiError> methodNotAllowed(
            org.springframework.web.HttpRequestMethodNotSupportedException e) {
        return ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED)
                .body(new ApiError("Метод не поддержан: " + e.getMethod()));
    }

    /**
     * Всё остальное — наша поломка.
     *
     * <p>Наружу уходит общая формулировка: текст исключения может содержать
     * имена таблиц и фрагменты запросов, а это подсказки тому, кто ищет способ
     * забраться внутрь. Подробности остаются в логе.
     */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiError> unexpected(Exception e) {
        if (writes.rejectedByFreeze(e)) {
            return writeFrozen(e);
        }
        log.error("Необработанная ошибка", e);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(new ApiError("Внутренняя ошибка"));
    }

    /**
     * Запись заморожена на время выкладки — 503 со словами, а не 500.
     *
     * <p>Шаг выкладки ставит базе режим «только чтение» и снимает с неё копию
     * (задача 0112): всё записанное после этого в копию бы не попало, поэтому
     * записывать нельзя вовсе, пока трафик не уйдёт на новую сборку. Отказ
     * при этом временный по самой своей природе, и отвечать надо так, чтобы
     * это было видно обоим адресатам: офлайн-очередь приёмки повторяет 5xx
     * сама и дождётся, а продавцу нужны слова — «Внутренняя ошибка» на ровном
     * месте отправила бы его звонить разработчику, а не ждать минуту.
     *
     * <p>Проверка стоит в общем обработчике, а не своим {@code @ExceptionHandler}:
     * отказ базы приезжает обёрнутым в пять разных типов (Hibernate,
     * {@code JdbcTemplate}, менеджер транзакций на коммите), и различает их
     * только код в цепочке причин.
     */
    private static ResponseEntity<ApiError> writeFrozen(Exception e) {
        log.info("Запись отклонена: база заморожена на время выкладки ({})",
                e.getClass().getSimpleName());
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .header(org.springframework.http.HttpHeaders.RETRY_AFTER,
                        WriteFreeze.RETRY_AFTER_SECONDS)
                .body(new ApiError(WriteFreeze.MESSAGE));
    }

    /** Тело ответа об ошибке. */
    public record ApiError(String message) {
    }
}
