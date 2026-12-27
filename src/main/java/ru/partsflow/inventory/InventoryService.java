package ru.partsflow.inventory;

import ru.partsflow.shared.NotFound;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Инвентаризация: сверка факта с учётом.
 *
 * <p>Порядок работы: открыли сессию → она сняла учётный остаток склада →
 * кладовщик вносит фактические количества → завершили пересчёт → посмотрели
 * расхождения → провели. Движения появляются только на последнем шаге и только
 * там, где факт не совпал.
 *
 * <p><b>Главная тонкость — пересчёт не останавливает продажи.</b> На разборке
 * склад работает всегда, «заморозить на день» невозможно. Значит между
 * открытием сессии и проведением остаток легально меняется, и наивная разница
 * «посчитали минус сняли при открытии» превратила бы каждую продажу
 * в недостачу.
 *
 * <p>Поэтому расхождение считается против учётного остатка <b>на момент
 * подсчёта строки</b>: снимок при открытии плюс движения журнала до
 * {@code counted_at}. Журнал неизменяем, так что этот расчёт всегда даёт один
 * и тот же ответ, сколько бы раз его ни повторили.
 */
@Service
public class InventoryService {

    private static final Logger log = LoggerFactory.getLogger(InventoryService.class);

    /**
     * Сентинел «без адреса» для выборки при открытии.
     *
     * <p>{@code cellId == null} значит «любая» (весь склад, как раньше)
     * и не путается с настоящей ячейкой: реальные ячейки нумеруются
     * с единицы ({@code GENERATED ALWAYS AS IDENTITY}), поэтому ноль
     * безопасно означает «cell_id IS NULL» и никогда не совпадёт
     * с существующим идентификатором.
     */
    static final long NO_CELL = 0L;

    private final InventorySessionRepository sessions;
    private final StockLedger ledger;
    private final JdbcTemplate jdbc;
    private final StockReservationRepository reservations;
    private final PartChangeLog partChanges;
    private final org.springframework.transaction.support.TransactionTemplate transactions;

    public InventoryService(InventorySessionRepository sessions,
                            StockLedger ledger,
                            JdbcTemplate jdbc,
                            StockReservationRepository reservations,
                            PartChangeLog partChanges,
                            org.springframework.transaction.support.TransactionTemplate transactions) {
        this.sessions = sessions;
        this.ledger = ledger;
        this.jdbc = jdbc;
        this.reservations = reservations;
        this.partChanges = partChanges;
        this.transactions = transactions;
    }

    /**
     * Открывает инвентаризацию и снимает учётный остаток склада — целиком
     * или одной ячейкой.
     *
     * <p>В строки попадает всё, что учёт считает лежащим в этой выборке.
     * Позиции с нулевым остатком не попадают: инвентаризация отвечает
     * на вопрос «то ли лежит, что мы думаем», а не «нет ли на складе
     * чего-то, чего мы не знаем» — на последний отвечает найденный излишек,
     * вносимый сканом или руками.
     *
     * <p><b>Выборка ячейкой — весь смысл пересчёта одной полки.</b> Документ
     * на весь склад в 33 676 позиций никто не закрывает: обход идёт неделями,
     * а без «Завершить подсчёт» нельзя провести расхождения. Одна полка —
     * это минуты, а не недели.
     *
     * @param cellId {@code null} — весь склад, как раньше; {@link #NO_CELL} —
     *               «без адреса»; иначе — конкретная ячейка, которая обязана
     *               принадлежать этому складу
     */
    @Transactional
    public InventorySession open(Long warehouseId, Long cellId, Long authorId) {
        return openSelected(warehouseId, InventorySelection.location(cellId), authorId);
    }

    @Transactional
    public InventorySession openSelected(Long warehouseId, InventorySelection selection, Long authorId) {
        validateSelection(warehouseId, selection);
        // В пределах компании открытия сериализуются: общий OPEN пересекает любой склад,
        // но два разных одиночных склада по-прежнему разрешены. Замок живёт до конца транзакции.
        jdbc.query("SELECT pg_advisory_xact_lock(hashtext(current_schema() || '.inventory-open'))", rs -> null);
        Long overlapping = jdbc.queryForObject("""
                SELECT count(*) FROM inventory_session
                 WHERE status = 'OPEN'
                   AND (?::bigint IS NULL OR warehouse_id IS NULL OR warehouse_id = ?)""",
                Long.class, warehouseId, warehouseId);
        if (overlapping != null && overlapping > 0) {
            throw new IllegalStateException("На выбранных складах уже идёт пересчёт: две сессии дадут двойную"
                    + " корректировку. Закройте или отмените начатый");
        }
        InventorySession session = new InventorySession(warehouseId, authorId);
        session.select(selection.described(describeSelection(warehouseId, selection)));
        SelectedSql selected = selectedSql(warehouseId, selection);
        jdbc.query("SELECT ps.part_id, ps.qty, ps.cell_id, ps.warehouse_id" + selected.fromWhere()
                        + " ORDER BY ps.warehouse_id, ps.part_id",
                rs -> { session.addLine(rs.getLong("part_id"), rs.getBigDecimal("qty"),
                        rs.getObject("cell_id", Long.class), rs.getLong("warehouse_id")); },
                selected.arguments().toArray());
        return detachable(sessions.saveAndFlush(session));
    }

    @Transactional(readOnly = true)
    public long countPositions(Long warehouseId, Long cellId) {
        return countSelectedPositions(warehouseId, InventorySelection.location(cellId));
    }

    @Transactional(readOnly = true)
    public long countSelectedPositions(Long warehouseId, InventorySelection selection) {
        validateSelection(warehouseId, selection);
        SelectedSql selected = selectedSql(warehouseId, selection);
        Long total = jdbc.queryForObject("SELECT count(*)" + selected.fromWhere(),
                Long.class, selected.arguments().toArray());
        return total == null ? 0 : total;
    }

    private void validateSelection(Long warehouseId, InventorySelection selection) {
        if (warehouseId == null && (selection.mode() != InventorySelection.Mode.LOCATION
                || selection.cellId() != null || selection.zone() != null)) {
            throw new IllegalArgumentException("Для этого отбора выберите склад");
        }
        if (warehouseId != null) requireWarehouse(warehouseId);
        if (selection.cellId() != null && selection.cellId() != NO_CELL) {
            Integer found = jdbc.queryForObject("SELECT count(*) FROM storage_cell WHERE id = ? AND warehouse_id = ?",
                    Integer.class, selection.cellId(), warehouseId);
            if (found == null || found == 0) throw NotFound.CELL.error(selection.cellId());
        }
        if (selection.partNameId() != null) {
            Integer found = jdbc.queryForObject("SELECT count(*) FROM part_name WHERE id = ?",
                    Integer.class, selection.partNameId());
            if (found == null || found == 0) throw NotFound.PART_NAME.error(selection.partNameId());
        }
    }

    private void requireWarehouse(Long warehouseId) {
        Integer found = jdbc.queryForObject("SELECT count(*) FROM warehouse WHERE id = ?", Integer.class, warehouseId);
        if (found == null || found == 0) throw NotFound.WAREHOUSE.error(warehouseId);
    }

    /** Одна запись предиката для числа и снимка. Адрес 0368 относится лишь к реальному складу своей раскладки. */
    private SelectedSql selectedSql(Long warehouseId, InventorySelection selection) {
        List<Object> arguments = new ArrayList<>();
        String from = " FROM part_stock ps JOIN part p ON p.id = ps.part_id"
                + " LEFT JOIN storage_cell c ON c.id = ps.cell_id";
        if (selection.zone() != null) {
            from += " LEFT JOIN LATERAL (SELECT regexp_match(translate("
                    + "CASE WHEN ps.cell_id IS NULL THEN p.section ELSE c.code END, '–—−', '---'), ?) AS parts) address ON true";
            arguments.add(StorageAddress.pattern());
        }
        StringBuilder where = new StringBuilder(" WHERE ps.qty > 0");
        if (warehouseId != null) {
            where.append(" AND ps.warehouse_id = ?");
            arguments.add(warehouseId);
        }
        if (selection.cellId() != null) {
            if (selection.cellId() == NO_CELL) where.append(" AND ps.cell_id IS NULL");
            else {
                where.append(" AND ps.cell_id = ?");
                arguments.add(selection.cellId());
            }
        }
        if (selection.zone() != null) {
            where.append(" AND (address.parts)[1]::integer = ps.warehouse_id");
            Integer[] parts = {selection.zone(), selection.row(), selection.section(), selection.shelf()};
            for (int i = 0; i < parts.length; i++) {
                if (parts[i] == null) break;
                where.append(" AND (address.parts)[").append(i + 2).append("]::integer = ?");
                arguments.add(parts[i]);
            }
        }
        if (selection.mode() == InventorySelection.Mode.PARTS) {
            where.append(" AND p.product_line = 'PART'");
            if (selection.partNameId() != null) {
                where.append(" AND p.part_name_id = ?");
                arguments.add(selection.partNameId());
            }
            if (selection.sideFr() != null) {
                where.append(" AND p.side_fr IN (?, 'BOTH')");
                arguments.add(selection.sideFr());
            }
            if (selection.sideLr() != null) {
                where.append(" AND p.side_lr IN (?, 'BOTH')");
                arguments.add(selection.sideLr());
            }
        }
        if (selection.mode() == InventorySelection.Mode.WHEELS) {
            where.append(" AND EXISTS (SELECT 1 FROM part_wheel wheel WHERE wheel.part_id = p.id");
            if (selection.wheelKind() != null) {
                where.append(" AND wheel.kind = ?");
                arguments.add(selection.wheelKind());
            }
            where.append(")");
        }
        return new SelectedSql(from + where, List.copyOf(arguments));
    }

    private record SelectedSql(String fromWhere, List<Object> arguments) {
    }

    private String describeSelection(Long warehouseId, InventorySelection selected) {
        List<String> words = new ArrayList<>();
        words.add(warehouseId == null ? "Все склады"
                : jdbc.queryForObject("SELECT name FROM warehouse WHERE id = ?", String.class, warehouseId));
        if (selected.mode() == InventorySelection.Mode.LOCATION) {
            if (selected.cellId() != null) {
                words.add(selected.cellId() == NO_CELL ? "без адреса"
                        : jdbc.queryForObject("SELECT code FROM storage_cell WHERE id = ?", String.class, selected.cellId()));
            } else if (selected.zone() == null) words.add(warehouseId == null ? "весь товар" : "весь склад");
            else {
                String[] names = {"зона", "ряд", "секция", "полка"};
                Integer[] parts = {selected.zone(), selected.row(), selected.section(), selected.shelf()};
                for (int i = 0; i < parts.length && parts[i] != null; i++) words.add(names[i] + " " + parts[i]);
            }
        } else if (selected.mode() == InventorySelection.Mode.PARTS) {
            words.add(selected.partNameId() == null ? "Автозапчасти"
                    : jdbc.queryForObject("SELECT name FROM part_name WHERE id = ?", String.class, selected.partNameId()));
            if (selected.sideFr() != null) words.add(ru.partsflow.shared.ValueWords.side(
                    ru.partsflow.shared.ValueWords.Axis.FRONT_REAR, selected.sideFr(), ", "));
            if (selected.sideLr() != null) words.add(ru.partsflow.shared.ValueWords.side(
                    ru.partsflow.shared.ValueWords.Axis.LEFT_RIGHT, selected.sideLr(), ", "));
        } else {
            words.add(selected.wheelKind() == null ? "Шины и диски" : WheelService.kindName(selected.wheelKind()));
        }
        return String.join(" · ", words);
    }

    /**
     * Вносит фактическое количество.
     *
     * <p>Позиция, которой в снимке не было, добавляется строкой с нулевым
     * учётным остатком: это найденный излишек — деталь лежит, а учёт про неё
     * не знает.
     */
    // Без @Transactional намеренно: транзакцией управляет перегрузка ниже —
    // ей нужно повторить подсчёт в новой, когда строку позиции успел завести
    // другой кладовщик. Открытая здесь транзакция стала бы внешней, повтор
    // шёл бы в ней же и падал бы на «transaction is marked rollback-only».
    public InventorySession count(Long sessionId, Long partId, BigDecimal qty, Long authorId) {
        return count(sessionId, partId, qty, authorId, null);
    }

    /**
     * @param countedAgo сколько времени прошло с подсчёта до этого запроса.
     *                   Обязателен для телефона: между подсчётом и приходом
     *                   запроса лежит офлайн-очередь, а расхождение считается
     *                   на момент подсчёта. Поставить время получения запроса
     *                   значит записать всё проданное за это время в излишки
     */
    public InventorySession count(Long sessionId, Long partId, BigDecimal qty,
                                  Long authorId, Duration countedAgo) {
        return countForWarehouse(sessionId, partId, qty, authorId, countedAgo, null);
    }

    /** Прежняя очередь не передаёт склад; в общем документе он всегда явный. */
    public InventorySession countForWarehouse(Long sessionId, Long partId, BigDecimal qty,
                                             Long authorId, Duration countedAgo, Long warehouseId) {
        try {
            return transactions.execute(
                    status -> applyCount(sessionId, partId, qty, authorId, countedAgo, warehouseId));
        } catch (org.springframework.dao.DataIntegrityViolationException
                 | org.hibernate.exception.ConstraintViolationException e) {
            // Позицию, которой не было в снимке, второй кладовщик завёл
            // строкой между нашим чтением и записью — уникальный индекс
            // inventory_line_uk это отбил. Повторяем: теперь строка есть,
            // и подсчёт ляжет на неё.
            //
            // Повтор, а не отказ: посчитать одну позицию дважды законно
            // и последовательно — побеждает последний, — и по скорости
            // нажатия поведение расходиться не должно. А наружу это ехало
            // как «Операция нарушает целостность данных», то есть очередь
            // телефона уводила подсчёт в «требует внимания» и работа
            // кладовщика пропадала.
            //
            // Повтор точечный, а не блокировка сессии на каждый подсчёт:
            // столкновение редкое, а подсчёты идут с нескольких телефонов
            // разом, и общая блокировка замедлила бы их все ради него.
            log.warn("Строку позиции {} в сессии {} завёл кто-то другой — повторяем подсчёт",
                    partId, sessionId);
            return transactions.execute(
                    status -> applyCount(sessionId, partId, qty, authorId, countedAgo, warehouseId));
        }
    }

    private InventorySession applyCount(Long sessionId, Long partId, BigDecimal qty,
                                        Long authorId, Duration countedAgo, Long warehouseId) {
        InventorySession session = require(sessionId);
        if (!session.isOpen()) {
            throw new IllegalStateException(
                    "Считать можно в открытой сессии, а эта в состоянии " + session.getStatus());
        }

        Long effectiveWarehouse = session.getWarehouseId() == null ? warehouseId : session.getWarehouseId();
        if (effectiveWarehouse == null) {
            throw new IllegalArgumentException("Выберите склад для подсчёта в общем документе");
        }
        if (session.getWarehouseId() != null && warehouseId != null
                && !session.getWarehouseId().equals(warehouseId)) {
            throw new IllegalArgumentException("Подсчёт относится к другому складу документа");
        }
        if (session.getWarehouseId() == null) requireWarehouse(effectiveWarehouse);
        InventoryCountLine line = session.getLines().stream()
                .filter(l -> l.getPartId().equals(partId)
                        && effectiveWarehouse.equals(session.warehouseOf(l)))
                .findFirst()
                .orElseGet(() -> session.addLine(partId, BigDecimal.ZERO, null, effectiveWarehouse));

        line.count(qty, authorId, countedAt(session, countedAgo));
        return detachable(sessions.saveAndFlush(session));
    }

    /**
     * Восстанавливает момент подсчёта по давности, а не по времени телефона.
     *
     * <p><b>Абсолютное время устройства брать нельзя.</b> У телефонов врёт
     * не ход часов, а их смещение: сброшенное устройство приходит из ангара
     * с датой другого года, и присланный момент подсчёта окажется либо до
     * открытия сессии, либо в будущем. Давность же измеряется на устройстве
     * надёжно — смещение в ней сокращается, а уход хода за смену незаметен.
     *
     * <p>Отсчёт от времени сервера при получении запроса. Хуже точного времени
     * подсчёта на величину сетевой задержки, то есть на секунды; ошибка часов
     * измеряется годами.
     *
     * <p><b>«Сейчас» спрашивается у базы, а не у приложения.</b> Момент
     * подсчёта стоит посередине окна «открытие — подсчёт», а обе его границы
     * ставит база: {@code started_at} и {@code created_at} движений — это её
     * {@code now()}. Взятый по часам JVM, момент подсчёта сравнивался
     * с чужими часами, и расхождение между ними — на этой машине 87 мс,
     * между разными машинами секунды — переносит движение через границу
     * окна. Проданная сразу после подсчёта деталь тогда считается ушедшей
     * до него, то есть становится недостачей, и её списывают проведением.
     *
     * <p>Расхождение измерено, а не предположено: {@code now()} базы против
     * {@code Instant.now()} приложения дают на машине разработчика 87 мс.
     * В контейнере тестов они совпадают до миллисекунды — поэтому тестом
     * это не закрыть, и сторожем остаётся само правило «обе границы окна
     * спрашиваются у одних часов».
     */
    private Instant countedAt(InventorySession session, Duration countedAgo) {
        // Через Timestamp, а не Instant.class: `getObject(..., Instant.class)`
        // драйвер Postgres для timestamptz не умеет — «conversion ... not
        // supported», и падает весь подсчёт.
        Instant now = jdbc.queryForObject("SELECT now()", java.sql.Timestamp.class)
                .toInstant();
        if (countedAgo == null || countedAgo.isNegative()) {
            return now;
        }
        Instant counted = now.minus(countedAgo);
        if (counted.isBefore(session.getStartedAt())) {
            // Подсчёт якобы раньше открытия сессии: давность посчитана неверно.
            // Отвергать нельзя — кладовщик уже прошёл полку, и работа пропадёт;
            // сравним со снимком, как это делалось до появления телефона.
            log.warn("Подсчёт в сессии {}: давность {} уводит раньше её открытия",
                    session.getId(), countedAgo);
            return session.getStartedAt();
        }
        return counted;
    }

    @Transactional
    public InventorySession finishCounting(Long sessionId) {
        InventorySession session = require(sessionId);
        session.finishCounting();
        return detachable(sessions.saveAndFlush(session));
    }

    /**
     * Подтягивает строки перед выходом сессии за границу транзакции.
     *
     * <p>{@code open-in-view} выключен намеренно, а представление сессии
     * считает строки и посчитанные из них: сессия, отданная контроллеру
     * с ленивой коллекцией, превращается в {@code LazyInitializationException},
     * то есть в пятисотку — а офлайн-очередь повторяет 5xx вечно.
     *
     * <p>Тесты, зовущие сервис изнутри своей транзакции, этого не видят вовсе:
     * там коллекция инициализируется сама. Нужен прогон через HTTP, и
     * {@code InventoryHttpTest} заведён именно для этого. Поймано живым
     * прогоном на «завершить подсчёт»: открытие и подсчёт проходили, потому
     * что оба трогают строки по делу, а завершение — нет.
     */
    private InventorySession detachable(InventorySession session) {
        session.getLines().size();
        return session;
    }

    /**
     * Строки сессии с наименованиями — лист обхода для телефона.
     *
     * <p>Отдаётся целиком, одним запросом, при открытии сессии. Пересчёт идёт
     * по полкам в ангаре, где связи нет, поэтому подгружать строки по мере
     * обхода нельзя: кладовщик упрётся в пустой экран ровно там, где работает.
     * Пятьдесят тысяч позиций — это несколько мегабайт, и скачиваются они
     * за столом, где сессию и открывают.
     *
     * <p>Читается напрямую, а не через сущности: строки нужны только для показа,
     * а поднимать ради этого весь агрегат сессии в память незачем.
     */
    @Transactional(readOnly = true)
    public List<Line> lines(Long sessionId) {
        InventorySession session = require(sessionId);
        boolean global = session.getWarehouseId() == null;
        String table = global ? "inventory_warehouse_line" : "inventory_line";
        String warehouse = global ? "l.warehouse_id, w.name AS warehouse_name,"
                : "NULL::bigint AS warehouse_id, NULL::text AS warehouse_name,";
        return jdbc.query("SELECT l.part_id, l.qty_expected, l.qty_counted, l.cell_id, " + warehouse
                        + " p.number, p.title, p.condition, p.is_archived, c.code AS cell_code, "
                        + ru.partsflow.inventory.PartNaming.primaryOemSql("p")
                        + " FROM " + table + " l JOIN inventory_session s ON s.id = l.session_id"
                        + " JOIN part p ON p.id = l.part_id LEFT JOIN storage_cell c ON c.id = l.cell_id"
                        + (global ? " JOIN warehouse w ON w.id = l.warehouse_id" : "")
                        + " WHERE l.session_id = ? AND s.warehouse_id IS " + (global ? "NULL" : "NOT NULL")
                        + " ORDER BY " + (global ? "w.name, " : "") + "c.code NULLS LAST, p.title, p.id",
                (rs, i) -> new Line(rs.getLong("part_id"), rs.getLong("number"),
                        rs.getString("title"), rs.getString("condition"),
                        rs.getString(ru.partsflow.inventory.PartNaming.OEM_COLUMN),
                        rs.getObject("cell_id", Long.class), rs.getString("cell_code"),
                        rs.getBigDecimal("qty_expected"), rs.getBigDecimal("qty_counted"),
                        rs.getObject("warehouse_id", Long.class), rs.getString("warehouse_name"),
                        rs.getBoolean("is_archived")), sessionId);
    }

    /**
     * Точное продолжение сохранённого отбора. У прежнего документа selection=NULL:
     * только для него остаётся прежняя приблизительная сверка ячейки по строкам.
     */
    @Transactional(readOnly = true)
    public Optional<InventorySession> openSessionOf(Long warehouseId, Long cellId) {
        // Старый клиент не знает режима и трактует «Любая» как более широкий отбор.
        // Новые виды ему не подставляем; новый UI пользуется точным openSelectedSession.
        return sessions.findByWarehouseIdAndStatus(warehouseId, InventorySession.SessionStatus.OPEN).stream()
                .filter(session -> session.getSelection() == null
                        || (session.getSelection().mode() == InventorySelection.Mode.LOCATION
                            && session.getSelection().zone() == null))
                .filter(session -> matchesSelection(session, cellId))
                .findFirst().map(this::detachable);
    }

    @Transactional(readOnly = true)
    public Optional<InventorySession> openSelectedSession(Long warehouseId, InventorySelection selection) {
        validateSelection(warehouseId, selection);
        return sessions.findByWarehouseIdAndStatus(warehouseId, InventorySession.SessionStatus.OPEN).stream()
                .filter(session -> session.getSelection() == null
                        ? selection.mode() == InventorySelection.Mode.LOCATION && selection.zone() == null
                            && matchesSelection(session, selection.cellId())
                        : session.getSelection().sameConditions(selection))
                .findFirst().map(this::detachable);
    }

    private boolean matchesSelection(InventorySession session, Long cellId) {
        if (cellId == null) {
            return true;
        }
        List<InventoryCountLine> lines = session.getLines();
        if (lines.isEmpty()) {
            // Выборка без единой позиции (пустая ячейка) не говорит ничего
            // о том, чем она была открыта — пропустить кладовщика дальше
            // дешевле, чем заставить его вслепую гадать со «складом занят».
            return true;
        }
        Long wanted = cellId == NO_CELL ? null : cellId;
        return lines.stream().allMatch(line -> java.util.Objects.equals(line.getCellId(), wanted));
    }

    /**
     * Сколько строк журнала отдаётся разом.
     *
     * <p>Предел нужен не ради экрана, а ради базы: у ориентира журнал
     * инвентаризаций — 1 924 документа, и пересчёт всего склада у клиента
     * с 36 тысячами позиций даёт 36 тысяч строк {@code inventory_line}.
     * Без предела каждое переключение воронки собирало бы счётчики по всему
     * журналу целиком, то есть по сотням тысяч строк — при том что человек
     * смотрит первый экран.
     *
     * <p>Двести, а не пятьдесят: журнал листают глазами сверху вниз, ища
     * «когда эту полку считали в последний раз», и при пересчёте полки
     * через день двести строк — это больше года работы. Число названо
     * в подвале честно: показанное меньше найденного — экран об этом
     * говорит, а не молчит.
     */
    private static final int SESSION_PAGE = 200;

    /**
     * Список пересчётов — владелец находит любой, не только открытый.
     *
     * <p>До этого экран умел искать сессию только по складу через {@link
     * #openSessionOf}, то есть исключительно открытую: проведённый вчера
     * пересчёт открыть было нельзя ни списком, ни по номеру, хотя журнал
     * склада на него ссылается ({@code ref_type = 'INVENTORY'}). Список
     * читается напрямую, а не через сущности — по той же причине, что
     * и лист обхода: строки нужны только для показа.
     *
     * <p><b>Статусов в воронке несколько, а не один.</b> «Выполненные» — это
     * и {@code COUNTED}, и {@code APPLIED}: нормально закрытый пересчёт
     * всегда проведён, и воронка, накрывающая один лишь {@code COUNTED},
     * отвечала бы пустотой на главный вопрос журнала — «когда эту полку
     * считали в последний раз». Группировку задаёт экран
     * ({@code SESSION_FUNNEL}), сервер просто отбирает по набору.
     *
     * @param statuses фильтр воронки; пусто — все статусы разом
     */
    @Transactional(readOnly = true)
    public SessionPage listSessions(List<InventorySession.SessionStatus> statuses) {
        if (statuses.isEmpty()) {
            return new SessionPage(querySummaries("", SESSION_PAGE),
                    jdbc.queryForObject("SELECT count(*) FROM inventory_session", Long.class));
        }
        String where = " WHERE s.status IN (%s)".formatted(
                String.join(", ", java.util.Collections.nCopies(statuses.size(), "?")));
        Object[] params = statuses.stream().map(Enum::name).toArray();
        return new SessionPage(querySummaries(where, SESSION_PAGE, params),
                jdbc.queryForObject("SELECT count(*) FROM inventory_session s" + where,
                        Long.class, params));
    }

    /** Одна сессия любого статуса — карточка списка открывает её нажатием на строку. */
    @Transactional(readOnly = true)
    public SessionSummary sessionSummary(Long sessionId) {
        List<SessionSummary> found = querySummaries(" WHERE s.id = ?", 1, sessionId);
        if (found.isEmpty()) {
            // Словом экрана, а не базы: вкладка называется «Пересчёт»,
            // и «Инвентаризация не найдена» человек читает как сообщение
            // о чём-то другом.
            throw NotFound.INVENTORY_SESSION.error(sessionId);
        }
        return found.get(0);
    }

    private List<SessionSummary> querySummaries(String where, int limit, Object... params) {
        // %s, а не склейка текстовых блоков "..." + where + "...": закрывающие
        // кавычки второго блока стоят на строке содержимого, и стрипается весь
        // отступ — «?» и «GROUP» слипаются в «?GROUP» без единого пробела между
        // ними, а компилятор молчит. Уже ловили это дважды на других запросах.
        //
        // Отбор страницы стоит отдельным шагом (page), а счётчики считаются
        // только по ней: соединение с inventory_line до предела прошло бы
        // по всем строкам журнала — у клиента, пересчитывающего склад
        // целиком, это 36 тысяч строк на документ.
        //
        // Адреса нужны лишь прежним документам без selection: новые показывают
        // подпись-снимок. Оба физических набора читаются только в режиме своего заголовка.
        String sql = """
                WITH page AS (
                    SELECT s.id
                      FROM inventory_session s
                    %s
                     ORDER BY s.id DESC
                     LIMIT %d
                ), selected_lines AS (
                    SELECT l.session_id, l.part_id, l.qty_counted, l.cell_id
                      FROM inventory_line l JOIN page ON page.id = l.session_id
                      JOIN inventory_session owner ON owner.id = l.session_id
                     WHERE owner.warehouse_id IS NOT NULL
                    UNION ALL
                    SELECT l.session_id, l.part_id, l.qty_counted, l.cell_id
                      FROM inventory_warehouse_line l JOIN page ON page.id = l.session_id
                      JOIN inventory_session owner ON owner.id = l.session_id
                     WHERE owner.warehouse_id IS NULL
                )
                SELECT s.id, s.warehouse_id, COALESCE(w.name, 'Все склады') AS warehouse_name, s.status,
                       s.started_at, s.applied_at, s.note, s.counter_note,
                       s.selection->>'description' AS selection_description,
                       count(l.part_id) AS lines_count,
                       count(l.qty_counted) AS counted_count,
                       count(DISTINCT l.cell_id) AS placed_cells,
                       min(l.cell_id) AS one_cell,
                       bool_or(l.part_id IS NOT NULL AND l.cell_id IS NULL) AS has_unplaced
                  FROM inventory_session s
                  LEFT JOIN warehouse w ON w.id = s.warehouse_id
                  LEFT JOIN selected_lines l ON l.session_id = s.id
                 WHERE s.id IN (SELECT id FROM page)
                 GROUP BY s.id, s.warehouse_id, w.name, s.status, s.started_at, s.applied_at,
                          s.note, s.counter_note
                 ORDER BY s.id DESC""".formatted(where, limit);
        List<SummaryRow> rows = jdbc.query(sql,
                (rs, i) -> new SummaryRow(rs.getLong("id"), rs.getObject("warehouse_id", Long.class),
                        rs.getString("warehouse_name"),
                        InventorySession.SessionStatus.valueOf(rs.getString("status")),
                        rs.getTimestamp("started_at").toInstant(),
                        rs.getTimestamp("applied_at") == null
                                ? null : rs.getTimestamp("applied_at").toInstant(),
                        rs.getInt("lines_count"), rs.getLong("counted_count"),
                        rs.getString("note"),
                        rs.getString("counter_note"),
                        rs.getInt("placed_cells"),
                        rs.getObject("one_cell") == null ? null : rs.getLong("one_cell"),
                        rs.getBoolean("has_unplaced"), rs.getString("selection_description")),
                params);

        Map<Long, String> codes = cellCodesOf(rows);
        return rows.stream()
                .map(r -> new SessionSummary(r.id(), r.warehouseId(), r.warehouseName(),
                        r.selectionDescription() == null ? r.warehouseName() + " · " + selectionOf(r, codes) : r.selectionDescription(),
                        r.status(), r.startedAt(), r.appliedAt(), r.lines(), r.counted(), r.note(),
                        r.counterNote()))
                .toList();
    }

    /**
     * Комментарий человека к пересчёту — то, ради чего в журнал заходят.
     *
     * <p>Это комментарий сводящего расхождения (роли — в {@code
     * InventoryController.COMMENTS}): номер и дата говорят, что документ был,
     * а «83619 не найден» — зачем его открывали. У того, кто ходил по полкам,
     * своё поле — {@link #changeCounterNote}.
     *
     * <p>Правило «пока не закрыт» держит сама сессия ({@link
     * InventorySession#changeNote}), а не проверка здесь: инвариант должен
     * жить в одном месте, иначе второй вызывающий его обойдёт.
     */
    @Transactional
    public InventorySession changeNote(Long sessionId, String note) {
        InventorySession session = require(sessionId);
        session.changeNote(note);
        return detachable(sessions.saveAndFlush(session));
    }

    /**
     * Комментарий ходившего — с телефона, через офлайн-очередь (задача 0169).
     *
     * <p><b>Идемпотентность по ключу клиента, и ключ ставится одной
     * инструкцией.</b> Очередь не отличает «получилось только что»
     * от «получилось в прошлый раз» и повторяет запись, пока не получит
     * ответ. Повтор обязан ответить успехом и <b>не</b> править поле:
     * иначе опоздавший повтор первой записи затёр бы то, что написали
     * после неё. {@code INSERT ... ON CONFLICT DO NOTHING} отвечает числом
     * строк — ноль значит повтор, — и одновременные повторы не проходят
     * проверку оба, как проходили проверку чтением приёмка, ссылка на снимок
     * и заказ с площадки: второй ждёт первого и получает ноль, а не отказ
     * уникального индекса.
     *
     * <p>Существование сессии проверяется до ключа: иначе чужой номер
     * доехал бы до внешней ссылки и вернулся «нарушением целостности».
     * А сама сессия читается после него — одновременный повтор, дождавшийся
     * первого, обязан увидеть уже записанный текст.
     *
     * <p>Отказ закрытому пересчёту откатывает транзакцию вместе с ключом:
     * непринятая запись ключа не занимает. А повтор записи, принятой
     * до закрытия, отвечает успехом — она сделана.
     */
    @Transactional
    public InventorySession changeCounterNote(Long sessionId, String note, String requestId) {
        if (!sessions.existsById(sessionId)) {
            throw NotFound.INVENTORY_SESSION.error(sessionId);
        }
        int fresh = jdbc.update("""
                INSERT INTO inventory_note_request (request_id, session_id) VALUES (?, ?)
                ON CONFLICT (request_id) DO NOTHING""", requestId, sessionId);
        InventorySession session = require(sessionId);
        if (fresh == 0) {
            log.info("Повтор комментария ходившего {} к пересчёту {} — поле не трогаем",
                    requestId, sessionId);
            return detachable(session);
        }
        session.changeCounterNote(note);
        return detachable(sessions.saveAndFlush(session));
    }

    /**
     * Подпись только прежнего документа с selection=NULL. Его исходные условия неизвестны,
     * поэтому не дозаполняем историю догадкой из сегодняшнего справочника.
     */
    private String selectionOf(SummaryRow row, Map<Long, String> codes) {
        int distinct = row.placedCells() + (row.hasUnplaced() ? 1 : 0);
        if (distinct != 1) {
            return "весь склад";
        }
        if (row.hasUnplaced()) {
            return "без адреса";
        }
        Long cellId = row.oneCell();
        return codes.getOrDefault(cellId, "неизвестная ячейка");
    }

    /** Коды ячеек только тех сессий страницы, у которых выборка — одна ячейка. */
    private Map<Long, String> cellCodesOf(List<SummaryRow> rows) {
        List<Long> cellIds = rows.stream()
                .filter(r -> r.placedCells() == 1 && !r.hasUnplaced())
                .map(SummaryRow::oneCell)
                .filter(java.util.Objects::nonNull)
                .distinct()
                .toList();
        if (cellIds.isEmpty()) {
            return Map.of();
        }
        String cellIn = cellIds.stream().map(String::valueOf)
                .collect(java.util.stream.Collectors.joining(","));
        Map<Long, String> codes = new HashMap<>();
        jdbc.query("SELECT id, code FROM storage_cell WHERE id IN (" + cellIn + ")",
                rs -> { codes.put(rs.getLong("id"), rs.getString("code")); });
        return codes;
    }

    /**
     * @param placedCells  сколько разных ячеек встречено в строках (NULL не в счёт)
     * @param oneCell      наименьшая из них — она же единственная, когда {@code placedCells == 1}
     * @param hasUnplaced  есть ли строки без ячейки
     */
    private record SummaryRow(Long id, Long warehouseId, String warehouseName,
                              InventorySession.SessionStatus status,
                              Instant startedAt, Instant appliedAt,
                              int lines, long counted, String note, String counterNote,
                              int placedCells, Long oneCell, boolean hasUnplaced, String selectionDescription) {
    }

    /**
     * Страница журнала: показанное и сколько всего есть в воронке.
     *
     * <p>Общее число едет вместе со страницей — как у витрины склада
     * и вкладки колёс. Подвал обязан говорить, сколько пересчётов в воронке,
     * а не сколько строк влезло: счётчик, считающий показанное, врёт ровно
     * на то, чего не видно, и узнать об этом по экрану нельзя никак.
     */
    public record SessionPage(List<SessionSummary> rows, long total) {
    }

    /**
     * Строка списка пересчётов — то, что видно в таблице и в карточке одной
     * сессии, без захода в строки.
     *
     * @param selection склад и ячейка словами: «Основной · A-01-03»,
     *                  «Основной · весь склад» или «Основной · без адреса»
     * @param note      комментарий человека или {@code null}, если его нет.
     *                  Пустой строки тут не бывает — см. {@link
     *                  InventorySession#changeNote}
     * @param counterNote комментарий того, кто ходил по полкам, или {@code
     *                  null}. Отдельное поле, а не общее с {@code note}:
     *                  экран подписывает их «ходивший» и «сводивший»
     *                  (задача 0169)
     */
    public record SessionSummary(Long id, Long warehouseId, String warehouseName, String selection,
                                 InventorySession.SessionStatus status,
                                 Instant startedAt, Instant appliedAt,
                                 int lines, long counted, String note, String counterNote) {
    }

    /**
     * Код детали → позиция, по всему складу сессии (не только по её выборке).
     *
     * <p>Отдаётся целиком, как и лист обхода: скан обязан работать без связи,
     * а различить «деталь лежит в другой ячейке этого же склада» (группа
     * «С проблемами») и «код не найден на этом складе» может только клиент,
     * у которого есть весь список кодов склада, а не только выбранной ячейки.
     */
    @Transactional(readOnly = true)
    public List<WarehouseCode> warehouseCodes(Long sessionId) {
        InventorySession session = require(sessionId);
        boolean global = session.getWarehouseId() == null;
        String warehouse = global ? "ps.warehouse_id, w.name AS warehouse_name,"
                : "NULL::bigint AS warehouse_id, NULL::text AS warehouse_name,";
        String sql = "SELECT p.id AS part_id, p.number, p.title, p.condition, p.is_archived, p.public_code, p.barcode,"
                + " ps.cell_id, c.code AS cell_code, " + warehouse
                + ru.partsflow.inventory.PartNaming.primaryOemSql("p")
                + " FROM part_stock ps JOIN part p ON p.id = ps.part_id"
                + " JOIN warehouse w ON w.id = ps.warehouse_id LEFT JOIN storage_cell c ON c.id = ps.cell_id"
                + " WHERE ps.qty > 0" + (global ? "" : " AND ps.warehouse_id = ?")
                + " ORDER BY ps.warehouse_id, ps.part_id";
        return jdbc.query(sql, (rs, i) -> new WarehouseCode(rs.getLong("part_id"), rs.getLong("number"),
                rs.getString("title"), rs.getString("condition"),
                rs.getString(ru.partsflow.inventory.PartNaming.OEM_COLUMN),
                rs.getString("public_code"), rs.getString("barcode"),
                rs.getObject("cell_id", Long.class), rs.getString("cell_code"),
                rs.getObject("warehouse_id", Long.class), rs.getString("warehouse_name"), rs.getBoolean("is_archived")),
                global ? new Object[]{} : new Object[]{session.getWarehouseId()});
    }

    /**
     * Строка кода детали для сканера — код товара и владельческий штрихкод разом.
     *
     * @param number порядковый номер позиции (задача 0168). Отсканированная
     *               деталь, которой не было в листе обхода, заводится строкой
     *               обхода из этой записи — и без номера такая строка оказалась
     *               бы единственной в листе, которую нечем назвать вслух
     * @param condition состояние кодом (задача 0318): из этой записи заводится
     *                  строка листа обхода, и она обязана нести его так же, как
     *                  строки, пришедшие с сервера
     * @param primaryOem основной номер производителя (задача 0329) — по той же
     *                   причине: строка «вне списка» обязана нести его, как
     *                   строки листа обхода
     */
    public record WarehouseCode(Long partId, Long number, String title, String condition,
                                String primaryOem, String publicCode, String barcode,
                                Long cellId, String cellCode, Long warehouseId, String warehouseName, boolean archived) {
    }

    /**
     * Расхождения: что не сошлось и на сколько.
     *
     * <p>Считается по журналу, поэтому одинаково до и после проведения — можно
     * показать кладовщику, дать пересчитать спорные полки и посмотреть снова.
     */
    @Transactional(readOnly = true)
    public List<DiscrepancyLine> discrepancies(Long sessionId) {
        InventorySession session = require(sessionId);

        List<InventoryCountLine> lines = session.countedLines().stream()
                .filter(line -> discrepancyOf(session, line).delta().signum() != 0)
                .toList();
        // Наименования одним запросом на всю выдачу, а не по строке:
        // «деталь 4» отправит кладовщика искать её самому, а расхождений
        // на большом складе бывают десятки.
        Map<Long, PartNaming> naming = namingOf(
                lines.stream().map(InventoryCountLine::getPartId).distinct().toList());
        Map<Long, String> warehouseNames = warehouseNamesOf(lines);

        return lines.stream()
                .map(line -> {
                    Discrepancy d = discrepancyOf(session, line);
                    PartNaming named = naming.get(d.partId());
                    return new DiscrepancyLine(d.partId(),
                            named == null ? null : named.number(),
                            named == null ? null : named.title(),
                            named == null ? null : named.condition(),
                            named == null ? null : named.primaryOem(),
                            d.qtyExpectedAtOpen(), d.qtyExpectedAtCount(), d.qtyCounted(),
                            d.delta(), d.isShortage(), line.isApplied(), line.getWarehouseId(),
                            line.getWarehouseId() == null ? null : warehouseNames.get(line.getWarehouseId()),
                            named != null && named.archived());
                })
                .toList();
    }

    private Map<Long, String> warehouseNamesOf(List<InventoryCountLine> lines) {
        List<Long> ids = lines.stream().map(InventoryCountLine::getWarehouseId)
                .filter(java.util.Objects::nonNull).distinct().toList();
        if (ids.isEmpty()) return Map.of();
        String in = ids.stream().map(String::valueOf).collect(java.util.stream.Collectors.joining(","));
        Map<Long, String> names = new HashMap<>();
        jdbc.query("SELECT id, name FROM warehouse WHERE id IN (" + in + ")", rs -> {
            names.put(rs.getLong("id"), rs.getString("name"));
        });
        return names;
    }

    private Map<Long, PartNaming> namingOf(List<Long> partIds) {
        if (partIds.isEmpty()) {
            return Map.of();
        }
        Map<Long, PartNaming> naming = new HashMap<>();
        // Числа подставляются в текст запроса, а не параметрами: они пришли
        // из базы как long, а не из запроса пользователя, и списки бывают
        // в сотни позиций — на каждую по параметру Postgres не обязан
        // готовить свой план.
        String in = partIds.stream().map(String::valueOf)
                .collect(java.util.stream.Collectors.joining(","));
        // Номер и наименование одним запросом: второй проход по тем же
        // строкам ради номера — это ещё один повод разойтись с первым.
        jdbc.query("SELECT p.id, p.number, p.title, p.condition, p.is_archived, "
                        + ru.partsflow.inventory.PartNaming.primaryOemSql("p")
                        + " FROM part p WHERE p.id IN (" + in + ")",
                rs -> {
                    naming.put(rs.getLong("id"),
                            new PartNaming(rs.getLong("number"), rs.getString("title"),
                                    rs.getString("condition"),
                                    rs.getString(ru.partsflow.inventory.PartNaming.OEM_COLUMN), rs.getBoolean("is_archived")));
                });
        return naming;
    }

    /**
     * Как позицию зовут человеку: номер вслух, наименование и состояние глазами
     * (состояние — задача 0318: недостачу считают по конкретной детали, а новая
     * и б/у с одним наименованием — разные), основной номер производителя
     * (задача 0329: по нему деталь опознают, когда наименование у двух одно).
     *
     * <p>Имя совпадает с классом {@code inventory.PartNaming} — отсюда полные
     * имена выше: тот отвечает за выражение основного номера, этот только
     * держит строку.
     */
    private record PartNaming(Long number, String title, String condition, String primaryOem, boolean archived) {
    }

    /**
     * Строка расхождения для человека.
     *
     * @param number  порядковый номер позиции — им кладовщик называет деталь
     *                тому, кто сводит расхождения; публичного кода здесь
     *                нет вовсе (задача 0168)
     * @param applied проведена ли строка. После проведения расхождение
     *                не исчезает — оно считается на момент подсчёта,
     *                а корректировка записана позже, — и без этой отметки
     *                экран показывает «скорректировано» рядом с той же
     *                минусовой строкой
     * @param condition состояние кодом (задача 0318); слово ставит экран
     * @param primaryOem основной номер производителя как хранится (задача 0329);
     *                   основного нет — пусто, кросс-номер не подставляется
     */
    public record DiscrepancyLine(Long partId, Long number, String title, String condition,
                                  String primaryOem, BigDecimal qtyExpectedAtOpen, BigDecimal qtyExpectedAtCount,
                                  BigDecimal qtyCounted, BigDecimal delta,
                                  boolean shortage, boolean applied, Long warehouseId, String warehouseName, boolean archived) {
    }

    /**
     * Проводит инвентаризацию: пишет корректировки на расхождения.
     *
     * <p>Сошедшиеся позиции движений не порождают — движение на ноль БД
     * отвергнет, да и журнал не должен пухнуть от записей «всё в порядке».
     *
     * <p><b>Построчно, а не «всё или ничего».</b> Недостачу по детали,
     * обещанной покупателю, списать нельзя: остаток уйдёт ниже резерва,
     * и это отобьёт триггер склада. Останавливать из-за неё всю
     * инвентаризацию значит держать сорок посчитанных полок непроведёнными,
     * пока продавец говорит с покупателем, — а кладовщик, который считал,
     * снять резерв не может по роли.
     *
     * <p>Поэтому проводится всё, что можно, застрявшие строки остаются
     * непроведёнными и возвращаются списком, а сессия не закрывается.
     * Повтор после снятия резерва допишет только их: проведённая строка
     * второй корректировки не породит.
     */
    @Transactional
    public Applied apply(Long sessionId) {
        // Строка сессии берётся под блокировку: отметку applied_at два
        // одновременных проведения читают пустой оба и списывают недостачу
        // дважды. Подробности — у findByIdForUpdate.
        InventorySession session = sessions.findByIdForUpdate(sessionId).orElseThrow(
                () -> NotFound.INVENTORY_SESSION.error(sessionId));
        Instant now = Instant.now();

        int adjusted = 0;
        List<String> blocked = new ArrayList<>();
        Map<Long, String> warehouseNames = warehouseNamesOf(session.getLines());

        for (InventoryCountLine line : session.countedLines()) {
            if (line.isApplied()) {
                continue;
            }
            Discrepancy d = discrepancyOf(session, line);
            if (d.delta().signum() == 0) {
                line.markApplied(now);
                continue;
            }
            if (d.delta().signum() < 0) {
                BigDecimal available = reservations.availableQuantity(
                        d.partId(), session.warehouseOf(line));
                if (available.compareTo(d.delta().abs()) < 0) {
                    String refusal = describePromised(d.partId(), session.warehouseOf(line), available, d.delta().abs());
                    blocked.add(session.getWarehouseId() == null
                            ? warehouseNames.get(line.getWarehouseId()) + " · " + refusal : refusal);
                    continue;
                }
            }
            ledger.record(StockMovement.inventoryAdjust(
                    d.partId(), d.delta(), session.warehouseOf(line), sessionId));
            // Недостача обнуляет остаток и списывает карточку: на площадке
            // она обязана стать недоступной, а не ждать полного прайса.
            partChanges.changed(d.partId());
            line.markApplied(now);
            adjusted++;
        }

        session.apply(now);
        sessions.saveAndFlush(session);

        if (adjusted > 0 || !blocked.isEmpty()) {
            log.info("Инвентаризация {} на складе {}: скорректировано {}, застряло {}",
                    sessionId, session.getWarehouseId(), adjusted, blocked.size());
        }
        return new Applied(adjusted, blocked);
    }

    /**
     * @param adjusted сколько позиций скорректировано
     * @param blocked  что не проведено и почему: недостача по детали, которую
     *                 держит резерв. Снимет продавец — повтор допишет
     */
    public record Applied(int adjusted, List<String> blocked) {
    }

    /** Называет деталь и сделку: «деталь 4» отправит кладовщика искать самому. */
    private String describePromised(Long partId, Long warehouseId, BigDecimal available, BigDecimal needed) {
        String title = jdbc.query("SELECT title FROM part WHERE id = ?",
                rs -> rs.next() ? rs.getString(1) : null, partId);
        List<Long> deals = jdbc.queryForList("""
                SELECT DISTINCT d.number FROM deal_item i
                  JOIN deal d ON d.id = i.deal_id
                 WHERE i.part_id = ? AND i.warehouse_id = ? AND i.status = 'RESERVED'
                 ORDER BY d.number""", Long.class, partId, warehouseId);

        return "«%s»: не хватает %s, свободно %s%s".formatted(
                title == null ? "удалённая позиция" : title,
                needed.stripTrailingZeros().toPlainString(),
                available.stripTrailingZeros().toPlainString(),
                promisedBy(deals));
    }

    /**
     * Сделки называются числом и решёткой, а множественное число — словом.
     *
     * <p>Перечень под словом в единственном числе («по сделке 1, 14») читается
     * как один документ с составным номером, и кладовщик идёт искать
     * несуществующую сделку. А идёт он по этой строке действовать — снимать
     * резерв, — так что она обязана называть документы так, как их спросят
     * у продавца.
     */
    // Видимость пакета — ради теста: проверяется формулировка,
    // а не путь к базе, и городить две сделки в фикстуре ради строки незачем.
    static String promisedBy(List<Long> deals) {
        if (deals.isEmpty()) {
            return "";
        }
        String numbers = deals.stream()
                .map(number -> "№" + number)
                .collect(java.util.stream.Collectors.joining(", "));
        return deals.size() == 1
                ? ", обещана по сделке " + numbers
                : ", обещана по сделкам " + numbers;
    }

    @Transactional
    public InventorySession cancel(Long sessionId) {
        InventorySession session = require(sessionId);
        session.cancel();
        return detachable(sessions.saveAndFlush(session));
    }

    /**
     * Расхождение по строке.
     *
     * <p>Сравнивается не со снимком при открытии, а с учётным остатком
     * на момент подсчёта: снимок плюс движения журнала за окно
     * «открытие — подсчёт». Иначе проданная во время пересчёта деталь
     * выглядела бы недостачей.
     */
    private Discrepancy discrepancyOf(InventorySession session, InventoryCountLine line) {
        BigDecimal movedBeforeCount = warehouseDelta(
                line.getPartId(), session.warehouseOf(line),
                session.getStartedAt(), line.getCountedAt());

        BigDecimal expectedAtCount = line.getQtyExpected().add(movedBeforeCount);
        BigDecimal delta = line.getQtyCounted().subtract(expectedAtCount);

        return new Discrepancy(line.getPartId(), line.getQtyExpected(), expectedAtCount,
                line.getQtyCounted(), delta);
    }

    /**
     * Изменение остатка детали на складе за окно времени — по журналу движений.
     *
     * <p>Считается так же, как это делает триггер остатка: расход по складу
     * источника, приход по складу приёмника. Смотреть на знак {@code qty_delta}
     * нельзя — у перемещения он положительный, а для склада-источника это
     * расход.
     */
    private BigDecimal warehouseDelta(Long partId, Long warehouseId, Instant from, Instant to) {
        BigDecimal delta = jdbc.queryForObject("""
                SELECT COALESCE(sum(
                           CASE WHEN to_warehouse_id = ?   THEN abs(qty_delta) ELSE 0 END
                         - CASE WHEN from_warehouse_id = ? THEN abs(qty_delta) ELSE 0 END
                       ), 0)
                  FROM stock_movement
                 WHERE part_id = ?
                   AND created_at > ?
                   AND created_at <= ?""",
                BigDecimal.class,
                warehouseId, warehouseId, partId,
                java.sql.Timestamp.from(from), java.sql.Timestamp.from(to));

        return delta == null ? BigDecimal.ZERO : delta;
    }

    private InventorySession require(Long sessionId) {
        return sessions.findById(sessionId).orElseThrow(
                () -> NotFound.INVENTORY_SESSION.error(sessionId));
    }

    /**
     * Расхождение по позиции.
     *
     * @param qtyExpectedAtOpen  учёт на момент открытия сессии
     * @param qtyExpectedAtCount учёт на момент подсчёта — с ним и сравнивают
     * @param delta              что уйдёт корректировкой: минус недостача, плюс излишек
     */
    /**
     * Строка листа обхода. {@code qtyCounted} пусто — до полки не дошли.
     *
     * @param number порядковый номер позиции (задача 0168): найдя на полке
     *               не то, кладовщик называет деталь вслух тому, кто сводит
     *               расхождения, — а публичного кода в листе обхода нет вовсе
     * @param condition состояние кодом («USED», «CONTRACT»; задача 0318) — слово
     *                  ставит экран. Кладовщик ищет на полке конкретную деталь,
     *                  а «Фара Toyota Camry» новая и б/у лежат рядом
     * @param primaryOem основной номер производителя как хранится (задача 0329);
     *                   основного нет — пусто, кросс-номер не подставляется
     */
    public record Line(Long partId, Long number, String title, String condition,
                       String primaryOem, Long cellId, String cellCode,
                       BigDecimal qtyExpected, BigDecimal qtyCounted, Long warehouseId, String warehouseName, boolean archived) {
    }

    public record Discrepancy(Long partId,
                              BigDecimal qtyExpectedAtOpen,
                              BigDecimal qtyExpectedAtCount,
                              BigDecimal qtyCounted,
                              BigDecimal delta) {

        public boolean isShortage() {
            return delta.signum() < 0;
        }
    }
}
