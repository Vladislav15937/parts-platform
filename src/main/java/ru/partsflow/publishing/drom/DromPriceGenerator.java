package ru.partsflow.publishing.drom;

import jakarta.persistence.EntityManager;
import org.hibernate.Session;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.partsflow.inventory.LateralSide;
import ru.partsflow.inventory.LongitudinalSide;
import ru.partsflow.inventory.PartCondition;
import ru.partsflow.inventory.VerticalSide;
import ru.partsflow.publishing.FeedSettings;

import javax.xml.stream.XMLStreamException;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;

/**
 * Сборка полного прайса Дрома: курсор по складу — сразу в поток.
 *
 * <p><b>Соединение берётся из сессии Hibernate, а не из {@code DataSource}.</b>
 * Маршрутизацию арендаторов делает {@code TenantConnectionProvider}, выставляя
 * {@code search_path} при выдаче соединения. Соединение, полученное напрямую из
 * пула, указывает на {@code public} — то есть прайс либо не соберётся вовсе,
 * либо, что хуже, соберётся не по тому арендатору.
 *
 * <p><b>Метод обязан выполняться в транзакции.</b> Postgres игнорирует
 * {@code fetchSize} при включённом autoCommit и вычитывает результат целиком —
 * ради чего тогда потоковая запись. Внутри транзакции autoCommit уже выключен,
 * поэтому курсор работает, а трогать его руками нельзя.
 *
 * <p>Полный прайс Дром забирает сам по постоянному URL; лимит 5 МБ относится
 * только к API-дельте и здесь не действует. Подробнее —
 * {@code docs/drom-integration.md} §1.
 */
@Service
public class DromPriceGenerator {

    private static final org.slf4j.Logger LOG =
            org.slf4j.LoggerFactory.getLogger(DromPriceGenerator.class);

    /** Строки применимости позиции из запроса — для сборщика блока «подходит». */
    private static final com.fasterxml.jackson.databind.ObjectMapper FIT_ROWS =
            new com.fasterxml.jackson.databind.ObjectMapper();

    /** Компромисс между числом round-trip'ов и памятью на пакет строк. */
    private static final int FETCH_SIZE = 500;

    /**
     * В прайс идёт то, что можно купить, — как у Bazon (задача 0339, решение
     * владельца 19.10.2026 «всё как в базон»): позиция со свободным остатком
     * на складах выгрузки, целиком отложенная — только у выгрузки, которая
     * резерв выгружает, товар в пути — только у той, что выгружает ожидаемый.
     * Проданного и обнулённого в файле нет вовсе: у Bazon их нет ни в одной
     * из двадцати двух тысяч строк, а сказать о них «В наличии» значило бы
     * звать за деталью, которой нет. Условие — {@link #IN_FILE}.
     *
     * <p>Свободный остаток суммируется по складам — покупателю неважно, где
     * лежит деталь, важно, сколько её можно продать.
     */
    private static final String SQL = """
            SELECT -- Ключ позиции в прайсе — её номер, а не публичный код
                   -- (задача 0334): у перенесённой с Bazon это «Номер товара»,
                   -- по которому Дром узнаёт её прежние объявления.
                   p.number,
                   p.title,
                   p.description,
                   -- Дополнительный текст и ссылка на ролик: владелец их пишет,
                   -- а покупатель до правки не видел вовсе.
                   -- Выбранный именованный блок (задача 0337) сильнее копии текста:
                   -- правка блока доходит до объявлений без правки позиций. Копии
                   -- (part.text_block) остаются у позиций без выбора.
                   ${textBlock} AS text_block,
                   -- Готовый блок «<Вид> подходит:» из файлов Bazon, дословно.
                   dc.bazon_fits,
                   p.video_url,
                   -- Цена установки сама по себе внутренняя и в объявление
                   -- не идёт: наружу уходит только строка приписки, и только
                   -- если владелец включил её у этой выгрузки. NULL и ноль
                   -- значат «услуги нет», а не «бесплатно».
                   p.installation_price,
                   -- Написание позиции общее у полного файла и дельты. При отсутствии
                   -- исходного поля сохраняем прежний справочный вид.
                   COALESCE(spelling.name, kind.name) AS part_kind,
                   -- Вид детали нужен ещё и числом: по нему решается, уходят
                   -- ли в объявление снимки машины-донора. Решает это
                   -- выгрузка (FeedSettings.donorPhotoKinds), а не позиция,
                   -- и список наименований в SQL не подставляется вовсе:
                   -- параметр в списке SELECT встал бы ПЕРВЫМ по порядку
                   -- появления и сдвинул бы номера всех условий ниже вместе
                   -- с фильтром дельты. Ошибка была бы тихой — запрос
                   -- собирается, а сравнивается не то с не тем.
                   p.part_kind_id,
                   p.price,
                   -- Товар в пути: позиция БЕЗ ОСТАТКА, привязанная
                   -- к поставке, которая ещё не приехала. Оба условия
                   -- обязательны: поставку отмечают прибывшей не всегда
                   -- и не сразу, и деталь, уже принятая по неотмеченному
                   -- контейнеру, — обычный товар на полке. Считать её
                   -- ожидаемой значило бы обещать покупателю ждать деталь,
                   -- которая лежит на складе, и отдать площадке количество
                   -- из карточки вместо настоящего остатка.
                   --
                   -- Уезжает такой товар числом из карточки, а не нулём
                   -- со склада: ноль в колонке количества Дром читает как
                   -- «товар удалить», то есть объявление, ради которого всё
                   -- и затевалось, не появилось бы вовсе.
                   --
                   -- Штуки под предзаказом вычитаются из карточки, а не снимают
                   -- объявление целиком (задача 0262, решение владельца 9 октября
                   -- 2026): из трёх одна под предзаказом — Дром видит две. Только
                   -- до прихода: после него предзаказанная штука — обычный резерв
                   -- и уже вычтена из свободного остатка, второй раз не вычитаем.
                   CASE WHEN p.status = 'DRAFT' AND in_transit.id IS NOT NULL
                        THEN GREATEST(p.quantity - ${preorderedQty}, 0)
                        ELSE COALESCE(s.qty_available, 0) END AS qty_available,
                   (p.status = 'DRAFT' AND in_transit.id IS NOT NULL) AS in_transit,
                   -- Целиком отложена: лежит на складах выгрузки, а свободного нет.
                   -- В файл такая позиция попадает только у выгрузки, которая
                   -- резерв выгружает, и тогда с приставкой (задача 0339).
                   (COALESCE(s.qty_available, 0) <= 0
                     AND COALESCE(s.qty_total, 0) > 0) AS reserved,
                   -- Где деталь лежит: покупателю это «куда ехать», и у клиента
                   -- с двумя филиалами на разных концах города вопрос не праздный.
                   -- Берётся из того же отбора, что и остаток: у прайса филиала
                   -- в поле обязан стоять его склад, а не соседний.
                   s.warehouses,
                   -- И через сколько дней он её получит. До задачи 0008 в прайс
                   -- уходило булево «есть», и про дорогу с дальнего склада
                   -- покупатель узнавал по телефону.
                   s.availability_note,
                   s.order_days_from,
                   s.order_days_to,
                   p.condition,
                   p.manufacturer,
                   p.authenticity,
                   p.color,
                   p.marking,
                   p.side_lr,
                   p.side_fr,
                   p.side_ud,
                   primary_oem.raw_number AS oem_number,
                   analogs.numbers        AS analog_numbers,
                   photos.ids             AS photo_ids,
                   donor_photos.ids       AS donor_photo_ids,
                   -- Применимость: сначала машина, с которой деталь снята,
                   -- потом — перечисленные в применимости. У контрактной
                   -- машины нет вовсе, а подходит она к нескольким, и без
                   -- второй половины такая позиция уезжает безадресной.
                   --
                   -- Впереди обоих — машина, вписанная у позиции в карточке
                   -- (задача 0303, inventory.PartVehicle): исправленная там
                   -- марка обязана уехать в объявление, иначе клиент видит
                   -- в карточке одну машину, а на Дроме другую.
                   ${carBrand}  AS car_brand,
                   ${carModel}  AS car_model,
                   -- Кузов и двигатель лежат в двух местах: своими полями
                   -- машины (их вводят руками и заполняет перенос) и ссылками
                   -- в каталог. Введённое руками сильнее — оно написано
                   -- в документах, а поколение подобрано по году.
                   ${carBody}    AS body_code,
                   ${carEngine}  AS engine_code,
                   ${carYear}    AS year,
                   -- Для названия в файле (задача 0335): вид как ввёл клиент,
                   -- год текстом как в Bazon и ПЕРВОЕ значение марки и модели.
                   -- Первое у применимости — по порядку строк, а не по алфавиту
                   -- (решение владельца 19.10.2026, «как в базон»).
                   -- Импорт таблицы кладёт в part_name даже полный заголовок.
                   -- Приход записан и у строки без номера объявления и карточки Дрома.
                   COALESCE(spelling.name, CASE WHEN p.drom_ad_number IS NULL AND NOT EXISTS (
                           SELECT 1 FROM stock_movement m WHERE m.part_id = p.id
                            AND m.movement_type = 'INTAKE' AND m.reason = 'Импорт из таблицы'
                       ) THEN pn.name END) AS part_name_text,
                   spelling.name AS source_spelling,
                   p.year_text,
                   ${titleBrand} AS title_brand,
                   ${titleModel} AS title_model,
                   -- Снята с машины или пришла контейнером: у контрактной
                   -- марка берётся из применимости, и «снято с» про неё
                   -- было бы неправдой.
                   d.id IS NOT NULL AS from_donor,
                   -- Для блока «<Вид> подходит:», который собирается из справочника
                   -- Bazon у позиций, заведённых у нас (задача 0342): «двигатель важен»
                   -- и строки применимости с моделью. Без параметров — номера ниже
                   -- не сдвигаются.
                   p.engine_matters,
                   fit.fit_rows,
                   -- Перенесена с объявления клиента на Дроме: заголовок
                   -- и описание тогда его, и уходят дословно (задача 0275).
                   p.drom_ad_number IS NOT NULL AS client_text
              FROM part p
              LEFT JOIN (
                  SELECT ps.part_id,
                         sum(ps.qty - ps.qty_reserved) AS qty_available,
                         -- Общий остаток: отличает «отложено целиком» от «нет».
                         sum(ps.qty) AS qty_total,
                         -- Только там, где деталь физически лежит: склад,
                         -- на котором остаток нулевой, — это не «где она»,
                         -- а строка раскладки, оставшаяся после продажи.
                         -- Несколько складов склеиваются через запятую: раскладка
                         -- ведётся по складам, одна позиция может лежать не на
                         -- одном, и назвать один из двух значило бы отправить
                         -- половину покупателей не туда.
                         string_agg(DISTINCT w.name, ', ') FILTER (WHERE ps.qty > 0)
                             AS warehouses,
                         -- Текст наличия и вилка дней — БЛИЖНЕГО из складов,
                         -- где деталь лежит: покупателю важен лучший срок,
                         -- а не любой. Берутся первым элементом массива,
                         -- упорядоченного по сроку, — и упорядочены все три
                         -- выражения ОДНИМ И ТЕМ ЖЕ ${nearest}, подставленным
                         -- из одного места. Разойдись порядок, объявление
                         -- получило бы «в наличии» с ближнего склада и «2–4
                         -- дня» с дальнего: ложь о товаре при исправном складе.
                         (array_agg(w.availability_note ${nearest})
                             FILTER (WHERE ps.qty > 0))[1] AS availability_note,
                         (array_agg(w.order_days_from ${nearest})
                             FILTER (WHERE ps.qty > 0))[1] AS order_days_from,
                         (array_agg(w.order_days_to ${nearest})
                             FILTER (WHERE ps.qty > 0))[1] AS order_days_to
                    FROM part_stock ps
                    JOIN warehouse w ON w.id = ps.warehouse_id
                   WHERE (?::bigint[] IS NULL OR ps.warehouse_id = ANY (?::bigint[]))
                   GROUP BY ps.part_id
              ) s ON s.part_id = p.id
              LEFT JOIN donor d ON d.id = p.donor_id
              LEFT JOIN part_drom_card dc ON dc.part_id = p.id
              -- Поставка, которая ещё не приехала. Джойн узкий намеренно:
              -- «в пути» — это не любая позиция без остатка, а только та,
              -- которую ждут контейнером. Позиция, заведённая черновиком
              -- и брошенная, ни в какой прайс попадать не должна.
              ${inTransitJoin}
              LEFT JOIN part_oem primary_oem
                     ON primary_oem.part_id = p.id AND primary_oem.is_primary
              LEFT JOIN (
                  -- В порядке заведения: файл переноса с Дрома кладёт номера
                  -- замен в порядке страницы клиента (задача 0277), и без
                  -- ORDER BY порядок в прайсе выбирал бы планировщик.
                  SELECT part_id, string_agg(raw_number, ',' ORDER BY id) AS numbers
                    FROM part_oem
                   WHERE NOT is_primary
                   GROUP BY part_id
              ) analogs ON analogs.part_id = p.id
              -- Главный снимок первым: площадка ставит первую ссылку
              -- обложкой объявления, и порядок здесь — это то, что покупатель
              -- увидит в списке, не открывая карточку.
              LEFT JOIN (
                  SELECT part_id,
                         string_agg(id::text, ',' ORDER BY is_main DESC, sort_order, id) AS ids
                    FROM part_photo
                   WHERE status = 'PROCESSED'
                   GROUP BY part_id
              ) photos ON photos.part_id = p.id
              -- Снимки машины, с которой снята деталь: для двигателя
              -- и коробки состояние машины — половина объявления. Главный
              -- первым, как и у снимков позиции: он уйдёт первым
              -- из донорских.
              --
              -- Джойн безусловный, а решает про него Java: у контрактной
              -- детали donor_id пуст, и тогда здесь просто NULL — ровно то,
              -- что нужно, чтобы у неё ничего не пустовало и не ломалось.
              LEFT JOIN (
                  SELECT donor_id,
                         string_agg(id::text, ',' ORDER BY is_main DESC, sort_order, id) AS ids
                    FROM donor_photo
                   WHERE status = 'PROCESSED'
                   GROUP BY donor_id
              ) donor_photos ON donor_photos.donor_id = p.donor_id
              LEFT JOIN catalog.part_kind kind ON kind.id = p.part_kind_id
              LEFT JOIN part_name pn ON pn.id = p.part_name_id
              -- «Вид детали» правится в карточке. Написание строки Bazon относится
              -- только к её «Запчасти»: при смене наименования берём уже новое.
              CROSS JOIN LATERAL (SELECT COALESCE(dc.drom_kind,
                      CASE WHEN p.bazon_part_name IS NOT NULL THEN
                          CASE WHEN lower(btrim(pn.name)) = lower(p.bazon_part_name)
                               THEN p.bazon_part_name ELSE pn.name END
                      END) AS name) spelling
              LEFT JOIN catalog.brand db ON db.id = d.brand_id
              LEFT JOIN catalog.model dm ON dm.id = d.model_id
              LEFT JOIN catalog.generation dg ON dg.id = d.generation_id
              LEFT JOIN catalog.modification dmo ON dmo.id = d.modification_id
              -- Марки и модели применимости — списком через запятую, как
              -- и номера-аналоги: деталь, подходящая к пяти машинам, иначе
              -- достанется одной из них.
              LEFT JOIN (
                  SELECT a.part_id,
                         string_agg(DISTINCT ab.name, ',') AS brands,
                         string_agg(DISTINCT am.name, ',') AS models,
                         (array_agg(ab.name ORDER BY a.id))[1] AS first_brand,
                         (array_agg(am.name ORDER BY a.id)
                             FILTER (WHERE am.name IS NOT NULL))[1] AS first_model,
                         -- Строки с моделью, в порядке ввода: из них сборщик
                         -- строит «подходит» по справочнику Bazon (задача 0342).
                         (json_agg(json_build_object(
                                 'modelId', a.model_id, 'generationId', a.generation_id,
                                 'label', a.generation_label, ${fitSelection}
                                 'yearFrom', a.year_from, 'yearTo', a.year_to)
                                 ORDER BY a.id) FILTER (WHERE a.model_id IS NOT NULL))::text AS fit_rows
                    FROM part_applicability a
                    JOIN catalog.brand ab ON ab.id = a.brand_id
                    LEFT JOIN catalog.model am ON am.id = a.model_id
                   GROUP BY a.part_id
              ) fit ON fit.part_id = p.id
             WHERE p.is_published AND NOT p.is_archived
               -- Колёса в прайс запчастей не идут: у площадки для шин
               -- и дисков свой формат со своими полями, и объявление
               -- «Шина 195/65 R15» среди запчастей уедет в чужую категорию.
               -- Отдельная выгрузка для них — своя задача.
               AND p.product_line = 'PART'
               AND p.status IN ${statuses}
               -- Черновик попадает в список статусов только у выгрузки,
               -- которая ожидаемый товар выгружает, — а вот «черновик, но
               -- не из поставки в пути» отсекается здесь и всегда. Без этого
               -- переключатель выгружал бы заодно всё, что кто-то завёл
               -- карточкой и не принял.
               AND (p.status <> 'DRAFT' OR in_transit.id IS NOT NULL)
               -- Ожидаемая позиция, у которой под предзаказом ВСЕ штуки, в прайс
               -- не идёт: продавать на площадке нечего. Позиция с частичным
               -- предзаказом остаётся (решение владельца 9 октября 2026,
               -- задача 0262). Счётчик выгрузки считает тем же текстом условия.
               --
               -- С задачи 0339 это условие стоит и в ДЕЛЬТЕ: дельта и полный
               -- прайс несут один и тот же набор, потому что в формате Bazon
               -- сказать «недоступна» нечем — state только «В наличии»
               -- (решение владельца 19.10.2026). Снятое с продажи уходит
               -- с сайта полным забором, как у Bazon.
               AND NOT ${preordered}
               -- Что вообще можно купить: свободный остаток, резерв у выгрузки,
               -- которая его выгружает, товар в пути (задача 0339). Проданного
               -- и обнулённого нет ни в прайсе, ни в дельте.
               AND ${inFile}
               -- Цена 0 в файл идёт — как у Bazon (задача 0339, решение
               -- владельца 19.10.2026): «0» у переехавшего клиента — поле,
               -- которое не заполнили, и на экране «Выгрузки» рядом со
               -- счётчиком такие позиции названы красной строкой.
               -- Позиция без состояния («Не указано», задача 0322) не уезжает,
               -- пока его не выберут: поле площадки двузначное, и молча
               -- отправленное «Б/у» — то самое ложное слово, от которого
               -- задача уходит. Текстом без параметров: номера ниже на месте.
               AND ${hasCondition}
               AND (?::numeric IS NULL OR p.price >= ?::numeric)
               AND (?::numeric IS NULL OR p.price <= ?::numeric)
               AND (?::text[]   IS NULL OR p.condition = ANY (?::text[]))
               -- Список в одну из двух сторон. COALESCE нужен для позиций
               -- без вида и без донора: при «только эти» они не проходят
               -- (мы не знаем, те ли они), при «кроме этих» — проходят,
               -- иначе исключение одной марки выкинуло бы и контрактные.
               AND (?::bigint[] IS NULL OR
                    CASE WHEN ?::boolean
                         THEN COALESCE(p.part_kind_id <> ALL (?::bigint[]), true)
                         ELSE p.part_kind_id = ANY (?::bigint[]) END)
               ${brandFilter}
            """;

    /**
     * Какой склад считается ближним, когда деталь лежит на нескольких.
     *
     * <p>Лучший срок, а не любой: покупатель поедет туда, где быстрее.
     * {@code COALESCE(…, 0)} здесь не формальность — склад, которому владелец
     * вилку не задавал, обязан считаться ближним относительно того, который
     * везут четыре дня: «не задано» у нас значит «ждать не надо», и ровно
     * поэтому склад без настроек ведёт себя как до задачи 0008.
     *
     * <p>Имя склада последним ключом — чтобы при равном сроке прайс не менял
     * ответ от запроса к запросу: два склада с одинаковой вилкой иначе
     * выбирались бы планировщиком, и объявление меняло бы текст наличия само.
     *
     * <p><b>Подставляется в три выражения сразу и живёт одной строкой.</b>
     * Три порядка, написанные порознь, однажды разойдутся — и тогда текст
     * наличия приедет с одного склада, а дни с другого.
     */
    private static final String NEAREST_WAREHOUSE = """
            ORDER BY COALESCE(w.order_days_from, 0), COALESCE(w.order_days_to, 0), w.name""";

    /**
     * Штуки позиции под предзаказом: сумма количеств строк сделок, а не их число.
     * Параметров нет — номера ниже не сдвигаются.
     */
    public static final String PREORDERED_QTY = """
            (SELECT COALESCE(sum(pre.quantity), 0) FROM deal_item pre
              WHERE pre.part_id = p.id AND pre.status = 'PREORDER')""";

    /**
     * Поставка «в пути» позиции — псевдоним {@code in_transit}, пусто, если позиция
     * товаром в пути не считается.
     *
     * <p><b>Карточка из документа поступления в пути не бывает никогда</b>
     * (задача 0360, решение владельца 30.10.2026: черновик не попадает в прайс
     * «ни при какой поставке»). Черновик поступления заводит карточку {@code DRAFT}
     * строкой документа, и, приписанная к ожидаемой поставке (а «+ Новая поставка»
     * заводит её {@code EXPECTED}), она уезжала в прайс «в пути» — до «Провести
     * документ», после «Отменить проводку», после «Отменить», а после удаления
     * проведённого поступления (задача 0367: статус остаётся {@code DONE}, ставится
     * {@code deleted_at}, а {@code StockLedger} возвращает карточке {@code DRAFT})
     * — тоже.
     *
     * <p>Различает <b>происхождение карточки</b> ({@code part.expected_origin}),
     * а не статус и не {@code deleted_at}. Ожидаемый товар прежнего пути
     * (задача 0170) — тоже {@code DRAFT} в поставке в пути, но заведён из карточки
     * поставки; принимают его проведённым документом, и после удаления этого
     * документа он обязан вернуться «в путь» (0367, «осталось принять»). Поэтому:
     * <ul>
     *   <li>строка непроведённого ({@code status <> 'DONE'}: черновик, отменённый)
     *       документа {@code INTAKE} снимает «в пути» у любой позиции — и у ожидаемой,
     *       пока её приход не проведён;</li>
     *   <li>любая строка документа {@code INTAKE} — выполненного, удалённого,
     *       какого угодно — снимает «в пути» у карточки, которую завели не ожидаемым
     *       товаром: она пришла документом и к «ожидаемому» не вернётся.</li>
     * </ul>
     * Удалённый документ отдельно не назван: удаляют только выполненный, и он
     * попадает во вторую ветку. Карточка без строк документа (перенос, прямой
     * SQL) ведёт себя как до 0360.
     *
     * <p>Один текст на прайс, дельту и счётчик выгрузки
     * {@code MarketplaceAccountService.countMatching}: признак «в пути» читают
     * {@link #PREORDERED}, {@link #IN_FILE}, количество и примечание прайса.
     * Параметров нет. Требует псевдоним {@code p}.
     */
    public static final String IN_TRANSIT_JOIN = """
            LEFT JOIN supply in_transit
                   ON in_transit.id = p.supply_id
                  AND in_transit.status IN ('EXPECTED', 'IN_TRANSIT')
                  AND NOT EXISTS (SELECT 1 FROM stock_document_line income_line
                                    JOIN stock_document income ON income.id = income_line.document_id
                                   WHERE income_line.part_id = p.id
                                     AND income.doc_type = 'INTAKE'
                                     AND (income.status <> 'DONE' OR NOT p.expected_origin))""";

    /**
     * Ожидаемая позиция полностью отложена под предзаказы (задачи 0170, 0262).
     *
     * <p>Одна строка на все места, где это условие нужно: отбор прайса
     * и дельты (позиции там нет — с задачи 0339 и в дельте) и
     * счётчик выгрузки {@code MarketplaceAccountService.countMatching}. Копия
     * в счётчике уже расходилась с генератором, поэтому он берёт этот текст.
     * Условие только для «товара в пути»: после прихода предзаказанная штука —
     * обычный резерв, и вычитать её здесь второй раз нельзя. Требует в запросе
     * псевдонимов {@code p} и {@code in_transit}.
     */
    public static final String PREORDERED = """
            (p.status = 'DRAFT' AND in_transit.id IS NOT NULL
              AND p.quantity - """ + PREORDERED_QTY + " <= 0)";

    /**
     * Позицию можно купить — и поэтому она в файле (задача 0339).
     *
     * <p>Один текст на прайс, дельту и счётчик выгрузки
     * {@code MarketplaceAccountService.countMatching}: счётчик, о нём
     * не знающий, обещал бы проданное. Требует псевдонимов {@code p},
     * {@code in_transit} и {@code s} с {@code qty_available} (свободное)
     * и {@code qty_total} (общее) по складам выгрузки. Параметров нет —
     * номера ниже не сдвигаются. Подставляется через {@link #inFile(boolean)}.
     */
    public static final String IN_FILE = """
            (COALESCE(s.qty_available, 0) > 0
              OR ${reservedToo} AND COALESCE(s.qty_total, 0) > 0
              OR p.status = 'DRAFT' AND in_transit.id IS NOT NULL)""";

    /**
     * {@link #IN_FILE} для выгрузки, которая резерв выгружает или нет.
     *
     * <p>Товар в пути сюда же: черновик в набор статусов попадает только
     * у выгрузки, которая его выгружает ({@code statuses}), так что ветка
     * про черновик у остальных ничего не находит.
     */
    public static String inFile(boolean reservedToo) {
        return IN_FILE.replace("${reservedToo}", reservedToo ? "true" : "false");
    }

    /**
     * У позиции выбрано состояние (задача 0322) — без него в прайс она не идёт.
     *
     * <p>Одна строка на прайс запчастей, дельту, прайс колёс
     * ({@code DromWheelGenerator}) и счётчик выгрузки
     * {@code MarketplaceAccountService.countMatching}: счётчик, о ней
     * не знающий, обещал бы позиции, которые не уедут. Поле площадки
     * двузначное («Новое» / «Б/у»), и позиция «Не указано», отправленная
     * как «Б/у», — ровно то ложное слово, ради которого задача заведена.
     * Объявления у такой позиции на площадке не бывает: снять состояние
     * правкой карточки нельзя ({@code PartService.update}), без состояния
     * заводится только ожидаемая позиция. Требует псевдонима {@code p}.
     */
    public static final String HAS_CONDITION = "p.condition IS NOT NULL";

    /** Марка и модель тегов {@code brandcars}/{@code model}: своя, иначе донора, иначе применимости. */
    private static final String CAR_BRAND =
            ru.partsflow.inventory.PartVehicle.brand("db.name, fit.brands");
    private static final String CAR_MODEL =
            ru.partsflow.inventory.PartVehicle.model("dm.name, fit.models");
    /** Первая марка и модель для названия в файле: у применимости — по порядку строк. */
    private static final String TITLE_BRAND =
            ru.partsflow.inventory.PartVehicle.brand("db.name, fit.first_brand");
    private static final String TITLE_MODEL =
            ru.partsflow.inventory.PartVehicle.model("dm.name, fit.first_model");
    private static final String CAR_BODY =
            ru.partsflow.inventory.PartVehicle.body("d.body_code, dg.code");
    private static final String CAR_ENGINE =
            ru.partsflow.inventory.PartVehicle.engine("d.engine_code, dmo.engine_code");
    private static final String CAR_YEAR = ru.partsflow.inventory.PartVehicle.year("d.year");

    /**
     * Отбор выгрузки по маркам — один текст на прайс, дельту и счётчик
     * {@code MarketplaceAccountService.countMatching} (задача 0303). Две копии
     * уже расходились: счётчик обещал одно число, а уезжало другое.
     *
     * <p>Марка берётся и из применимости, а не только из машины. У контрактной
     * детали донора нет вовсе, а марка у неё есть — и прайс её публикует тегом
     * brandcars именно отсюда. Пока отбор смотрел только на донора, «только
     * Toyota» отдавало 12 537 позиций там, где витрина по той же марке
     * показывала 16 529: четыре тысячи контрактных Тойот в прайс-лист
     * не попадали, хотя сам прайс объявляет их Тойотами. Два ответа на один
     * вопрос, и неправ был тот, о котором не спрашивали.
     *
     * <p>Машина позиции — своя, вписанная в карточке, иначе донора
     * ({@code PartVehicle.brandId}): деталь с донора Toyota, исправленная
     * на Lexus, уезжает в «только Lexus» и не уезжает в «только Toyota».
     *
     * <p>Шесть параметров, по порядку: список, «кроме», список ×4. Требует
     * в запросе псевдонимов {@code p} и {@code d} (донор, может быть пуст).
     * COALESCE нужен для позиций без марки: при «только эти» они не проходят
     * (мы не знаем, те ли они), при «кроме этих» — проходят, иначе исключение
     * одной марки выкинуло бы и контрактные.
     */
    public static final String BRAND_FILTER = """
            AND (?::bigint[] IS NULL OR
                 CASE WHEN ?::boolean
                      THEN COALESCE(""" + ru.partsflow.inventory.PartVehicle.brandId("d.brand_id")
            + " <> ALL (?::bigint[]), true)" + """

                           AND NOT EXISTS (SELECT 1 FROM part_applicability pa
                                            WHERE pa.part_id = p.id
                                              AND pa.brand_id = ANY (?::bigint[]))
                      ELSE (""" + ru.partsflow.inventory.PartVehicle.brandId("d.brand_id")
            + " = ANY (?::bigint[])" + """

                            OR EXISTS (SELECT 1 FROM part_applicability pa
                                        WHERE pa.part_id = p.id
                                          AND pa.brand_id = ANY (?::bigint[]))) END)""";

    /** Дельта — тот же запрос по списку позиций: формат обязан совпасть с прайсом. */
    private static final String DELTA_FILTER = " AND p.id = ANY (?)";

    /**
     * Статусы прайса и дельты: списанного в них нет.
     *
     * <p>Так площадка узнаёт об удалении: «при обновлении прайс-листа мы
     * проверяем, какие товары из него пропали, и убираем их с сайта». С задачи
     * 0339 дельта несёт тот же набор: «недоступна» в формате Bazon не сказать.
     */
    private static final String PRICE_STATUSES = "('IN_STOCK', 'SOLD')";

    /**
     * Тот же список плюс черновик — для выгрузки, которая выгружает товар
     * по ожидаемым поставкам.
     *
     * <p>Списком статусов, а не ещё одним параметром: он и так подставляется
     * в запрос текстом ({@code ${statuses}}), а новое условие в середине
     * {@code WHERE} сдвинуло бы номера всех параметров ниже — вместе
     * с фильтром дельты. Ошибка при этом была бы тихой: запрос собирается,
     * а сравнивается не то с не тем.
     */
    private static String statuses(String base, FeedSettings settings) {
        if (!settings.expectsGoodsInTransit()) {
            return base;
        }
        return base.substring(0, base.length() - 1) + ", 'DRAFT')";
    }

    private static final String ORDER = " ORDER BY p.id";

    private final EntityManager entityManager;
    private final DromPriceWriter writer;

    private final ru.partsflow.inventory.CatalogService catalog;

    public DromPriceGenerator(EntityManager entityManager, DromPriceWriter writer,
                              ru.partsflow.inventory.CatalogService catalog) {
        this.entityManager = entityManager;
        this.writer = writer;
        // Отбор по колонкам берётся у витрины: список колонок, выражения
        // и разбор «пусто / не пусто» обязаны быть одни на оба экрана.
        this.catalog = catalog;
    }

    /**
     * Разбирает отбор, ничего не записывая.
     *
     * <p><b>Зачем отдельно.</b> Условие, которое не разбирается, — например
     * колонка чужой линии товара, оставшаяся от прежней настройки, — до этого
     * всплывало посреди записи ответа: заголовки уже отправлены, и площадка
     * получала <b>200 и ноль байт</b>. Пустой файл она понимает буквально:
     * «товаров нет», то есть снимает все объявления вместе с накопленными
     * просмотрами. Проверка до открытия потока превращает это в честный отказ,
     * при котором прежний прайс остаётся в силе.
     */
    @Transactional(readOnly = true)
    public void checkFilter(FeedFilter filter) {
        catalog.columnFilter(filter.columns(), filter.words());
    }

    /**
     * Пишет прайс текущего арендатора в поток.
     *
     * @return сколько позиций записано — попадает в {@code publication_log},
     *         чтобы было с чем сверить «Замечания к товарам» в кабинете Дрома
     */
    @Transactional(readOnly = true)
    public int writeTo(OutputStream out) {
        return write(out, null, FeedFilter.everything(), null, FeedSettings.none());
    }

    /**
     * Пишет прайс одной выгрузки: только то, что проходит её отбор.
     *
     * <p>Выгрузок на одну площадку бывает несколько — у живого клиента пять
     * на Дром, разложенные по ценовым диапазонам, у каждой свой прайс-лист
     * в кабинете и своя цена размещения. Какая именно пришла за прайсом,
     * определяет токен в ссылке.
     */
    @Transactional(readOnly = true)
    public int writeTo(OutputStream out, FeedFilter filter) {
        return write(out, null, filter, null, FeedSettings.none());
    }

    /**
     * Прайс со ссылками на снимки.
     *
     * <p>Фотографии в прайсе — не украшение: по утверждению самой площадки
     * они увеличивают просмотры в четыре-пять раз, а на разборке продаёт
     * именно фотография. До этого прайс уходил без единой ссылки при том,
     * что снимки у нас лежат.
     *
     * @param photoBase постоянный адрес выдачи снимков этой выгрузки;
     *                  {@code null} — ссылки не пишутся вовсе. Пустой лучше
     *                  битого: объявление без фотографии хуже соседнего,
     *                  а объявление с картинкой-заглушкой площадка снимает
     */
    @Transactional(readOnly = true)
    public int writeTo(OutputStream out, FeedFilter filter, String photoBase) {
        return write(out, null, filter, photoBase, FeedSettings.none());
    }

    /**
     * Прайс одной выгрузки с её настройками сборки.
     *
     * <p>Отбор говорит, <b>что</b> уедет, настройки — <b>каким</b> оно уедет:
     * наценка или скидка на прайс-лист и округление результата. Цена на складе,
     * на витрине и у продавца при этом не меняется — тот же товар в зале
     * и по телефону продаётся за свои деньги, а комиссию площадки владелец
     * закладывает только в объявление.
     *
     * <p>Аннотация повторена намеренно: {@code @Transactional} перегрузкой
     * не наследуется, и метод без неё уходит {@code JdbcTemplate}'ом
     * в {@code public} — пятая ловушка того же вида в этом проекте.
     */
    @Transactional(readOnly = true)
    public int writeTo(OutputStream out, FeedFilter filter, String photoBase,
                       FeedSettings settings) {
        return write(out, null, filter, photoBase, settings);
    }

    /**
     * Прайс со ссылками и на снимки машин-доноров.
     *
     * <p>Для двигателя и коробки состояние машины — половина объявления:
     * покупатель смотрит, откуда снято и в каком была машина. Каким именно
     * наименованиям дописывать её снимки, решает выгрузка
     * ({@code FeedSettings.donorPhotoKinds}): у фары фотографии донора
     * в объявлении лишние.
     *
     * <p><b>Свой адрес, а не общий со снимками позиции.</b> Номера
     * у {@code donor_photo} и {@code part_photo} свои и пересекаются,
     * и один путь на оба означал бы, что по номеру снимка детали площадка
     * получает снимок машины, и наоборот.
     *
     * <p>Аннотация повторена намеренно: {@code @Transactional} перегрузкой
     * не наследуется, и метод без неё уходит {@code JdbcTemplate}'ом
     * в {@code public} — шестая ловушка того же вида в этом проекте.
     *
     * @param donorPhotoBase постоянный адрес выдачи снимков машин;
     *                       {@code null} — ссылки на них не пишутся вовсе
     */
    @Transactional(readOnly = true)
    public int writeTo(OutputStream out, FeedFilter filter, String photoBase,
                       String donorPhotoBase, FeedSettings settings) {
        return write(out, null, filter, photoBase, donorPhotoBase, settings);
    }

    /**
     * Отбор товара в выгрузку.
     *
     * <p><b>Пусто в любом поле — «без ограничения», а не «ничего».</b>
     * Выгрузка, у которой не заполнили цену, обязана отдавать весь склад:
     * пустой прайс площадка примет молча, и объявления пропадут вместе
     * с накопленными просмотрами, за которые и платят.
     *
     * <p><b>Склад меняет состав.</b> Выгрузка филиала показывает то, что
     * лежит в этом филиале: иначе покупатель приедет за деталью, которая
     * числится на другом конце города. Позиции, которой на складах выгрузки
     * нет, в файле нет вовсе (задача 0339; до неё она уезжала недоступной).
     *
     * <p>Резерв в отбор не входит: его выгружает настройка сборки
     * ({@code FeedSettings.reservedGoods}, задача 0339), как и товар в пути.
     *
     * @param conditions   {@code NEW}, {@code USED}, {@code REFURBISHED};
     *                     пусто — любое
     * @param warehouseIds пусто — все склады
     */
    /**
     * @param columns отбор по колонкам витрины: точное равенство,
     *                «колонка → значение». Владелец добавляет условия сам,
     *                и новое не требует ни миграции, ни правки генератора
     * @param words   то же вхождением: набранное руками ищется куском
     */
    public record FeedFilter(BigDecimal priceFrom, BigDecimal priceTo,
                             List<String> conditions, List<Long> warehouseIds,
                             List<Long> kindIds, boolean kindsExcluded,
                             List<Long> brandIds, boolean brandsExcluded,
                             java.util.Map<String, String> columns,
                             java.util.Map<String, String> words) {

        public FeedFilter(BigDecimal priceFrom, BigDecimal priceTo,
                          List<String> conditions, List<Long> warehouseIds,
                          List<Long> kindIds, boolean kindsExcluded,
                          List<Long> brandIds, boolean brandsExcluded) {
            this(priceFrom, priceTo, conditions, warehouseIds, kindIds, kindsExcluded,
                    brandIds, brandsExcluded, java.util.Map.of(), java.util.Map.of());
        }

        public static FeedFilter everything() {
            return new FeedFilter(null, null, List.of(), List.of(),
                    List.of(), false, List.of(), false);
        }
    }

    /**
     * Пишет дельту — те же позиции в том же формате, только выбранные.
     *
     * <p>Формат обязан совпадать с форматом исходного прайса: Дром разбирает
     * дельту той же настройкой, и смена формата — ошибка на их стороне.
     * Поэтому здесь тот же писатель и тот же запрос, отличается только фильтр.
     *
     * <p>Проданной позиции в дельте нет (задача 0339): в формате Bazon
     * сказать «недоступна» нечем, а «В наличии» о проданной — неправда.
     * Снятое с продажи уходит с сайта полным забором прайса.
     */
    @Transactional(readOnly = true)
    public int writeDelta(OutputStream out, List<Long> partIds) {
        return writeDelta(out, partIds, FeedFilter.everything(), FeedSettings.none());
    }

    /**
     * Дельта одной выгрузки: те же позиции, но её отбором.
     *
     * <p>Отбор обязателен, а не «для полноты». У клиента прайс-листов
     * несколько, и позиция, не проходящая отбор конкретного, уехав в него,
     * создаст там объявление, которого владелец не заводил, — и снять его
     * будет нечем до полного забора.
     */
    @Transactional(readOnly = true)
    public int writeDelta(OutputStream out, List<Long> partIds, FeedFilter filter) {
        return writeDelta(out, partIds, filter, FeedSettings.none());
    }

    /**
     * Дельта одной выгрузки — её отбором и её настройками сборки.
     *
     * <p><b>Настройки обязательны здесь ровно так же, как отбор.</b> Дельта
     * несёт текущее состояние позиции и перебивает то, что стоит на площадке:
     * уйдя без наценки, она вернула бы объявлению складскую цену через
     * несколько секунд после того, как полный прайс поставил цену с наценкой,
     * — и владелец увидел бы это только на чужом сайте.
     */
    @Transactional(readOnly = true)
    public int writeDelta(OutputStream out, List<Long> partIds, FeedFilter filter,
                          FeedSettings settings) {
        return writeDelta(out, partIds, filter, settings, null, null);
    }

    /**
     * Дельта со ссылками на снимки — та же строка позиции, что в полном прайсе.
     *
     * <p><b>Снимки в дельте с задачи 0333.</b> Раньше она шла без них
     * намеренно: элемент {@code <photo>} был необязательным, и его отсутствие
     * ничего площадке не говорило. В формате Bazon {@code <photoUrls>} есть
     * у каждой позиции, и пустой контейнер — это утверждение «снимков нет»
     * (так у Bazon выглядят 2 позиции из 20 324). Дельта без ссылок
     * сообщала бы площадке именно это — и объявление, проданное или
     * подешевевшее, могло бы остаться без фотографий, а на разборке продаёт
     * фотография. Поэтому дельта несёт ровно то, что несёт полный прайс.
     *
     * <p>Аннотация повторена намеренно: {@code @Transactional} перегрузкой
     * не наследуется.
     *
     * @param photoBase      постоянный адрес выдачи снимков этой выгрузки;
     *                       {@code null} — ссылки не пишутся
     * @param donorPhotoBase то же для снимков машины-донора
     */
    @Transactional(readOnly = true)
    public int writeDelta(OutputStream out, List<Long> partIds, FeedFilter filter,
                          FeedSettings settings, String photoBase, String donorPhotoBase) {
        if (partIds == null || partIds.isEmpty()) {
            return 0;
        }
        return write(out, partIds, filter, photoBase, donorPhotoBase, settings);
    }

    /**
     * Прежняя подпись — без адреса снимков машины.
     *
     * <p>Снимки донора появились позже, а зовущих у сборки пять. Делегирующий
     * метод оставляет их нетронутыми: тот, кто про машину ничего не передал,
     * получает прайс ровно таким, каким получал раньше.
     */
    private int write(OutputStream out, List<Long> partIds, FeedFilter filter, String photoBase,
                      FeedSettings settings) {
        return write(out, partIds, filter, photoBase, null, settings);
    }

    private int write(OutputStream out, List<Long> partIds, FeedFilter filter, String photoBase,
                      String donorPhotoBase, FeedSettings settings) {
        Session session = entityManager.unwrap(Session.class);

        // Условия по колонкам витрины: их собирает сам отбор витрины, чтобы
        // выражения и белый список колонок жили в одном месте. Идут в конец,
        // перед фильтром дельты, — иначе сдвинулись бы номера параметров
        // у всех условий выше.
        var byColumns = catalog.columnFilter(filter.columns(), filter.words());
        String columnsSql = byColumns.map(f -> " AND " + f.sql()).orElse("");
        List<Object> columnArgs = byColumns
                .map(ru.partsflow.inventory.CatalogService.ColumnFilter::args)
                .orElseGet(List::of);

        // Прайс и дельта отбирают одно и то же (задача 0339): у дельты
        // отличается только список позиций.
        String sql = SQL.replace("${inTransitJoin}", IN_TRANSIT_JOIN)
                .replace("${preordered}", PREORDERED)
                .replace("${preorderedQty}", PREORDERED_QTY)
                .replace("${inFile}", inFile(settings.exportsReserved()))
                .replace("${statuses}", statuses(PRICE_STATUSES, settings))
                // Порядок «кто ближний» подставляется во все три выражения
                // разом: написанный порознь, он однажды разойдётся.
                .replace("${nearest}", NEAREST_WAREHOUSE)
                .replace("${carBrand}", CAR_BRAND)
                .replace("${carModel}", CAR_MODEL)
                .replace("${titleBrand}", TITLE_BRAND)
                .replace("${titleModel}", TITLE_MODEL)
                .replace("${textBlock}", ru.partsflow.inventory.TextBlock.EFFECTIVE_SQL)
                .replace("${carBody}", CAR_BODY)
                .replace("${carEngine}", CAR_ENGINE)
                .replace("${carYear}", CAR_YEAR)
                .replace("${brandFilter}", BRAND_FILTER)
                .replace("${hasCondition}", HAS_CONDITION)
                + columnsSql + (partIds == null ? "" : DELTA_FILTER) + ORDER;

        return session.doReturningWork(connection -> {
            boolean selectionAvailable;
            try (var check = connection.createStatement();
                 var result = check.executeQuery("SELECT to_regclass('part_applicability_body') IS NOT NULL "
                         + "AND to_regclass('part_applicability_motor') IS NOT NULL")) {
                result.next();
                selectionAvailable = result.getBoolean(1);
            }
            String selectionSql = selectionAvailable ? """
                    'bodyIds', (SELECT coalesce(json_agg(b.bazon_body_id), '[]'::json)
                                  FROM part_applicability_body b WHERE b.applicability_id = a.id),
                    'motorIds', (SELECT coalesce(json_agg(m.bazon_motor_id), '[]'::json)
                                   FROM part_applicability_motor m WHERE m.applicability_id = a.id),
                    """ : "'bodyIds', '[]'::json, 'motorIds', '[]'::json,";
            try (PreparedStatement statement = connection.prepareStatement(sql.replace("${fitSelection}", selectionSql))) {
                statement.setFetchSize(FETCH_SIZE);

                // Параметры идут в порядке появления в SQL: сначала склады
                // в подзапросе остатка, потом цена и состояние.
                java.sql.Array warehouses = filter.warehouseIds() == null
                        || filter.warehouseIds().isEmpty()
                        ? null
                        : connection.createArrayOf("bigint", filter.warehouseIds().toArray());
                java.sql.Array conditions = filter.conditions() == null
                        || filter.conditions().isEmpty()
                        ? null
                        : connection.createArrayOf("text", filter.conditions().toArray());

                statement.setArray(1, warehouses);
                statement.setArray(2, warehouses);
                statement.setBigDecimal(3, filter.priceFrom());
                statement.setBigDecimal(4, filter.priceFrom());
                statement.setBigDecimal(5, filter.priceTo());
                statement.setBigDecimal(6, filter.priceTo());
                statement.setArray(7, conditions);
                statement.setArray(8, conditions);

                java.sql.Array kinds = filter.kindIds() == null || filter.kindIds().isEmpty()
                        ? null
                        : connection.createArrayOf("bigint", filter.kindIds().toArray());
                java.sql.Array brands = filter.brandIds() == null || filter.brandIds().isEmpty()
                        ? null
                        : connection.createArrayOf("bigint", filter.brandIds().toArray());

                statement.setArray(9, kinds);
                statement.setBoolean(10, filter.kindsExcluded());
                statement.setArray(11, kinds);
                statement.setArray(12, kinds);
                statement.setArray(13, brands);
                statement.setBoolean(14, filter.brandsExcluded());
                // По четыре на ветку: марка сверяется и с машиной, и
                // с применимостью — у контрактной детали она только там.
                statement.setArray(15, brands);
                statement.setArray(16, brands);
                statement.setArray(17, brands);
                statement.setArray(18, brands);

                int next = 19;
                for (Object arg : columnArgs) {
                    statement.setObject(next++, arg);
                }
                if (partIds != null) {
                    statement.setArray(next, connection.createArrayOf("bigint", partIds.toArray()));
                }
                try (ResultSet rs = statement.executeQuery()) {
                    return writer.write(out,
                            new OfferCursor(rs, photoBase, donorPhotoBase, settings,
                                    new ru.partsflow.catalog.BazonFitsResolver(connection)));
                }
            } catch (XMLStreamException e) {
                // doReturningWork пропускает только SQLException; заворачиваем,
                // а разворачивает вызывающий по getCause.
                throw new SQLException("Не удалось записать прайс Дрома", e);
            }
        });
    }

    /** Итератор поверх курсора: строки не накапливаются. */
    private static final class OfferCursor implements Iterator<DromOffer> {

        private final ResultSet resultSet;
        private final String photoBase;

        /**
         * Адрес выдачи снимков машины-донора; {@code null} — их не пишем.
         *
         * <p>Отдельный от {@link #photoBase} по необходимости, а не для
         * порядка: номера снимков детали и машины живут в разных таблицах
         * и пересекаются.
         */
        private final String donorPhotoBase;

        /**
         * Как собирается файл: наценка на прайс-лист и округление.
         *
         * <p>Применяются здесь, а не в SQL, и не в писателе. Не в SQL —
         * потому что отбор по цене спрашивает про цену склада («от 50 000 ₽»
         * значит «дорогой товар», а не «дорогое объявление»), и умножение
         * внутри запроса сдвинуло бы границы отбора у всех выгрузок разом.
         * Не в писателе — потому что {@link DromOffer} по своему определению
         * это «ровно те данные, что уходят в один offer»: цена в нём обязана
         * быть той, которую увидит покупатель.
         */
        private final FeedSettings settings;

        /**
         * Сборщик блока «подходит» по справочнику Bazon (задача 0342): ходит по
         * соединению сборки и помнит ответы на всё время прайса.
         */
        private final ru.partsflow.catalog.BazonFitsResolver fits;

        /** О чём уже сказано в журнале: пропуск справочника повторяется на тысячах позиций. */
        private final java.util.Set<String> reportedGaps = new java.util.HashSet<>();

        private Boolean hasNext;

        private OfferCursor(ResultSet resultSet, String photoBase, String donorPhotoBase,
                            FeedSettings settings, ru.partsflow.catalog.BazonFitsResolver fits) {
            this.resultSet = resultSet;
            this.photoBase = photoBase;
            this.donorPhotoBase = donorPhotoBase;
            this.settings = settings;
            this.fits = fits;
        }

        @Override
        public boolean hasNext() {
            if (hasNext == null) {
                try {
                    hasNext = resultSet.next();
                } catch (SQLException e) {
                    throw new IllegalStateException("Обход прайса прервался", e);
                }
            }
            return hasNext;
        }

        @Override
        public DromOffer next() {
            if (!hasNext()) {
                throw new NoSuchElementException();
            }
            hasNext = null;
            try {
                return map(resultSet, photoBase, donorPhotoBase, settings, bazonFits());
            } catch (SQLException e) {
                throw new IllegalStateException("Не удалось прочитать позицию прайса", e);
            }
        }

        /**
         * Ссылки на снимки — постоянные адреса нашей выдачи, а не подписанные
         * ссылки в хранилище. Подписанная живёт часы и протухнет между
         * заборами прайса, а объявление с мёртвой картинкой площадка снимает.
         *
         * <p>Сколько их уедет, задаёт выгрузка ({@code photoLimit}): площадки
         * считают снимки по-разному, и десять зашитых были решением за
         * владельца. Порядок при этом прежний и не случайный — главный снимок
         * первым, дальше по расстановке: обрезка берёт первые, а первую ссылку
         * площадка ставит обложкой объявления.
         */
        private static List<String> photoLinks(String ids, String base,
                                               ru.partsflow.publishing.FeedSettings settings) {
            if (base == null || ids == null || ids.isBlank()) {
                return List.of();
            }
            return java.util.Arrays.stream(ids.split(","))
                    .limit(settings.photosPerOffer())
                    .map(id -> base + id + ".jpg")
                    .toList();
        }

        /**
         * Ссылки на снимки объявления: сначала свои, потом машины-донора.
         *
         * <p><b>Порядок здесь — это решение, а не случайность.</b> Предел
         * числа снимков у выгрузки один на объявление, и обрезка берёт первые:
         * значит донорские стоят после своих и вытесняются сами, а не
         * вытесняют. Обратный порядок означал бы объявление о фаре,
         * в котором вместо фары видно чужой капот, — и владелец узнал бы
         * об этом с чужого сайта.
         *
         * <p>Снимки машины дописываются только тем наименованиям, которые
         * владелец отметил у этой выгрузки. У контрактной детали донора нет
         * вовсе — {@code donorIds} тогда {@code null}, и список остаётся
         * ровно таким, каким был до появления настройки.
         */
        private static List<String> photoLinks(String ids, String donorIds, Long partKindId,
                                               String base, String donorBase,
                                               ru.partsflow.publishing.FeedSettings settings) {
            if (base == null) {
                return List.of();
            }

            java.util.List<String> links = new java.util.ArrayList<>();
            if (ids != null && !ids.isBlank()) {
                for (String id : ids.split(",")) {
                    links.add(base + id + ".jpg");
                }
            }
            if (donorBase != null && donorIds != null && !donorIds.isBlank()
                    && settings.donorPhotosFor(partKindId)) {
                for (String id : donorIds.split(",")) {
                    links.add(donorBase + id + ".jpg");
                }
            }
            return links.stream().limit(settings.photosPerOffer()).toList();
        }

        /**
         * У перенесённого блока строки совместимости дословные, подпись следует за
         * текущим видом. У заведённой у нас позиции блок собирается по справочнику (0342).
         * Перенесённый сильнее: это текст, который клиент уже видит на Дроме, и
         * «идентично Bazon» — решение владельца; собранный по нашим годам может
         * разойтись с ним на стыке поколений.
         */
        private String bazonFits() throws SQLException {
            String carried = resultSet.getString("bazon_fits");
            String json = resultSet.getString("fit_rows");
            String kind = DromTitle.kind(resultSet.getString("part_name_text"),
                    resultSet.getString("part_kind"));
            String source = resultSet.getString("source_spelling");
            if (source != null) {
                kind = DromTitle.capitalize(source);
                if (carried != null) {
                    // Только подпись следует за видом. Совместимые автомобили из
                    // прежнего прайса уже записаны словами продавца, включая переносы.
                    int end = carried.indexOf('\n');
                    if (end > 0 && carried.charAt(end - 1) == '\r') {
                        end--;
                    }
                    carried = kind + " подходит:" + (end < 0 ? "" : carried.substring(end));
                }
            }
            if (json == null || kind == null) {
                return carried;
            }
            List<ru.partsflow.catalog.BazonFitsResolver.Row> rows;
            try {
                rows = FIT_ROWS.readValue(json, new com.fasterxml.jackson.core.type.TypeReference<>() {
                });
            } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                throw new IllegalStateException("Применимость позиции не прочитана", e);
            }
            if (carried != null && rows.stream().noneMatch(row ->
                    !row.bodyIds().isEmpty() || !row.motorIds().isEmpty())) {
                return carried;
            }
            var result = fits.resolve(rows, resultSet.getBoolean("engine_matters"));
            for (String gap : result.gaps()) {
                if (reportedGaps.add(gap)) {
                    LOG.warn("Блок «подходит» не собран: {}", gap);
                }
            }
            return ru.partsflow.catalog.BazonFits.block(kind, result.lines());
        }

        private static DromOffer map(ResultSet rs, String photoBase, String donorPhotoBase,
                                     FeedSettings settings, String bazonFits)
                throws SQLException {
            return new DromOffer(
                    Long.toString(rs.getLong("number")),
                    rs.getString("title"),
                    rs.getString("part_kind"),
                    rs.getString("description"),
                    // Цена объявления, а не складская: наценку площадки
                    // владелец закладывает в прайс-лист, а не в товар.
                    settings.priceFor(rs.getBigDecimal("price")),
                    rs.getBigDecimal("qty_available"),
                    enumOf(PartCondition.class, rs.getString("condition")),
                    rs.getString("manufacturer"),
                    rs.getString("oem_number"),
                    splitAnalogs(rs.getString("analog_numbers")),
                    enumOf(LateralSide.class, rs.getString("side_lr")),
                    enumOf(LongitudinalSide.class, rs.getString("side_fr")),
                    enumOf(VerticalSide.class, rs.getString("side_ud")),
                    rs.getString("color"),
                    rs.getString("marking"),
                    // Где лежит и когда можно забрать — одним объектом: текст
                    // наличия и вилка принадлежат тому же складу, по которому
                    // посчитан срок, и расходиться им нельзя.
                    new DromOffer.Placement(
                            rs.getString("warehouses"),
                            rs.getString("availability_note"),
                            // getObject, а не getInt: тот отдаёт на незаданные
                            // дни ноль, а ноль здесь значит «забрать сегодня».
                            rs.getObject("order_days_from", Integer.class),
                            rs.getObject("order_days_to", Integer.class)),
                    photoLinks(rs.getString("photo_ids"), rs.getString("donor_photo_ids"),
                            kindId(rs), photoBase, donorPhotoBase, settings),
                    rs.getString("car_brand"),
                    rs.getString("car_model"),
                    rs.getString("body_code"),
                    rs.getString("engine_code"),
                    year(rs),
                    rs.getBoolean("from_donor"),
                    rs.getString("text_block"),
                    rs.getString("video_url"),
                    // Приписка про установку: решение выгрузки, а не позиции.
                    // Выключена или цены нет — null, и описание собирается
                    // ровно как раньше.
                    settings.installationNoteFor(rs.getBigDecimal("installation_price")),
                    // Приставка в начало объявления — решение выгрузки, а не
                    // позиции: «ожидается поступление» у товара в пути, своя
                    // у отложенного целиком (задача 0339). Обе сразу у одной
                    // позиции не бывают: у товара в пути нет склада.
                    leadNote(rs, settings),
                    rs.getString("authenticity"),
                    rs.getBoolean("client_text"),
                    rs.getString("part_name_text"),
                    rs.getString("year_text"),
                    rs.getString("title_brand"),
                    rs.getString("title_model"),
                    bazonFits);
        }

        /** Приставка первой строкой описания: товар в пути или в резерве. */
        private static String leadNote(ResultSet rs, FeedSettings settings) throws SQLException {
            String expected = settings.expectedNoteFor(rs.getBoolean("in_transit"));
            return expected != null ? expected : settings.reservedNoteFor(rs.getBoolean("reserved"));
        }

        /**
         * Вид детали числом; {@code null} — наименование не сопоставлено.
         *
         * <p>Через {@code wasNull}, а не {@code getLong}: тот отдаёт на пустое
         * значение ноль, а «ноль» в списке отмеченных наименований случайно
         * совпал бы — и снимки машины уехали бы позициям, у которых вид
         * детали просто не разобран. У переехавшего клиента таких тысячи.
         */
        private static Long kindId(ResultSet rs) throws SQLException {
            long value = rs.getLong("part_kind_id");
            return rs.wasNull() ? null : value;
        }

        /** Года у контрактной детали нет, а {@code getInt} отдаёт на это ноль. */
        private static Integer year(ResultSet rs) throws SQLException {
            int value = rs.getInt("year");
            return rs.wasNull() ? null : value;
        }

        /**
         * Запятая внутри номера не встречается: кросс-номера делит при записи
         * {@code OemNumbers.list} и тем же знаком, поэтому разбор обратно
         * без потерь.
         */
        private static List<String> splitAnalogs(String joined) {
            return joined == null || joined.isBlank()
                    ? List.of()
                    : List.copyOf(Arrays.asList(joined.split(",")));
        }

        private static <E extends Enum<E>> E enumOf(Class<E> type, String value) {
            return value == null || value.isBlank() ? null : Enum.valueOf(type, value);
        }
    }
}
