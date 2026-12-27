package ru.partsflow.publishing;

import ru.partsflow.shared.NotFound;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.partsflow.platform.audit.AuditJournal;
import ru.partsflow.platform.crypto.SecretCipher;
import ru.partsflow.platform.tenant.TenantContext;

import java.security.SecureRandom;
import java.util.Base64;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;

/**
 * Кабинеты площадок.
 *
 * <p>Единственное место, где секрет кабинета попадает в базу и достаётся
 * из неё. Заводился он до этого только руками через SQL — то есть открытым
 * текстом, потому что зашифровать его в psql нечем.
 *
 * <p><b>Секрет наружу не отдаётся никогда.</b> Ни в списке, ни поштучно:
 * его вводят один раз и потом только заменяют. Эндпоинт «показать ключ»
 * превращает права на чтение настроек в доступ к кабинету клиента.
 */
@Service
public class MarketplaceAccountService {

    private final JdbcTemplate jdbc;
    private final SecretCipher cipher;

    /*
     * Отбор по колонкам собирают сами экраны склада: у запчастей свой белый
     * список колонок и выражений, у колёс свой. Повторить их здесь значило бы
     * завести вторую правду об одном и том же — и получить колонку, которую
     * таблица показывает, а выгрузка не отбирает.
     */
    private final ru.partsflow.inventory.CatalogService parts;
    private final ru.partsflow.inventory.WheelService wheels;
    private final AuditJournal journal;
    private final MarketplaceAccountJournal feedJournal;

    public MarketplaceAccountService(JdbcTemplate jdbc, SecretCipher cipher,
                                     ru.partsflow.inventory.CatalogService parts,
                                     ru.partsflow.inventory.WheelService wheels,
                                     AuditJournal journal,
                                     MarketplaceAccountJournal feedJournal) {
        this.jdbc = jdbc;
        this.cipher = cipher;
        this.parts = parts;
        this.wheels = wheels;
        this.journal = journal;
        this.feedJournal = feedJournal;
    }

    /**
     * Живые выгрузки — те, что владелец видит списком.
     *
     * <p>Удалённая сюда не попадает, и это половина того, что значит слово
     * «удалена»: строка остаётся ради истории отправок, а списка и счётчиков
     * для неё больше нет. Вторая половина — в {@link ru.partsflow.publishing.drom.DromAccountReader}:
     * по ссылке она тоже не отдаётся.
     */
    @Transactional(readOnly = true)
    public List<Account> list() {
        return query("deleted_at IS NULL");
    }

    /**
     * Удалённые выгрузки — только чтобы ответить про историю.
     *
     * <p>Решение владельца продукта от 5 сентября 2026: помечать удалённой,
     * а не удалять запись. Удаление уносит отметки о заборе прайса
     * и об отправках, а спрашивают именно их — «эта выгрузка вообще работала
     * и когда её последний раз забирали». Строка, удалённая полгода назад,
     * отвечает на такой вопрос лучше, чем её отсутствие; отвечать на него
     * запросом в базу через разработчика — это ровно та зависимость
     * от человека, ради устранения которой заведена и сама отметка о заборе.
     */
    @Transactional(readOnly = true)
    public List<Account> deleted() {
        return query("deleted_at IS NOT NULL");
    }

    /**
     * @param where условие о живости строки; собирается здесь, а не приходит
     *              снаружи — подставлять в SQL чужой текст тут нечего.
     *              Разделители вокруг него написаны явными строками:
     *              текстовый блок срезает пробел в конце строки, и «WHERE»
     *              склеилось бы с условием в одно слово
     */
    private List<Account> query(String where) {
        return jdbc.query("""
                SELECT id, marketplace, title, status, last_sync_at,
                       last_feed_download_at, deleted_at,
                       unsent_at, unsent_error,
                       last_error, credentials IS NOT NULL AS has_credentials,
                       credentials, feed_token IS NOT NULL AS has_feed,
                       feed_file_name,
                       product_line,
                       settings::text AS settings,
                       settings ->> 'packetId' AS packet_id,
                       price_from, price_to, conditions, warehouse_ids,
                       kind_ids, kinds_excluded, brand_ids, brands_excluded,
                       filter_columns::text AS filter_columns,
                       filter_words::text AS filter_words
                  FROM marketplace_account"""
                + " WHERE " + where + " ORDER BY marketplace, title",
                (rs, i) -> new Account(
                        rs.getLong("id"),
                        rs.getString("marketplace"),
                        rs.getString("title"),
                        rs.getString("status"),
                        rs.getBoolean("has_credentials"),
                        // Открытый текст в базе — повод показать это в интерфейсе,
                        // а не только в журнале: чинит это человек.
                        rs.getBoolean("has_credentials")
                                && !SecretCipher.isEncrypted(rs.getBytes("credentials")),
                        rs.getBoolean("has_feed"),
                        // Пусто — имени не задавали, и ссылка кончается токеном:
                        // это рабочее состояние, а не незаполненное поле.
                        rs.getString("feed_file_name"),
                        rs.getString("product_line"),
                        // Ключ кабинета лежит в соседней колонке и наружу
                        // не выходит; настройки сборки прайса — не секрет,
                        // их владелец сам и задаёт с экрана.
                        FeedSettings.parse(rs.getString("settings")),
                        // Номер не секрет, в отличие от ключа: его владелец
                        // читает в адресе прайс-листа и должен видеть, что
                        // записано, иначе поле нечем проверить.
                        rs.getString("packet_id"),
                        DeliveryStatus.shownAnswer(rs.getString("marketplace"),
                                rs.getString("last_error")),
                        DeliveryStatus.of(rs.getString("marketplace"), rs.getString("status"),
                                rs.getBoolean("has_credentials"), rs.getString("packet_id"),
                                instant(rs.getObject("last_sync_at",
                                        java.time.OffsetDateTime.class)),
                                rs.getString("last_error")),
                        // Гаснет от забора прайса позже неотправки — решает
                        // сравнение на чтении, а не обнуление колонки (0271).
                        UnsentChanges.of(rs.getString("marketplace"), rs.getString("status"),
                                instant(rs.getObject("unsent_at", java.time.OffsetDateTime.class)),
                                rs.getString("unsent_error"),
                                instant(rs.getObject("last_feed_download_at",
                                        java.time.OffsetDateTime.class))),
                        instant(rs.getObject("last_feed_download_at",
                                java.time.OffsetDateTime.class)),
                        instant(rs.getObject("deleted_at",
                                java.time.OffsetDateTime.class)),
                        rs.getBigDecimal("price_from"),
                        rs.getBigDecimal("price_to"),
                        textList(rs.getArray("conditions")),
                        longList(rs.getArray("warehouse_ids")),
                        longList(rs.getArray("kind_ids")),
                        rs.getBoolean("kinds_excluded"),
                        longList(rs.getArray("brand_ids")),
                        rs.getBoolean("brands_excluded"),
                        map(rs.getString("filter_columns")),
                        map(rs.getString("filter_words"))));
    }

    private static final com.fasterxml.jackson.databind.ObjectMapper JSON =
            new com.fasterxml.jackson.databind.ObjectMapper();

    /**
     * Карта «колонка → значение» из jsonb.
     *
     * <p>Читается текстом и разбирается Jackson'ом, а не собирается руками:
     * {@code jsonb} возвращает не тот текст, который в него записали, —
     * свой порядок ключей и свои пробелы. На этом уже спотыкался список
     * пропущенных строк импорта.
     */
    private static java.util.Map<String, String> map(String json) {
        if (json == null || json.isBlank()) {
            return java.util.Map.of();
        }
        try {
            return JSON.readValue(json,
                    new com.fasterxml.jackson.core.type.TypeReference<
                            java.util.LinkedHashMap<String, String>>() { });
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException("Отбор выгрузки не читается: " + json, e);
        }
    }

    private static String json(java.util.Map<String, String> values) {
        if (values == null || values.isEmpty()) {
            return "{}";
        }
        try {
            return JSON.writeValueAsString(values);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalArgumentException("Отбор выгрузки не записывается", e);
        }
    }

    /**
     * Момент времени или {@code null}.
     *
     * <p>{@code null} здесь означает «не забирали ни разу», а не «ноль»:
     * подставленная эпоха Unix превратилась бы на экране в «01.01.1970» —
     * поломку на месте честного ответа.
     */
    private static java.time.Instant instant(java.time.OffsetDateTime at) {
        return at == null ? null : at.toInstant();
    }

    private static List<String> textList(java.sql.Array array) throws SQLException {
        return array == null ? List.of() : List.of((String[]) array.getArray());
    }

    private static List<Long> longList(java.sql.Array array) throws SQLException {
        return array == null ? List.of() : List.of((Long[]) array.getArray());
    }

    /**
     * Меняет отбор товара в выгрузку.
     *
     * <p>Пустое значение — «без ограничения», а не «ничего»: выгрузка,
     * у которой стёрли цену, обязана вернуться к отдаче всего склада.
     * Пустой прайс площадка примет молча, и объявления пропадут вместе
     * с накопленными просмотрами.
     *
     * <p>Отдельным действием от смены ссылки: смена ссылки останавливает
     * выгрузку до тех пор, пока техспециалист площадки не пропишет новую,
     * а правка отбора применяется к следующему забору сама.
     */
    @Transactional
    public Account setFilter(Long id, java.math.BigDecimal priceFrom,
                             java.math.BigDecimal priceTo,
                             List<String> conditions, List<Long> warehouseIds,
                             List<Long> kindIds, boolean kindsExcluded,
                             List<Long> brandIds, boolean brandsExcluded,
                             java.util.Map<String, String> columns,
                             java.util.Map<String, String> words) {
        if (priceFrom != null && priceTo != null && priceFrom.compareTo(priceTo) > 0) {
            throw new IllegalArgumentException("Нижняя граница цены больше верхней");
        }
        /*
         * Колонка проверяется той линией товара, которой торгует выгрузка.
         *
         * У колеса нет стороны, у запчасти нет сезона, и списки колонок
         * у них разные. Принятое молча чужое условие ломается не здесь,
         * а при заборе прайса — и до появления проверки площадка получала
         * пустой файл, то есть команду снять все объявления. Владелец при
         * этом видел сохранённый отбор и ничего подозрительного.
         */
        checkColumns(productLineOf(id), columns, words);
        var before = feedJournal.lock(id);
        int updated = jdbc.update("""
                UPDATE marketplace_account
                   SET price_from = ?, price_to = ?,
                       conditions = ?::text[], warehouse_ids = ?::bigint[],
                       kind_ids = ?::bigint[], kinds_excluded = ?,
                       brand_ids = ?::bigint[], brands_excluded = ?,
                       filter_columns = ?::jsonb, filter_words = ?::jsonb
                 WHERE id = ? AND deleted_at IS NULL""",
                priceFrom, priceTo,
                conditions == null || conditions.isEmpty() ? null : arrayLiteral(conditions),
                warehouseIds == null || warehouseIds.isEmpty() ? null : arrayLiteral(warehouseIds),
                kindIds == null || kindIds.isEmpty() ? null : arrayLiteral(kindIds),
                kindsExcluded,
                brandIds == null || brandIds.isEmpty() ? null : arrayLiteral(brandIds),
                brandsExcluded,
                json(columns), json(words),
                id);
        if (updated == 0) {
            throw NotFound.FEED.error(id);
        }
        feedJournal.changed(id, before);
        return list().stream().filter(a -> a.id().equals(id)).findFirst().orElseThrow();
    }

    /**
     * Проверяет имена колонок белым списком той линии, которой торгует
     * выгрузка, — тем же, каким потом собирается прайс.
     */
    private void checkColumns(String productLine, java.util.Map<String, String> columns,
                              java.util.Map<String, String> words) {
        if ("WHEEL".equals(line(productLine))) {
            wheels.columnFilter(columns, words);
        } else {
            parts.columnFilter(columns, words);
        }
    }

    private String productLineOf(Long id) {
        List<String> found = jdbc.queryForList(
                "SELECT product_line FROM marketplace_account WHERE id = ? AND deleted_at IS NULL",
                String.class, id);
        if (found.isEmpty()) {
            throw NotFound.FEED.error(id);
        }
        return found.get(0);
    }

    private static String arrayLiteral(List<?> values) {
        return values.stream().map(String::valueOf)
                .collect(java.util.stream.Collectors.joining(",", "{", "}"));
    }

    /**
     * Заводит кабинет площадки.
     *
     * <p>Настройки приходят как есть: у каждой площадки они свои, и у Дрома
     * это {@code packetId} из адреса прайс-листа в кабинете клиента. Проверять
     * их состав здесь нечем — правильность видна только по ответу площадки,
     * и он попадает в {@code publication_log}.
     *
     * <p>Ключ отдельным запросом, а не здесь: он секрет, и смешивать его
     * с настройками значит однажды вернуть его в ответе на чтение списка.
     */
    @Transactional
    public Account create(String marketplace, String title, String settingsJson,
                          String productLine) {
        if (title == null || title.isBlank()) {
            throw new IllegalArgumentException("Название кабинета обязательно");
        }
        // Вид товара проверяется белым списком, хотя в колонке и стоит CHECK:
        // отказ базы приезжает пятисоткой, а это ошибка запроса.
        String line = productLine == null || productLine.isBlank() ? "PART" : productLine;
        if (!"PART".equals(line) && !"WHEEL".equals(line)) {
            throw new IllegalArgumentException("Выгрузка бывает по запчастям или по колёсам: "
                    + productLine);
        }
        // Название уникально в пределах площадки, и стережёт это индекс.
        // Но у владельца прайс-листов на Дром пять («новые», «низкая»,
        // «средняя»…), названия он придумывает сам и рано или поздно
        // повторится — а ответ «Операция нарушает целостность данных»
        // не говорит ни что случилось, ни что делать. Проверка ради текста,
        // сторожем остаётся индекс.
        //
        // Удалённые не занимают названий: имя, оставшееся за невидимой
        // строкой, отвечало бы отказом, который называет запись, которой
        // владелец не видит.
        titleTakenBy(marketplace, title.strip(), null).ifPresent(taken -> {
            throw new IllegalArgumentException(titleOccupied(title.strip()));
        });

        Long id = jdbc.queryForObject("""
                INSERT INTO marketplace_account (marketplace, title, settings, product_line)
                VALUES (?, ?, COALESCE(?::jsonb, '{}'::jsonb), ?)
                RETURNING id""",
                Long.class, marketplace, title.strip(),
                withNewFeedDefaults(marketplace, settingsWithPacketIdNormalized(settingsJson)),
                line);
        feedJournal.created(id);

        return list().stream().filter(a -> a.id().equals(id)).findFirst().orElseThrow();
    }

    /**
     * Меняет настройки сборки прайса: наценку на прайс-лист и округление.
     *
     * <p><b>Отдельно от отбора, потому что это разные вопросы.</b> Отбор
     * говорит, какой товар уедет в этот прайс-лист; настройки — каким он
     * уедет. Цена на складе, на витрине и у продавца от них не меняется:
     * площадка берёт комиссию, и закладывать её в цену товара значило бы
     * поднять цену и в зале, и по телефону.
     *
     * <p><b>Слиянием, а не заменой.</b> В тех же настройках лежит номер
     * прайс-листа в кабинете площадки ({@code packetId}), и записанный
     * целиком объект стёр бы его — дельты перестали бы уходить вовсе,
     * а по экрану этого не видно: очередь разгребается, журнал публикаций
     * пуст, всё выглядит работающим.
     */
    @Transactional
    public Account setSettings(Long id, FeedSettings settings) {
        FeedSettings checked = (settings == null ? FeedSettings.none() : settings).validated();
        var before = feedJournal.lock(id);
        int updated = jdbc.update(
                "UPDATE marketplace_account SET settings = settings || ?::jsonb\n                   WHERE id = ? AND deleted_at IS NULL",
                checked.toJson(), id);
        if (updated == 0) {
            throw NotFound.FEED.error(id);
        }
        feedJournal.changed(id, before);
        return list().stream().filter(a -> a.id().equals(id)).findFirst().orElseThrow();
    }

    /** Номер прайс-листа: латиница, цифры, «-» и «_», до 32 знаков. */
    private static final java.util.regex.Pattern PACKET_ID =
            java.util.regex.Pattern.compile("[A-Za-z0-9_-]{1,32}");

    /** Номер из адреса прайс-листа в кабинете: {@code …/packet/12345/recurrent-update}. */
    private static final java.util.regex.Pattern PACKET_IN_URL =
            java.util.regex.Pattern.compile("/packet/([^/?#\\s]+)");

    /**
     * Вписывает, заменяет или снимает номер прайс-листа в кабинете площадки.
     *
     * <p>Номер появляется у владельца <b>после</b> того, как специалист Дрома
     * разместил прайс по нашей ссылке, то есть когда выгрузка давно заведена.
     * Без него {@code DromAccountReader.canReceiveDelta} ложно и дельты молча
     * не уходят, сколько бы раз ни сохранили ключ.
     *
     * <p>Пустое значение <b>снимает</b> номер: ключ удаляется из {@code settings},
     * а не пишется пустой строкой. Пустая строка прошла бы проверку на
     * пустоту и тоже не слала бы, но осталась бы в базе значением, которого
     * никто не вводил.
     *
     * <p>Пишется точечно ({@code jsonb_set} и {@code - 'packetId'}), не затрагивая
     * наценку и округление: обратное тому, что делает {@link #setSettings}.
     * Вид номера у Дрома в живую не снимали, поэтому отвергается только то,
     * что в адресе прайс-листа оказаться не может.
     */
    @Transactional
    public Account setPacketId(Long id, String typed) {
        String packetId = normalizePacketId(typed);
        // Прежний номер читается под блокировкой строки: два владельца,
        // нажавшие «Сохранить номер» разом, иначе оба записали бы в журнал
        // одно и то же «было», и одна из правок выглядела бы сделанной
        // с номера, которого к её моменту уже не было.
        List<String> before = jdbc.query("""
                SELECT settings ->> 'packetId' FROM marketplace_account
                 WHERE id = ? AND deleted_at IS NULL FOR UPDATE""",
                (rs, i) -> rs.getString(1), id);
        if (before.isEmpty()) {
            throw NotFound.FEED.error(id);
        }
        if (packetId == null) {
            jdbc.update("""
                    UPDATE marketplace_account SET settings = COALESCE(settings, '{}'::jsonb) - 'packetId'
                     WHERE id = ?""", id);
        } else {
            jdbc.update("""
                    UPDATE marketplace_account
                       SET settings = jsonb_set(COALESCE(settings, '{}'::jsonb), '{packetId}', to_jsonb(?::text))
                     WHERE id = ?""", packetId, id);
        }
        String was = before.get(0);
        if (!java.util.Objects.equals(was, packetId)) {
            forgetLastOutcome(id);
            // Журнал изменений, а не строка в логе: решение владельца продукта
            // от 12 октября 2026 (tasks/0267, «Вопрос владельцу продукта —
            // журнал правки выгрузки»). Кто, когда, было → стало; в снимок
            // идёт только номер — ключ синхронизации туда не попадает
            // по построению, его здесь нет вовсе.
            java.util.Map<String, String> old = new java.util.HashMap<>();
            old.put("packet_id", was);
            java.util.Map<String, String> now = new java.util.HashMap<>();
            now.put("packet_id", packetId);
            journal.changed("marketplace_account", id, old, now);
        }
        return reload(id);
    }

    /**
     * Настройки при заведении — с номером, приведённым тем же правилом,
     * что и у {@link #setPacketId}.
     *
     * <p>Иначе у одного номера было бы две поверхности с разными правилами:
     * форма заведения пропускала «12 345» и адрес прайс-листа целиком как есть
     * (дельты потом уходили бы с номером, которого у площадки нет, и молча),
     * а правка в карточке тот же ввод отвергала. Пустой номер снимается,
     * а не пишется пустой строкой — по той же причине, что и в правке.
     *
     * @return текст jsonb либо {@code null}, если настроек не прислали
     */
    static String settingsWithPacketIdNormalized(String settingsJson) {
        if (settingsJson == null || settingsJson.isBlank()) {
            return null;
        }
        com.fasterxml.jackson.databind.JsonNode parsed;
        try {
            parsed = JSON.readTree(settingsJson);
        } catch (com.fasterxml.jackson.core.JsonProcessingException notJson) {
            throw new IllegalArgumentException("Настройки выгрузки не разобраны");
        }
        if (!(parsed instanceof com.fasterxml.jackson.databind.node.ObjectNode settings)
                || !settings.has("packetId")) {
            return settingsJson;
        }
        com.fasterxml.jackson.databind.JsonNode typed = settings.get("packetId");
        String packetId = normalizePacketId(typed.isNull() ? null : typed.asText());
        if (packetId == null) {
            settings.remove("packetId");
        } else {
            settings.put("packetId", packetId);
        }
        return settings.toString();
    }

    /**
     * Умолчания новой выгрузки на Дром, если экран их не прислал: предел
     * снимков {@link FeedSettings#NEW_DROM_FEED_PHOTO_LIMIT} (почему — там)
     * и включённое «Выгружать товары, по которым ожидается поступление» —
     * как у Bazon, где он включён у всех пяти выгрузок клиента (задача 0339,
     * решение владельца 19.10.2026). «Выгружать товары в резерве» остаётся
     * незаданным, то есть выключенным, — так же, как у Bazon.
     *
     * <p>Пишется в настройки явно, а не подставляется при чтении: тогда
     * экран выгрузки показывает настоящее значение, владелец может его
     * поменять, а «не задано» у старых выгрузок сохраняет прежний смысл —
     * их прайс, который площадка уже забирает, не меняется молча.
     */
    static String withNewFeedDefaults(String marketplace, String settingsJson) {
        if (!"DROM".equals(marketplace)) {
            return settingsJson;
        }
        com.fasterxml.jackson.databind.node.ObjectNode settings;
        try {
            com.fasterxml.jackson.databind.JsonNode parsed = settingsJson == null
                    ? JSON.createObjectNode() : JSON.readTree(settingsJson);
            if (!(parsed instanceof com.fasterxml.jackson.databind.node.ObjectNode object)) {
                return settingsJson;
            }
            settings = object;
        } catch (com.fasterxml.jackson.core.JsonProcessingException notJson) {
            throw new IllegalArgumentException("Настройки выгрузки не разобраны");
        }
        if (settings.hasNonNull("photoLimit") && settings.hasNonNull("expectedGoods")) {
            return settingsJson;
        }
        if (!settings.hasNonNull("photoLimit")) {
            settings.put("photoLimit", FeedSettings.NEW_DROM_FEED_PHOTO_LIMIT);
        }
        if (!settings.hasNonNull("expectedGoods")) {
            settings.put("expectedGoods", true);
        }
        return settings.toString();
    }

    /** Пусто — снять; иначе номер, вынутый из адреса или обрезанный по краям. */
    static String normalizePacketId(String typed) {
        String value = typed == null ? "" : typed.strip();
        if (value.isEmpty()) {
            return null;
        }
        java.util.regex.Matcher fromUrl = PACKET_IN_URL.matcher(value);
        if (fromUrl.find()) {
            value = fromUrl.group(1);
        }
        if (!PACKET_ID.matcher(value).matches()) {
            throw new IllegalArgumentException(
                    "Номер прайс-листа не распознан. Впишите номер из адреса прайс-листа в кабинете Дрома "
                            + "(…/packet/номер/recurrent-update) или вставьте адрес целиком; "
                            + "в номере не больше 32 знаков, без пробелов");
        }
        return value;
    }

    /**
     * Переименовывает выгрузку. Ссылку на прайс это не трогает.
     *
     * <p><b>И не должно трогать.</b> Адрес прописан в кабинете площадки её
     * техспециалистом руками, а название — это то, как владелец различает свои
     * пять прайс-листов у себя на экране. Связать одно с другим значило бы
     * превратить исправление опечатки в остановку выгрузки на несколько дней.
     *
     * <p>Название занято — отвечаем словами, как и при заведении: «Операция
     * нарушает целостность данных» не говорит ни что случилось, ни что делать.
     * Обычный повтор ловит проверка чтением, одновременный — уникальный индекс,
     * и тогда те же слова собирает контроллер по набранному названию.
     */
    @Transactional
    public Account rename(Long id, String typed) {
        String title = typed == null ? "" : typed.strip();
        if (title.isBlank()) {
            throw new IllegalArgumentException("Название выгрузки обязательно");
        }
        titleTakenBy(marketplaceOf(id), title, id).ifPresent(taken -> {
            throw new IllegalArgumentException(titleOccupied(title));
        });

        var before = feedJournal.lock(id);
        int updated = jdbc.update(
                "UPDATE marketplace_account SET title = ? WHERE id = ? AND deleted_at IS NULL",
                title, id);
        if (updated == 0) {
            throw NotFound.FEED.error(id);
        }
        feedJournal.changed(id, before);
        return reload(id);
    }

    /**
     * Включает выгрузку или выключает её.
     *
     * <p><b>Выключенная не отдаёт прайс вовсе, а не отдаёт пустой.</b> Пустой
     * файл площадка читает буквально — «этих товаров больше нет» — и снимает
     * объявления вместе с накопленными просмотрами, за которые владелец
     * платит. Прайс-лист закрывают на сезон, и просмотры должны пережить
     * закрытие: отсутствие ответа площадка попробует позже, пустой ответ
     * исполнит немедленно.
     *
     * <p>Дельты по API выключенная тоже не получает: и выдача прайса,
     * и отправка дельт читают выгрузки одним {@code DromAccountReader},
     * и разъехаться они не могут по построению.
     *
     * <p>Значения два, хотя в колонке их три: {@code ERROR} пишет не человек,
     * а неудачная отправка, и предлагать его владельцу значило бы дать ему
     * способ соврать самому себе про состояние выгрузки.
     */
    @Transactional
    public Account setStatus(Long id, String typed) {
        String status = typed == null ? "" : typed.strip().toUpperCase(java.util.Locale.ROOT);
        if (!"ACTIVE".equals(status) && !"PAUSED".equals(status)) {
            throw new IllegalArgumentException(
                    "Выгрузку можно включить или выключить, третьего состояния нет: " + typed);
        }
        var before = feedJournal.lock(id);
        int updated = jdbc.update(
                "UPDATE marketplace_account SET status = ? WHERE id = ? AND deleted_at IS NULL",
                status, id);
        if (updated == 0) {
            throw NotFound.FEED.error(id);
        }
        feedJournal.changed(id, before);
        return reload(id);
    }

    /**
     * Удаляет выгрузку — пометкой, а не удалением строки.
     *
     * <p><b>Решение владельца продукта от 5 сентября 2026</b>
     * (`tasks/0003-vygruzku-mozhno-vyklyuchit.md`, раздел «Что известно»):
     * удаление уносит историю отправок, а спрашивают именно её — «эта выгрузка
     * вообще работала и когда её последний раз забирали». Строка, удалённая
     * полгода назад, отвечает на такой вопрос лучше, чем её отсутствие.
     *
     * <p>Пометка при этом обязана значить удаление, а не «спрятали»: по ссылке
     * прайс не отдаётся, в списке и счётчиках выгрузки нет, а название и имя
     * файла освобождаются — уникальность у обоих частичная, «среди живых»
     * (changeset {@code tenant/061}). Иначе завести новую выгрузку с тем же
     * именем было бы нельзя, а отказ называл бы запись, которой владелец
     * не видит.
     *
     * <p>Ссылка закрывается тем же условием, что и выключение, — чтением
     * выгрузок в {@code DromAccountReader}: второй способ закрыть её (снять
     * токен) разошёлся бы с первым и стёр бы то, чем строка опознаётся
     * в истории.
     */
    @Transactional
    public void delete(Long id) {
        var before = feedJournal.lock(id);
        int updated = jdbc.update(
                "UPDATE marketplace_account SET deleted_at = now() WHERE id = ? AND deleted_at IS NULL",
                id);
        if (updated == 0) {
            throw NotFound.FEED.error(id);
        }
        feedJournal.deleted(id, before);
    }

    /** Название выгрузки, у которой это имя уже стоит. Пусто — свободно. */
    private Optional<String> titleTakenBy(String marketplace, String title, Long exceptId) {
        List<String> found = jdbc.queryForList("""
                SELECT title FROM marketplace_account
                 WHERE marketplace = ? AND title = ? AND deleted_at IS NULL
                   AND (?::bigint IS NULL OR id <> ?::bigint)""",
                String.class, marketplace, title, exceptId, exceptId);
        return found.isEmpty() ? Optional.empty() : Optional.of(found.get(0));
    }

    private static String titleOccupied(String title) {
        return "Выгрузка «%s» на этой площадке уже заведена: у названия своя ссылка "
                .formatted(title) + "на прайс, и двух одинаковых быть не может";
    }

    /**
     * Что ответить, когда название отбил уникальный индекс.
     *
     * <p>Без запроса в базу, в отличие от имени файла прайса: там надо назвать
     * <b>чужую</b> выгрузку, у которой имя уже стоит, а тут занятое название
     * и есть то, что владелец только что набрал. Лишний запрос вдобавок
     * пришлось бы делать новой транзакцией — прежняя помечена на откат.
     */
    public String titleConflictMessage(String typed) {
        return titleOccupied(typed == null ? "" : typed.strip());
    }

    /** Строка после правки. Отдаётся тем же составом, что и список. */
    private Account reload(Long id) {
        return list().stream().filter(a -> a.id().equals(id)).findFirst().orElseThrow();
    }

    /** Заводит или заменяет секрет кабинета. Возврата наружу у него нет. */
    @Transactional
    public void setCredentials(long accountId, String secret) {
        if (secret == null || secret.isBlank()) {
            throw new IllegalArgumentException("Пустой ключ кабинета не имеет смысла");
        }
        Boolean had = feedJournal.lockSecret(accountId, "credentials");
        int updated = jdbc.update("UPDATE marketplace_account SET credentials = ?\n                   WHERE id = ? AND deleted_at IS NULL",
                cipher.encrypt(secret), accountId);

        if (updated == 0) {
            throw NotFound.MARKETPLACE_ACCOUNT.error(accountId);
        }
        // Сравнить с прежним ключом нечем — он зашифрован со случайным
        // вектором, — поэтому забывается исход при любой записи ключа:
        // «ждём первой отправки» про тот же ключ — правда, а вчерашний
        // «Дром не принял ключ» про новый — нет.
        forgetLastOutcome(accountId);
        feedJournal.secretReplaced(accountId, "credentials", had);
    }

    /**
     * Забывает исход последней отправки (задача 0268).
     *
     * <p>Исход говорит про отправку с прежними номером и ключом. Заменили
     * одно из двух — вчерашний «Дром не принял ключ» или «прайс-лист
     * не подключён» про новый был бы неправдой, а висел бы до следующей
     * попытки, то есть до ближайшего изменения позиции этого прайс-листа:
     * владелец поправил то, что ему велели, и видит тот же упрёк. После
     * замены карточка говорит «подключено у нас, дельта уйдёт при первом
     * изменении» — ровно то, что известно.
     */
    private void forgetLastOutcome(long accountId) {
        jdbc.update("""
                UPDATE marketplace_account SET last_sync_at = NULL, last_error = NULL
                 WHERE id = ?""", accountId);
    }

    /**
     * Заводит ссылку на прайс или меняет её.
     *
     * <p>Смена — не косметика: старая ссылка перестаёт работать сразу, и прайс
     * у площадки замрёт, пока новую не пропишет её техспециалист. Поэтому
     * отдельным действием, а не автоматически при каждом сохранении настроек.
     *
     * @return новый токен
     */
    @Transactional
    public String rotateFeedToken(long accountId) {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        // Без padding: токен едет в пути URL, а '=' там лишний.
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);

        Boolean had = feedJournal.lockSecret(accountId, "feed_token");
        int updated = jdbc.update(
                "UPDATE marketplace_account SET feed_token = ? WHERE id = ? AND deleted_at IS NULL",
                token, accountId);
        if (updated == 0) {
            throw NotFound.MARKETPLACE_ACCOUNT.error(accountId);
        }
        feedJournal.secretReplaced(accountId, "feed_token", had);
        return token;
    }

    /**
     * Задаёт или снимает имя файла прайса — читаемый хвост постоянной ссылки.
     *
     * <p><b>Отдельным действием от смены ссылки, и секрета не трогает.</b>
     * Смена токена останавливает выгрузку до тех пор, пока новый адрес
     * не пропишет техспециалист площадки; переименование файла заводит
     * второй, читаемый адрес к тому же прайсу, а прежний продолжает работать —
     * иначе правка имени тихо становилась бы остановкой выгрузки.
     *
     * <p><b>Занятое имя отвечает словами и называет, кем занято.</b> Само
     * по себе нарушение уникального индекса — это «Операция нарушает
     * целостность данных»: ни что случилось, ни что делать. А искать владельцу
     * надо именно ту выгрузку, у которой это имя уже стоит.
     */
    @Transactional
    public Account setFeedFileName(Long id, String typed) {
        String name = FeedFileName.normalize(typed);
        String marketplace = marketplaceOf(id);

        if (name != null) {
            takenBy(marketplace, name, id).ifPresent(title -> {
                throw new IllegalArgumentException(occupied(name, title));
            });
        }
        /*
         * Проверка чтением выше ловит обычный повтор, но не одновременный:
         * между чтением и записью второй ещё ничего не видит. Данные защищает
         * индекс, а нарушение его уходит наружу — контроллер перечитывает,
         * кем занято имя, и отвечает теми же словами. Само по себе нарушение
         * читается как «Операция нарушает целостность данных», то есть
         * не говорит ни что случилось, ни что делать.
         */
        var before = feedJournal.lock(id);
        int updated = jdbc.update(
                "UPDATE marketplace_account SET feed_file_name = ? WHERE id = ? AND deleted_at IS NULL",
                name, id);
        if (updated == 0) {
            throw NotFound.FEED.error(id);
        }
        feedJournal.changed(id, before);
        return list().stream().filter(a -> a.id().equals(id)).findFirst().orElseThrow();
    }

    /**
     * Кем занято имя — прочитанное новой транзакцией.
     *
     * <p>Прежняя к этому моменту помечена на откат нарушением уникальности,
     * и запрос из неё не пройдёт. Та же причина, что у повтора приёмки
     * и у повтора заказа с площадки.
     */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.REQUIRES_NEW,
                   readOnly = true)
    public String nameConflictMessage(Long id, String typed) {
        String name = FeedFileName.normalize(typed);
        if (name == null) {
            return "Имя файла не сохранено";
        }
        return takenBy(marketplaceOf(id), name, id)
                .map(title -> occupied(name, title))
                .orElse("Имя файла «%s» уже занято другой выгрузкой".formatted(name));
    }

    private static String occupied(String name, String title) {
        return "Имя файла «%s» занято выгрузкой «%s»: у каждой ссылки свой файл, "
                .formatted(name, title)
                + "иначе техспециалист площадки перепутает два адреса, "
                + "различающихся только секретом посередине";
    }

    /** Название выгрузки, у которой это имя уже стоит. Пусто — свободно. */
    private Optional<String> takenBy(String marketplace, String name, Long exceptId) {
        List<String> found = jdbc.queryForList("""
                SELECT title FROM marketplace_account
                 WHERE marketplace = ? AND feed_file_name = ? AND deleted_at IS NULL
                   AND (?::bigint IS NULL OR id <> ?::bigint)""",
                String.class, marketplace, name, exceptId, exceptId);
        return found.isEmpty() ? Optional.empty() : Optional.of(found.get(0));
    }

    private String marketplaceOf(Long id) {
        List<String> found = jdbc.queryForList(
                "SELECT marketplace FROM marketplace_account WHERE id = ? AND deleted_at IS NULL",
                String.class, id);
        if (found.isEmpty()) {
            throw NotFound.FEED.error(id);
        }
        return found.get(0);
    }

    /**
     * Путь к прайсу, который прописывают в кабинете площадки.
     *
     * <p>Код компании берётся из реестра по текущей схеме, а не из параметра:
     * подставленный снаружи, он дал бы ссылку, ведущую к чужому арендатору —
     * точнее, к отказу, но искать причину пришлось бы долго.
     *
     * <p>Имя файла, если оно задано, становится последним куском адреса:
     * его человек и сверяет глазами, перенося ссылку в кабинет площадки.
     * Секрет при этом остаётся отдельной частью пути — он и открывает доступ,
     * а имя только подписывает ссылку.
     */
    @Transactional(readOnly = true)
    public Optional<String> feedPath(long accountId) {
        String companyCode = jdbc.queryForObject(
                "SELECT code FROM public.tenant_registry WHERE schema_name = ?",
                String.class, TenantContext.require());
        List<String[]> found = jdbc.query(
                "SELECT feed_token, feed_file_name FROM marketplace_account\n                   WHERE id = ? AND deleted_at IS NULL",
                (rs, i) -> new String[] {rs.getString("feed_token"), rs.getString("feed_file_name")},
                accountId);

        if (found.isEmpty() || found.get(0)[0] == null) {
            return Optional.empty();
        }
        String token = found.get(0)[0];
        String fileName = found.get(0)[1];
        return Optional.of(fileName == null
                ? "/feeds/drom/%s/%s.xml".formatted(companyCode, token)
                : "/feeds/drom/%s/%s/%s".formatted(companyCode, token, fileName));
    }

    /**
     * Секрет для обращения к площадке.
     *
     * <p>Только для кода выгрузки. Наружу этот метод не выходит и выходить
     * не должен.
     */
    @Transactional(readOnly = true)
    public Optional<String> secretOf(long accountId) {
        List<byte[]> found = jdbc.query(
                "SELECT credentials FROM marketplace_account WHERE id = ?",
                (rs, i) -> rs.getBytes("credentials"), accountId);

        return found.isEmpty() ? Optional.empty() : Optional.ofNullable(cipher.decrypt(found.get(0)));
    }

    /**
     * @param plaintextSecret секрет лежит незашифрованным — его надо перезаписать
     */
    /**
     * @param lastDownloadAt когда площадка последний раз забрала прайс
     *                       по постоянной ссылке; пусто — не забирала ни разу.
     *                       Это <b>не</b> {@code last_sync_at}: та колонка про
     *                       «мы отправили дельту», а здесь «у нас забрали»,
     *                       и на вопрос «прайс вообще уехал?» отвечает только
     *                       второе
     * @param feedFileName читаемое имя файла в конце ссылки; пусто — имени
     *                     не задавали, и ссылка кончается токеном
     * @param packetId    номер прайс-листа в кабинете площадки; пусто — не задан,
     *                    и дельты для выгрузки не уходят
     * @param deliveryStatus итог отправки дельт словом сервера (задача 0268);
     *                    {@code null} у выключенной и у не-Дрома. Сырой ответ
     *                    площадки остаётся в {@code lastError}
     * @param unsent      часть изменений не ушла на Дром и ещё не покрыта полным
     *                    прайсом (задача 0271); {@code null} — нечего сказать.
     *                    Живёт рядом с итогом, а не внутри него: итог про
     *                    последнюю попытку, а это — про то, что попытка после
     *                    неё «принято» не исправила
     * @param deletedAt   когда выгрузку удалили; пусто — живая. Удалённая
     *                    не отдаётся по ссылке и не видна в списке, но время
     *                    удаления и есть ответ на вопрос про историю:
     *                    «до какого дня этот прайс работал»
     * @param priceFrom   пусто — без нижней границы, а не «ноль»
     * @param conditions  пусто — любое состояние детали
     * @param warehouseIds пусто — все склады
     */
    public record Account(Long id, String marketplace, String title, String status,
                          boolean hasCredentials, boolean plaintextSecret, boolean hasFeed,
                          String feedFileName,
                          String productLine, FeedSettings settings,
                          String packetId,
                          String lastError,
                          DeliveryStatus deliveryStatus,
                          UnsentChanges unsent,
                          java.time.Instant lastDownloadAt,
                          java.time.Instant deletedAt,
                          java.math.BigDecimal priceFrom,
                          java.math.BigDecimal priceTo, List<String> conditions,
                          List<Long> warehouseIds, List<Long> kindIds, boolean kindsExcluded,
                          List<Long> brandIds, boolean brandsExcluded,
                          java.util.Map<String, String> filterColumns,
                          java.util.Map<String, String> filterWords) {
    }

    /**
     * Сколько позиций попадёт в выгрузку с таким отбором.
     *
     * <p>Ради этого числа отдельный запрос и существует. Список по видам
     * деталей на неразобранном справочнике даёт пустой прайс: у только что
     * переехавшего клиента {@code part_kind_id} не заполнен ни у одной
     * позиции, пока наименования не сопоставлены. Площадка пустой прайс
     * примет молча, и объявления пропадут вместе с просмотрами — а узнают
     * об этом через сутки. Поэтому владелец видит число до сохранения,
     * как и в кабинете Bazon.
     *
     * <p><b>Считать надо ту линию товара, которой торгует выгрузка.</b>
     * Пока счётчик знал только запчасти, у выгрузки колёс он показывал
     * 35 835 позиций там, где уезжало 60: число, ради которого он заведён,
     * врало в шестьсот раз и успокаивало вместо того, чтобы предупреждать.
     * Та же ошибка, что и с колёсами в прайсе запчастей, только с другой
     * стороны — и та же причина: счётчик отбирает не тем условием,
     * что генератор.
     *
     * <p>Виды деталей и марки при этом остаются в запросе и для колёс,
     * хотя генератор колёс их не применяет: экран их для колёсной выгрузки
     * и не показывает, а молча менять смысл параметра хуже, чем его
     * не прислать.
     *
     * @param expectedGoods выгрузка выгружает товар по ожидаемым поставкам.
     *                      Приезжает отдельно от отбора, потому что живёт
     *                      в настройках сборки, а не в колонках отбора, —
     *                      но состав прайса меняет, и счётчик, о нём
     *                      не знающий, обещал бы меньше, чем уедет
     */
    @Transactional(readOnly = true)
    public long countMatching(java.math.BigDecimal priceFrom, java.math.BigDecimal priceTo,
                              List<String> conditions, List<Long> warehouseIds,
                              List<Long> kindIds, boolean kindsExcluded,
                              List<Long> brandIds, boolean brandsExcluded,
                              String productLine,
                              java.util.Map<String, String> columns,
                              java.util.Map<String, String> words,
                              boolean expectedGoods) {
        return count(priceFrom, priceTo, conditions, warehouseIds, kindIds, kindsExcluded,
                brandIds, brandsExcluded, productLine, columns, words, expectedGoods, false)
                .parts();
    }

    /**
     * Сколько позиций в выгрузке и сколько из них с нулевой ценой.
     *
     * @param parts     строк файла — тем же условием, что генератор
     * @param zeroPrice из них с ценой 0: в файл они идут, как у Bazon (задача
     *                  0339), а экран называет их красной строкой рядом
     *                  со счётчиком — «0 ₽» в объявлении обычно значит
     *                  незаполненное поле, и узнать об этом надо до площадки
     */
    public record Counted(long parts, long zeroPrice) {
    }

    /**
     * Счётчик «Посчитать» с обоими переключателями состава — ожидаемого товара
     * и резерва (задача 0339) — и с числом позиций с нулевой ценой.
     *
     * <p>Аннотация повторена: {@code @Transactional} перегрузкой не наследуется.
     *
     * @param reservedGoods выгрузка выгружает позиции, отложенные целиком,
     *                      — переключатель «Выгружать товары в резерве»
     */
    @Transactional(readOnly = true)
    public Counted count(java.math.BigDecimal priceFrom, java.math.BigDecimal priceTo,
                         List<String> conditions, List<Long> warehouseIds,
                         List<Long> kindIds, boolean kindsExcluded,
                         List<Long> brandIds, boolean brandsExcluded,
                         String productLine,
                         java.util.Map<String, String> columns,
                         java.util.Map<String, String> words,
                         boolean expectedGoods, boolean reservedGoods) {
        // Колонки отбираются тем же выражением, каким показаны на экране —
        // и у каждой линии товара своим: у колеса нет вида детали, у запчасти
        // нет сезона.
        String columnsSql = "WHEEL".equals(line(productLine))
                ? wheels.columnFilter(columns, words)
                        .map(f -> " AND " + f.sql()).orElse("")
                : parts.columnFilter(columns, words)
                        .map(f -> " AND " + f.sql()).orElse("");
        List<Object> columnArgs = "WHEEL".equals(line(productLine))
                ? wheels.columnFilter(columns, words)
                        .map(ru.partsflow.inventory.WheelService.ColumnFilter::args)
                        .orElseGet(List::of)
                : parts.columnFilter(columns, words)
                        .map(ru.partsflow.inventory.CatalogService.ColumnFilter::args)
                        .orElseGet(List::of);

        // Товар в пути считается только у выгрузки запчастей, и только когда
        // она его выгружает. У колёсной выгрузки этого переключателя нет
        // вовсе: в прайсе шин элемента описания не существует, а без приписки
        // «ожидается поступление» такой товар уехал бы объявлением о детали,
        // которой на складе нет. Счётчик обязан считать тем же условием, что
        // и генератор, — в этом модуле он врал уже дважды именно на этом.
        boolean inTransit = expectedGoods && "PART".equals(line(productLine));
        // Резерв — тот же переключатель и только у запчастей: экран колёсной
        // выгрузке его не показывает, генератор колёс его не знает.
        boolean reservedToo = reservedGoods && "PART".equals(line(productLine));

        List<Object> args = new java.util.ArrayList<>(List.of());
        // Строка файла колёс — комплект (карточки с общим set_no, обход 19.10.2026),
        // а не карточка: счётчик считает строки, а не штуки. У запчасти
        // part_wheel нет, и каждая — своя строка.
        Counted found = jdbc.queryForObject("""
                SELECT count(DISTINCT COALESCE(cw.set_no::text, 'p' || p.id)) AS parts,
                       count(DISTINCT COALESCE(cw.set_no::text, 'p' || p.id))
                           FILTER (WHERE COALESCE(p.price, 0) = 0) AS zero_price
                  FROM part p
                  LEFT JOIN part_wheel cw ON cw.part_id = p.id
                  -- Остаток по складам выгрузки — тем же подзапросом, что
                  -- у генераторов: позиция без остатка на этих складах в файл
                  -- не идёт (задача 0339), и «есть строка раскладки» тут мало.
                  LEFT JOIN (
                      SELECT ps.part_id,
                             sum(ps.qty - ps.qty_reserved) AS qty_available,
                             sum(ps.qty) AS qty_total
                        FROM part_stock ps
                       WHERE (?::bigint[] IS NULL OR ps.warehouse_id = ANY (?::bigint[]))
                       GROUP BY ps.part_id
                  ) s ON s.part_id = p.id
                  LEFT JOIN donor d ON d.id = p.donor_id
                  -- Тем же текстом, что генератор: позиция непроведённого
                  -- поступления в пути не бывает (задача 0360).
                  ${inTransitJoin}
                 WHERE p.is_published AND NOT p.is_archived
                   -- Тем же условием, что и генератор: у каждой линии товара
                   -- свой прайс, и колесо в прайсе запчастей — чужая категория,
                   -- из которой объявление снимут.
                   AND p.product_line = ?::text
                   AND p.status IN ${statuses}
                   -- Черновик считается только тогда, когда он из поставки
                   -- в пути: тем же условием, что и генератор.
                   AND (p.status <> 'DRAFT' OR in_transit.id IS NOT NULL)
                   -- Тем же условием, что и генератор: ожидаемая позиция, у которой
                   -- под предзаказом все штуки, в прайс не идёт (задачи 0170, 0262).
                   -- Текст берётся у генератора, а не пишется второй раз.
                   AND NOT ${preordered}
                   -- Тем же текстом, что генератор: только то, что можно
                   -- купить (задача 0339). Проданное счётчик больше не обещает.
                   AND ${inFile}
                   -- Цена 0 у запчастей в файл идёт, как у Bazon (задача 0339);
                   -- у колёс — по-прежнему нет, тем же условием, что их генератор.
                   AND ${priceRule}
                   -- Тем же условием, что и генераторы: позиция без состояния
                   -- в прайс не идёт (задача 0322), и счётчик её не обещает.
                   AND ${hasCondition}
                   AND (?::numeric IS NULL OR p.price >= ?::numeric)
                   AND (?::numeric IS NULL OR p.price <= ?::numeric)
                   AND (?::text[] IS NULL OR p.condition = ANY (?::text[]))
                   AND (?::bigint[] IS NULL OR
                        CASE WHEN ?::boolean
                             THEN COALESCE(p.part_kind_id <> ALL (?::bigint[]), true)
                             ELSE p.part_kind_id = ANY (?::bigint[]) END)
                   -- Марка — тем же текстом, что у генератора (задача 0303):
                   -- своя машина позиции, иначе донор, плюс применимость.
                   ${brandFilter}"""
                .replace("${statuses}", inTransit
                        ? "('IN_STOCK', 'SOLD', 'DRAFT')"
                        : "('IN_STOCK', 'SOLD')")
                .replace("${inTransitJoin}",
                        ru.partsflow.publishing.drom.DromPriceGenerator.IN_TRANSIT_JOIN)
                .replace("${preordered}",
                        ru.partsflow.publishing.drom.DromPriceGenerator.PREORDERED)
                .replace("${brandFilter}",
                        ru.partsflow.publishing.drom.DromPriceGenerator.BRAND_FILTER)
                .replace("${hasCondition}",
                        ru.partsflow.publishing.drom.DromPriceGenerator.HAS_CONDITION)
                .replace("${inFile}",
                        ru.partsflow.publishing.drom.DromPriceGenerator.inFile(reservedToo))
                .replace("${priceRule}",
                        "WHEEL".equals(line(productLine)) ? "p.price > 0" : "true")
                + columnsSql,
                (rs, row) -> new Counted(rs.getLong("parts"), rs.getLong("zero_price")),
                argsOf(args, columnArgs,
                // Склады — первыми: подзапрос остатка стоит в FROM, раньше WHERE.
                longs(warehouseIds), longs(warehouseIds),
                line(productLine),
                priceFrom, priceFrom, priceTo, priceTo,
                text(conditions), text(conditions),
                longs(kindIds), kindsExcluded, longs(kindIds), longs(kindIds),
                longs(brandIds), brandsExcluded,
                longs(brandIds), longs(brandIds), longs(brandIds), longs(brandIds)));
        return found == null ? new Counted(0, 0) : found;
    }

    /** Условия колонок идут последними, чтобы не сдвигать номера параметров. */
    private static Object[] argsOf(List<Object> buffer, List<Object> columnArgs,
                                   Object... head) {
        buffer.addAll(java.util.Arrays.asList(head));
        buffer.addAll(columnArgs);
        return buffer.toArray();
    }

    /** Пусто — запчасти: так выгрузка вела себя до появления колёс. */
    private static String line(String productLine) {
        return productLine == null || productLine.isBlank() ? "PART" : productLine.strip();
    }

    private static String text(List<String> values) {
        return values == null || values.isEmpty() ? null : arrayLiteral(values);
    }

    private static String longs(List<Long> values) {
        return values == null || values.isEmpty() ? null : arrayLiteral(values);
    }
}
