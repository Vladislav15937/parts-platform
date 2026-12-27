import { rightsAs } from '../test/rights';
import { afterAll, afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';
import { act, cleanup, fireEvent, render, waitFor } from '@testing-library/react';

import { CatalogScreen } from './CatalogScreen';
import { CustomersScreen } from './CustomersScreen';
import { DealsScreen } from './DealsScreen';
import { DeliveryScreen } from './DeliveryScreen';
import { DonorScreen } from './DonorScreen';
import { FeedsScreen } from './FeedsScreen';
import { ImportScreen } from './ImportScreen';
import { IntakeScreen } from './IntakeScreen';
import { InventoryReconcile } from './InventoryReconcile';
import { InventoryScreen } from './InventoryScreen';
import { LabelsScreen } from './LabelsScreen';
import { MembersScreen } from './MembersScreen';
import { OrdersScreen } from './OrdersScreen';
import { OrganizationScreen } from './OrganizationScreen';
import { OutboxScreen } from './OutboxScreen';
import { ReportsScreen } from './ReportsScreen';
import { ReturnsScreen } from './ReturnsScreen';
import { PaymentsScreen } from './PaymentsScreen';
import { SellerScreen } from './SellerScreen';
import { SettingsScreen } from './SettingsScreen';
import { FeatureAvailability } from '../features/availability';
import { StockMovesScreen } from './StockMovesScreen';
import { IncomesScreen } from './IncomesScreen';
import { AuditJournalScreen } from './AuditJournalScreen';
import { UnmatchedScreen } from './UnmatchedScreen';
import { WheelsScreen } from './WheelsScreen';
import { ReferencePanel } from '../reference/ReferencePanel';
import { TABS, type Tab } from './tabs';
import {
  PHONE_WIDTH, closeBrowser, measurePage, measureWidths, openBrowser,
} from '../test/narrowViewport';

/**
 * Ни один раздел приложения не уезжает вбок на телефоне (задача 0032).
 *
 * <p><b>Как выглядело для человека.</b> Владелец открывает раздел с телефона,
 * ведёт список вниз — и страница всё время сползает вбок: уезжает не таблица
 * внутри своей обёртки, а вся страница вместе с рельсом и шапкой. Чем длиннее
 * список, тем труднее по нему идти, а приёмщик и продавец работают с телефона.
 *
 * <p><b>Почему перебором, а не по одному экрану.</b> За два дня нашлись три
 * находки одного класса — общий `div.row` (0027), таблицы без `table-scroll`
 * (0030), список выбора и подпись в рамке отбора (0031), — и каждая нашлась
 * только потому,
 * что кто-то догадался померить именно этот экран. Разделов больше двадцати,
 * и число растёт каждым кругом: поймать четвёртый глазами — вопрос везения.
 * То же самое было с эндпоинтами без экрана, и остановил это перебор
 * (`tools/endpoint-coverage.py`), а не внимательность.
 *
 * <p><b>Список разделов — тот же, что у рельса</b> (`tabs.ts`). Переписанный
 * рядом, он разошёлся бы с рельсом на первом же новом экране — и разошёлся бы
 * молча, оставив новый раздел без сторожа. Отрисовка каждого раздела своя
 * (свойства у экранов разные), но `RENDERERS` объявлен `Record<Tab, …>`:
 * новый раздел, добавленный в рельс, валит сборку, пока его сюда не внесли.
 *
 * <p><b>Меряет настоящий браузер.</b> jsdom раскладку не считает вовсе —
 * `scrollWidth` и `clientWidth` у него всегда 0, — и такой тест зеленел бы
 * на любой вёрстке. Разметку экраны дают настоящую: они отрисовываются здесь
 * же, а измеряется их разметка в настоящей оболочке приложения.
 *
 * <p><b>Чего он не меряет — чтобы на него не полагались шире, чем он есть.</b>
 * Раздел меряется в том виде, в каком открывается: карточка позиции, открытая
 * выгрузка, раскрытые затраты машины и витрина с непустой выдачей — это уже
 * другие состояния, и сюда они не входят. Выдачу и набранную корзину продавца
 * (на 360 и 390, с высотой строки) меряет `sellerBasketNarrow.test.tsx`:
 * корзина уезжала вбок, а отсюда этого видно не было (задача 0328).
 * Ширина, которую даёт содержимое,
 * держится на фикстурах ниже: где список наполняет клиент, там в ответе стоит
 * то, что бывает у живого клиента.
 */

/**
 * Разделы, которые уезжают вбок **сегодня**, с причиной и номером задачи.
 *
 * <p>Это очередь работы, а не разрешение, — как `ПРОБЕЛ`
 * в `tools/endpoint-coverage.py`. Пометка без причины не принимается,
 * и список обязан пустеть.
 *
 * <p>Поэтому раздел отсюда меряется наоборот: он **обязан** оказаться шире
 * экрана. Починили — тест падает и требует убрать строку: список известных
 * поломок, который зеленеет и после починки, через месяц перестают читать.
 *
 * <p><b>Сегодня список пуст.</b> «Машины» и «Сотрудники» ушли отсюда
 * задачей 0030 (572 → 390 и 608 → 390), «Отчёты» и «Выгрузки» — задачей 0031
 * (589 → 390 и 541 → 390). У последних двух причина оказалась разной,
 * хотя обе про элемент, чью ширину задаёт содержимое: у «Отчётов» это
 * `<select>` с пунктом «404 · Volkswagen Transporter T5 2009» — 552 пикселя
 * при 322 доступных, у «Выгрузок» — поле в рамке отбора с неразрывной
 * подписью, а `fieldset` в таблице стилей браузера растёт под свой минимум
 * (`min-inline-size: min-content`), а не обрезает его.
 */
const KNOWN_WIDE: Partial<Record<Tab, string>> = {};

/**
 * Раздел, который уезжает вбок **не везде**, — и потому не проверяется никак.
 *
 * <p>«Склады» нашёл этот самый перебор, и нашёл на первом же прогоне CI:
 * на рабочей машине раздел укладывается впритык (390 из 390), а на раннере
 * даёт 415. Разница не в коде — в шрифтах: Noto Sans приложение тянет
 * из сети, в замере её нет, и подстановка у macOS и ubuntu разная. То есть
 * раздел стоит на самой границе и переваливает за неё от смены шрифта,
 * масштаба или длины названия склада у клиента.
 *
 * <p>Строгая проверка тут невозможна ни в одну сторону: «обязан быть шире»
 * упадёт на рабочей машине, «обязан помещаться» — на CI. Мягкая — это
 * честное «не знаем», а не разрешение, и уйти строка отсюда должна вместе
 * с починкой.
 *
 * <p><b>Сегодня список пуст.</b> «Склады» починены задачей 0030 вместе
 * с «Машинами» и «Сотрудниками» — это и был тот третий табличный экран,
 * о котором задача предупреждала, что поиском по коду он не найдётся.
 * Мерятся они теперь строго, как все: обёрнутая таблица укладывается
 * и в 390, и в 320, и на шрифте пошире — то есть запаса хватает на разницу
 * между macOS и раннером, из-за которой раздел сюда и попал.
 */
const BORDERLINE: Partial<Record<Tab, string>> = {};

/**
 * Данные отвечают шириной, а не только формой.
 *
 * <p>`<select>` меряется по самому длинному пункту, таблица — по самой
 * длинной клетке: на пустом ответе оба помещаются куда угодно, и проверка
 * зеленела бы на сломанном экране. Поэтому списки, ширину которых задаёт
 * клиент, отвечают тем, что бывает у живого клиента: «Toyota Land Cruiser
 * Prado 2008 · №261», «Мару Групп Владивосток», «54 YARD».
 */
const DONORS = [
  {
    id: 1, code: '261', brand: 'Toyota', model: 'Land Cruiser Prado', year: 2008,
    vin: 'JTEBH9FJ40K012345', status: 'DISMANTLING', note: 'Синий маркер!!!',
    location: 'Ряд 3, место 12',
  },
  {
    id: 2, code: '350', brand: 'Mitsubishi', model: 'Pajero Sport', year: 2011,
    vin: null, status: 'DISMANTLED', note: 'ACV40 2AZFE', location: null,
  },
  // Купленная машина, у которой в строке стоят обе кнопки: «В разбор»
  // и «Затраты». Это обычное состояние — машины покупают быстрее,
  // чем разбирают.
  {
    id: 3, code: '404', brand: 'Volkswagen', model: 'Transporter T5', year: 2009,
    vin: 'WV2ZZZ7HZ9H123456', status: 'PURCHASED', note: 'Эвакуатор оплачен',
    location: 'Площадка 2, ряд 5',
  },
];

/**
 * Склады — с длинным названием, потому что называет их клиент.
 *
 * <p>«Ткацкая» и «Дальний» помещаются в телефон при любой вёрстке, и на них
 * проверка молчала: `<select>` в Chrome шириной с самый длинный пункт, а тут
 * пункт короткий. У живого клиента склад называется «Основной склад
 * на Ткацкой, бокс 3 (второй этаж)» — и на нём «Колёса» уезжали вбок на 529
 * при 390 (задача 0041), а «Выгрузки» до того на 465 при 390 (задача 0031).
 *
 * <p>До 0041 длинное имя стояло в отдельной проверке, только для «Выгрузок»:
 * в общей фикстуре оно валило «Колёса», а это была другая задача. Теперь
 * исключений нет, и имя стоит в общей — то есть длину меряют **все** разделы,
 * а не тот, про который вспомнили. Это ровно то, ради чего заведён перебор.
 */
const WAREHOUSES = [
  {
    id: 1, branchId: 1, name: 'Основной склад на Ткацкой, бокс 3 (второй этаж)',
    branchName: 'Основной склад', cells: 128,
    // Колонка «Наличие в объявлении» тоже тянет ширину, и мерить её надо
    // тем, что бывает у клиента: текст наличия пишет владелец своими
    // словами (задача 0008).
    availabilityNote: 'в наличии', orderDaysFrom: 0, orderDaysTo: null,
  },
  {
    id: 2, branchId: 1, name: '54 YARD', branchName: 'Основной склад', cells: 0,
    availabilityNote: 'под заказ, из Японии', orderDaysFrom: 2, orderDaysTo: 4,
  },
];

const SUPPLIES = [
  {
    id: 1, kind: 'CONTAINER', number: '18', supplierName: 'Мару Групп Владивосток',
    status: 'ARRIVED', arrivedOn: '2026-08-30',
  },
];

const MEMBERS = [
  {
    id: 1, number: 1024, login: 'vladimir.petrov', displayName: 'Владимир Петров',
    role: 'OWNER', active: true, lastLoginAt: '2026-09-05T20:01:00Z',
  },
];

// Роли и права (задача 0044): длинное название роли и полный справочник —
// так раздел «Роли» и галочки прав растягивают экран у клиента.
const ACCESS_ROLES = [
  { id: 1, name: 'Владелец', owner: true, permissions: [], members: 1 },
  { id: 2, name: 'Кладовщик второй смены на Ткацкой (склад и приёмка)', owner: false,
    permissions: ['intake.receive', 'photos.manage', 'stock.move', 'part.cell'], members: 12 },
];

const ACCESS_MEMBERS = [
  { memberId: 1, roleId: 1, roleName: 'Владелец', owner: true, added: [], removed: [], effective: [] },
];

const ACCESS_CATALOG = [
  { title: 'Приёмка', permissions: [
    { key: 'intake.receive', title: 'Принимать товар',
      hint: 'заводить позиции и машины, отмечать приход поставки, ставить машину в разбор и на место' },
    { key: 'supply.expected', title: 'Заводить товар, который ещё в пути',
      hint: 'позиции ожидаемой поставки и дата её прихода' }] },
  { title: 'Компания', permissions: [
    { key: 'members.accounts', title: 'Заводить сотрудников, менять им пароль, выключать и включать',
      hint: 'только тех, у кого нет прав сверх ваших' }] },
];

const FEEDS = [
  {
    id: 1, marketplace: 'DROM', title: 'Дром · низкая цена размещения',
    status: 'ACTIVE', hasCredentials: true, plaintextSecret: false, hasFeed: true,
    feedFileName: 'drom-parts.xml', productLine: 'PART',
    settings: { pricePercent: -20, priceRounding: 100, photoLimit: 10 },
    // Самая длинная из строк итога отправки: красная, с номером и действием.
    packetId: '12345678901234567890123456789012',
    lastError: 'ERROR_REASON_PACKET_NOT_FOUND',
    deliveryStatus: { state: 'REFUSED', at: '2026-10-12T07:05:00Z', code: 'PACKET_NOT_FOUND' },
    lastDownloadAt: '2026-09-05T20:01:00Z', deletedAt: null,
    priceFrom: null, priceTo: null, conditions: [], warehouseIds: [],
    kindIds: [], kindsExcluded: false, brandIds: [], brandsExcluded: false,
    filterColumns: {}, filterWords: {},
  },
];

const DAY_MS = 86_400_000;

/**
 * Срок резерва — от «сейчас», а не числом календаря.
 *
 * <p><b>Чем это было.</b> Здесь стояло `'2026-09-12T20:59:59Z'`, и с 13 сентября
 * 2026 **все** сделки фикстуры — и строка списка, и семьдесят две карточки
 * доски — приезжали просроченными. Замер от этого не покраснел ни разу:
 * он спрашивает «шире ли экрана», а «срок истёк» короче, чем «до 12 сентября».
 * То есть сторож ширины продолжал зеленеть, перестав мерить то, ради чего
 * в фикстуру и положили отложенную сделку, — и сообщить об этом было нечем.
 * Ровно та же мина, что уронила `main` 18 сентября в `dealCardStage.test.tsx`,
 * только здесь она не падает, а тихо обессмысливает проверку.
 */
const RESERVED_UNTIL = new Date(Date.now() + 5 * DAY_MS).toISOString();

/**
 * Сделки для раздела «Сделки»: шесть колонок, и ширину им задаёт содержимое —
 * имя клиента, имя ответственного и сумма. На пустой выдаче таблицы нет вовсе,
 * и замер зеленел бы на любой вёрстке.
 */
const DEALS = {
  total: 74,
  items: [
    {
      id: 8, number: 8, createdAt: '2026-09-05T20:01:00Z',
      customerId: 3, customerName: 'Автосервис на Русской',
      totalAmount: '34500.00', paidAmount: '12000.00',
      status: 'RESERVED', reservedUntil: RESERVED_UNTIL,
      managerId: 7, managerName: 'Владимир Петров', foundBy: [],
    },
    // Заказ с площадки: клиента у него нет, ответственного — тоже, пока
    // его не приняли. Строка обязана меряться и в таком виде.
    {
      id: 9, number: 9, createdAt: '2026-09-06T08:12:00Z',
      customerId: null, customerName: null,
      totalAmount: '4500.00', paidAmount: '4500.00',
      status: 'ISSUED', reservedUntil: null,
      managerId: null, managerName: null, foundBy: [],
    },
  ],
};

/** Справочники приёмки — те же, что экран забирает одним запросом. */
/**
 * Поступления (задача 0360): длинные поставка, склад и комментарий — то,
 * чем таблица растягивается у клиента.
 */
const INCOMES = {
  rows: [{
    id: 1, number: 4127, status: 'DONE', deleted: false,
    createdAt: new Date().toISOString(), completedAt: new Date().toISOString(),
    supply: 'Контейнер №18 Мару Групп Владивосток',
    warehouse: 'Основной склад на Ткацкой, бокс 3 (второй этаж)',
    amount: 1284500, note: 'Двигатели и КПП с Toyota Land Cruiser Prado', lines: 37,
  }, {
    id: 2, number: 4128, status: 'DRAFT', deleted: false,
    createdAt: new Date().toISOString(), completedAt: null,
    supply: null, warehouse: 'Дальний', amount: 0, note: null, lines: 0,
  }],
  counts: { drafts: 1, done: 1, cancelled: 0, all: 2 },
  more: false,
};

const REFERENCE = {
  // Свежесть считается от «сейчас»: с зашитым числом панель справочников
  // показывала бы «устарели» вместо «свежие» — другая подпись и другая ширина.
  loadedAt: new Date().toISOString(),
  warehouses: [
    {
      id: 1, name: 'Основной склад на Ткацкой, бокс 3 (второй этаж)',
      cells: [{ id: 7, code: 'A-01-1', zone: null }],
    },
    { id: 2, name: '54 YARD', cells: [] },
  ],
  supplies: SUPPLIES,
  donors: DONORS,
  partNames: [{ id: 1, name: 'Фара передняя левая', matched: true, usageCount: 128 }],
};

/** Справочник машин: марки нужны отбору выгрузки, иначе её карточка падает. */
const VEHICLES = {
  brands: [{ id: 1, name: 'Toyota', nameRu: 'Тойота' }],
  models: [],
  generations: [],
};

/** Отчёты приходят собранными: экран читает поля итогов напрямую. */
const REPORT = {
  month: '2026-08',
  rows: [],
  totals: {
    advances: 0, debts: 0, withAdvance: 0, withDebt: 0, problems: [],
    donors: 0, totalCost: 0, revenue: 0, stockValue: 0,
  },
  parts: { qty: 0, amount: 0 },
  wheels: { qty: 0, amount: 0 },
  deals: { count: 0, amount: 0, prepaid: 0 },
};

/**
 * Платежи по источникам: пустой ответ не мерил бы ничего — ширину таблице
 * задаёт самая длинная клетка. Названия здесь такие, какие владелец пишет
 * себе сам («Интернет-эквайринг Авито доставка»), плюс строка без источника:
 * такие платежи есть у каждого, кто переехал до задачи 0024.
 */
const PAYMENTS = {
  month: '2026-08',
  rows: [
    {
      sourceId: 1, sourceName: 'Карта Сбербанк 4276', sourceType: 'BANK_ACCOUNT',
      archived: false, payments: 34, incoming: 402000, outgoing: 0, total: 402000,
    },
    {
      sourceId: 2, sourceName: 'Интернет-эквайринг Авито доставка', sourceType: 'ACQUIRING',
      archived: false, payments: 112, incoming: 315400, outgoing: 12500, total: 302900,
    },
    {
      sourceId: null, sourceName: null, sourceType: null,
      archived: false, payments: 7, incoming: 9600, outgoing: 0, total: 9600,
    },
  ],
  totals: { payments: 153, incoming: 727000, outgoing: 12500, total: 714500 },
};

/**
 * Реестр платежей: семь колонок, и ширину им задаёт содержимое — имя клиента,
 * название способа оплаты и комментарий. Имена здесь такие, какие пишет себе
 * владелец («Интернет-эквайринг Авито доставка»), плюс строка без клиента,
 * без сделки и без источника: так выглядит возврат по заказу площадки
 * и платёж, приехавший переездом до задачи 0024.
 */
const PAYMENT_REGISTRY = {
  total: 128,
  income: 402000,
  expense: 12500,
  net: 389500,
  items: [
    {
      id: 12, paidAt: '2026-09-05T20:01:00Z', direction: 'IN', amount: 34500,
      comment: null, dealId: 8, dealNumber: 8,
      customerId: 3, customerName: 'Автосервис на Русской',
      sourceId: 2, sourceName: 'Интернет-эквайринг Авито доставка',
    },
    {
      id: 11, paidAt: '2026-09-05T18:40:00Z', direction: 'OUT', amount: 4500,
      comment: 'Отмена сделки 9: оплата возвращена',
      dealId: null, dealNumber: null,
      customerId: null, customerName: null,
      sourceId: null, sourceName: null,
    },
  ],
};

/**
 * Пустой ответ на всё остальное: сторож меряет раздел, а не его содержимое.
 * Списки приходят массивом, страницы и отчёты — объектом, и подсунуть одно
 * вместо другого значит проверить не тот путь.
 */
const EMPTY: Record<string, unknown> = { total: 0, rows: [], warehouses: [], items: [] };

/** Путь → ответ. Первое совпадение по вхождению, поэтому порядок значим. */
/**
 * Журнал действий: длинные строки клиента, а не удобные для теста.
 *
 * <p>Ширину этой таблицы задаёт самое длинное название детали и самое
 * длинное имя сотрудника, а на прогонных «Фара» и «Иванов» экран
 * укладывается в телефон при любой вёрстке — ровно так «Колёса» и уезжали
 * вбок у клиента, оставаясь зелёными на стенде (задача 0041).
 */
const JOURNAL = {
  total: 3,
  capped: false,
  more: true,
  filterable: ['author', 'field'],
  items: [
    {
      id: 3, at: '2026-09-08T17:42:00Z',
      author: 'Владимир Петров', authorRole: 'MANAGER',
      kind: 'Товар',
      subject: 'Фара передняя левая Toyota Land Cruiser Prado 150 рестайлинг',
      subjectCode: 'A7K3M2', subjectNumber: 347, context: null, action: null,
      changes: [
        { table: 'part', column: 'price', label: 'Цена', before: '5000', after: '4500' },
        {
          table: 'part', column: 'storage_cell_id', label: 'Ячейка',
          before: 'Основной склад на Ткацкой, бокс 3 (второй этаж) — А-12',
          after: 'Основной склад на Ткацкой, бокс 3 (второй этаж) — Б-04',
        },
      ],
    },
    {
      id: 2, at: '2026-09-08T16:10:00Z',
      author: null, authorRole: null,
      kind: 'Сделка', subject: 'Мару Групп Владивосток', subjectCode: '№1274',
      subjectNumber: null, context: null, action: null,
      changes: [
        { table: 'deal', column: 'status', label: 'Состояние', before: 'RESERVED', after: 'CANCELLED' },
      ],
    },
    {
      id: 1, at: '2026-09-08T09:05:00Z',
      author: 'Екатерина Александрова', authorRole: 'STOREKEEPER',
      kind: 'Платёж', subject: null, subjectCode: 'запись №88',
      subjectNumber: null, context: 'Сделка №1274', action: 'Платёж записан', changes: [],
    },
  ],
};

/**
 * Выдача продавцу — с отбором, который экран рисует после поиска.
 *
 * <p>Ширину списков отбора задаёт содержимое: на «Toyota» и «Camry» ряд
 * помещается в телефон при любой вёрстке, а марка с моделью у клиента
 * бывают и такими. Та же причина, по которой в фикстуре складов стоит
 * «Основной склад на Ткацкой, бокс 3 (второй этаж)».
 */
const STOCK = {
  total: 181,
  facets: {
    vehicles: [
      { brand: 'Mercedes-Benz', model: 'Sprinter Classic 411 CDI' },
      { brand: 'Toyota', model: 'Land Cruiser Prado' },
    ],
    grades: ['б/у', 'восстановленная'],
  },
  rows: [
    {
      partId: 1, publicCode: 'A7K3M2',
      title: 'Фара передняя левая Toyota Land Cruiser Prado 150 рестайлинг',
      price: '12500', status: 'IN_STOCK', warehouseId: 1,
      warehouseName: 'Основной склад на Ткацкой, бокс 3 (второй этаж)',
      cellCode: 'A-01-1', qty: '1', qtyReserved: '0', qtyAvailable: '1',
    },
  ],
};

/**
 * Журнал сессий: вкладка «Входы» того же экрана (вторая половина задачи 0043).
 *
 * <p>Строки длинные по той же причине, что и в журнале изменений: ширину
 * задают имя сотрудника, разобранное устройство и причина отзыва — «Завершена:
 * сотрудник выключен» вместе с «работал 3 ч 12 мин» это самая длинная клетка
 * таблицы. На «Иванов · Chrome · Вышел» экран укладывается при любой вёрстке.
 */
const SESSIONS = {
  total: 3,
  more: true,
  items: [
    {
      id: 3, who: 'Владимир Петров-Заречный', unknown: false, role: 'MANAGER',
      at: '2026-09-09T09:14:00Z', lastSeenAt: '2026-09-09T12:26:00Z',
      endedAt: '2026-09-09T12:30:00Z', endReason: 'REVOKED',
      endDetail: 'сотрудник выключен',
      success: true, failureReason: null,
      device: 'Яндекс.Браузер · Windows',
      userAgent: 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36'
        + ' (KHTML, like Gecko) Chrome/127.0.0.0 YaBrowser/24.7.0.0 Safari/537.36',
      ip: '203.0.113.148',
    },
    {
      id: 2, who: 'Севастьянова Александра', unknown: false, role: 'STOREKEEPER',
      at: '2026-09-09T05:02:00Z', lastSeenAt: '2026-09-09T08:41:00Z',
      endedAt: null, endReason: null, endDetail: null,
      success: true, failureReason: null,
      device: 'Chrome · Android',
      userAgent: 'Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36',
      ip: '198.51.100.7',
    },
    {
      id: 1, who: 'administrator', unknown: true, role: null,
      at: '2026-09-08T22:47:00Z', lastSeenAt: null,
      endedAt: null, endReason: null, endDetail: null,
      success: false, failureReason: 'BAD_CREDENTIALS',
      device: null, userAgent: 'curl/8.4.0', ip: '203.0.113.9',
    },
  ],
};

/**
 * Доска сделок по состояниям: пять колонок и полсотни карточек в самой
 * длинной — ровно то, что у живого клиента и лежит в «Истек срок».
 * Ширину задаёт содержимое, поэтому имена и суммы здесь настоящей длины.
 */
const BOARD = {
  columns: [
    boardColumn('NEW', 'Новая сделка', 2),
    boardColumn('EXPIRED', 'Истек срок', 58),
    boardColumn('AWAITING_PAYMENT', 'Ждет оплаты', 4),
    boardColumn('PARTLY_PAID', 'Частично оплачен', 7),
    boardColumn('READY', 'Готов к выдаче', 1),
  ],
  warehouses: WAREHOUSES.map((w) => ({ id: w.id, name: w.name })),
  sources: [{ id: 1, name: 'Дром' }, { id: 2, name: 'Сайт' }],
  managers: [{ id: 7, name: 'Владимир Петров' }],
};

function boardColumn(key: string, title: string, size: number) {
  return {
    key,
    title,
    count: size,
    cards: Array.from({ length: size }, (_, i) => ({
      // Стадию карточке даёт колонка — как и на сервере, где обе приходят
      // одной строкой. Ею подписана карточка, значит ею задана и её ширина.
      stage: key,
      id: i + 1,
      number: 70_026 + i,
      createdAt: '2026-09-04T20:01:00Z',
      customerName: 'Мару Групп Владивосток',
      totalAmount: '94050.00',
      paidAmount: '45000.00',
      status: 'RESERVED',
      reservedUntil: RESERVED_UNTIL,
    })),
  };
}

/**
 * Проданные позиции: тринадцать колонок, и ширину им задаёт содержимое.
 *
 * <p>Наименование, склад и имя продавца стоят такими, какими бывают
 * у клиента: на «Фаре» и «Иванове» таблица помещается в телефон при любой
 * вёрстке. Вторая строка — продажа без себестоимости и без машины: склад,
 * приехавший из чужой таблицы, приходит без закупок целиком, и строка
 * с прочерками должна мериться тоже.
 */
const SOLD_ITEMS = {
  rows: [
    {
      itemId: 501, soldAt: '2026-09-05T18:40:00Z', dealId: 9, dealNumber: 1274,
      partId: 1, number: 347, publicCode: 'A7K3M2',
      title: 'Фара передняя левая Toyota Land Cruiser Prado 150 рестайлинг',
      condition: 'б/у', price: 12500, listPrice: 14000, quantity: 1,
      costPrice: 7000, profit: 5500,
      warehouse: 'Основной склад на Ткацкой, бокс 3 (второй этаж)',
      manager: 'Екатерина Александрова',
      supplyNumber: 'К-18', donorCode: '261',
    },
    {
      itemId: 502, soldAt: '2026-09-04T11:05:00Z', dealId: 8, dealNumber: 1270,
      partId: 2, number: 348, publicCode: 'B4C9Q1', title: 'Бампер передний',
      condition: 'б/у', price: 4500, listPrice: 4500, quantity: 2,
      costPrice: null, profit: null,
      warehouse: 'Дальний', manager: null, supplyNumber: null, donorCode: null,
    },
  ],
  totals: {
    items: 82549, quantity: 91204, revenue: 307847216,
    cost: 190400000, profit: 117447216, withoutCost: 1204,
  },
  nextAfter: '2026-09-04T11:05:00Z|502',
  managers: [{ id: 1, name: 'Екатерина Александрова' }],
};

/**
 * Сопоставленные написания (задача 0167): ширину строке задают написание
 * клиента, название эталона и образец заголовка — то есть самое длинное,
 * что в ней бывает. Вторая строка без образца: у написания, под которым
 * карточек нет, его неоткуда взять, и мериться должна и такая.
 */
const MATCHED_NAMES = {
  total: 2,
  items: [
    {
      partName: {
        id: 49, name: 'трос замка зажигания', matchStatus: 'MANUAL',
        partKindId: 118, categoryId: 4, usageCount: 379,
        sampleTitle: 'Трос замка Mitsubishi Outlander (б/у) 2440A005',
        createdAt: '2026-09-01T10:00:00Z',
      },
      kindName: 'Трос замка зажигания',
    },
    {
      partName: {
        id: 50, name: 'знак аварийной остановки', matchStatus: 'AUTO',
        partKindId: 120, categoryId: 4, usageCount: 0,
        sampleTitle: null,
        createdAt: '2026-09-01T10:00:00Z',
      },
      kindName: 'Набор инструментов',
    },
  ],
};

const RESPONSES: Array<[string, unknown]> = [
  ['/api/parts/stock', STOCK],
  ['/api/intake/reference', REFERENCE],
  ['/api/intake/donors', DONORS],
  ['/api/catalog/vehicles', VEHICLES],
  ['/api/import/bazon/photos', { total: 0, pending: 0, broken: 0 }],
  ['/api/organization/audit/values', ['Товар', 'Сделка', 'Позиция сделки',
    'Платёж', 'Затрата по машине']],
  ['/api/organization/audit', JOURNAL],
  ['/api/deals/board', BOARD],
  // Порядок важен: путь значений отбора длиннее и обязан стоять раньше,
  // иначе `/api/organization/sessions` перехватил бы и его — и список
  // значений приехал бы страницей вместо массива.
  ['/api/organization/sessions/values', ['Владимир Петров-Заречный',
    'Севастьянова Александра', 'administrator']],
  ['/api/organization/sessions', SESSIONS],
  ['/api/organization/warehouses', WAREHOUSES],
  ['/api/organization/branches', []],
  ['/api/reports/supplies', { rows: SUPPLIES }],
  ['/api/reports/payments', PAYMENTS],
  ['/api/reports/sold-items', SOLD_ITEMS],
  ['/api/reports/', REPORT],
  ['/api/members', MEMBERS],
  ['/api/access/roles', ACCESS_ROLES],
  ['/api/access/members', ACCESS_MEMBERS],
  ['/api/access/catalog', ACCESS_CATALOG],
  ['/api/marketplace-accounts', FEEDS],
  ['/api/deals/registry', DEALS],
  ['/api/deals/sources', []],
  ['/api/deals/services', []],
  ['/api/deals/orders', []],
  ['/api/payment-sources', []],
  ['/api/company/settings', { reservationDays: 3 }],
  ['/api/payments', PAYMENT_REGISTRY],
  ['/api/part-names/matched', MATCHED_NAMES],
  ['/api/part-names/kinds', []],
  ['/api/stock/moves', []],
  ['/api/intake/incomes', INCOMES],
];

describe('на телефоне ни один раздел не уезжает вбок', () => {
  beforeAll(async () => {
    await openBrowser();
  }, 60_000);

  afterAll(async () => {
    await closeBrowser();
  });

  beforeEach(() => {
    vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL) => {
      const url = String(input);
      const body = RESPONSES.find(([path]) => url.includes(path))?.[1] ?? EMPTY;
      return new Response(JSON.stringify(body), {
        status: 200,
        headers: { 'Content-Type': 'application/json' },
      });
    }));
  });

  afterEach(() => {
    cleanup();
    vi.unstubAllGlobals();
  });

  /**
   * Раздел рельса → то, что оболочка на нём показывает владельцу.
   *
   * <p>`Record<Tab, …>` здесь не украшение: новый раздел в рельсе валит
   * `tsc`, пока его не внесли сюда, — то есть завести экран мимо этой
   * проверки нельзя молча.
   */
  const RENDERERS: Record<Tab, () => JSX.Element> = {
    intake: () => <IntakeScreen reference={reference()} onSend={() => {}} />,
    donor: () => <DonorScreen reference={reference()} online onChanged={() => {}} />,
    incomes: () => <IncomesScreen reference={reference()} onSupplyAdded={() => {}} seesMoney />,
    sales: () => (
      <SellerScreen canSell rights={rightsAs('OWNER')} company="t_1" memberId={7} openDealId={null} />
    ),
    deals: () => <DealsScreen onOpenDeal={() => {}} />,
    orders: () => <OrdersScreen canSell />,
    returns: () => <ReturnsScreen onOpenDeal={() => {}} />,
    payments: () => <PaymentsScreen onOpenDeal={() => {}} />,
    customers: () => (
      <CustomersScreen rights={rightsAs('OWNER')} company="t_1" memberId={7} onOpenDeal={() => {}} />
    ),
    catalog: () => <CatalogScreen rights={rightsAs('OWNER')} />,
    wheels: () => <WheelsScreen canIntake rights={rightsAs('OWNER')} />,
    // Владелец видит на этой вкладке оба блока сразу — журнал пересчётов
    // со сведением расхождений и обход полок сканером.
    inventory: () => (
      <>
        <InventoryReconcile reference={reference()} canReconcile={rightsAs('OWNER').has('inventory.reconcile')} />
        <InventoryScreen reference={reference()} onCount={() => {}} />
      </>
    ),
    moves: () => <StockMovesScreen rights={rightsAs('OWNER')} />,
    journal: () => <AuditJournalScreen />,
    outbox: () => (
      <OutboxScreen
        records={[{
          id: 1, kind: 'receipt', title: 'Партия из 3 позиций', state: 'failed',
          lastError: 'Сервер не отвечает', attempts: 3,
        } as never]}
        needsSignIn={false}
        onRetry={() => {}}
        onDrop={() => {}}
      />
    ),
    import: () => <ImportScreen reference={reference()} canImport />,
    names: () => <UnmatchedScreen canManage onTotalChanged={() => {}} />,
    reports: () => <ReportsScreen canRead />,
    feeds: () => <FeedsScreen rights={rightsAs('OWNER')} />,
    delivery: () => <DeliveryScreen canManage onTotalChanged={() => {}} />,
    labels: () => <LabelsScreen canPrint />,
    members: () => <MembersScreen />,
    organization: () => <OrganizationScreen />,
    settings: () => <SettingsScreen />,
    reference: () => <ReferencePanel />,
  };

  /**
   * Что проверка на самом деле померила. Без этого она молча зеленеет,
   * стоит обходу разделов исчезнуть, — ровно так зеленела проверка доски,
   * не нашедшая ни одного файла.
   */
  const measured = new Set<string>();

  it.each(TABS.map((spec) => [spec.section, spec.id] as const))(
    'раздел «%s» помещается в экран 390',
    async (section, id) => {
      measured.add(id);
      const { container } = render(RENDERERS[id]());
      await waitFor(() => expect(container.textContent).not.toBe(''));

      const { scrollWidth, clientWidth } = await measurePage(await settled(container));
      const known = KNOWN_WIDE[id];

      // Раздел на границе: числа разные на разных машинах, и любое строгое
      // утверждение о нём было бы неправдой на одной из них.
      if (BORDERLINE[id] !== undefined) return;

      if (known !== undefined) {
        expect(
          scrollWidth,
          `${section}: раздел числится уезжающим вбок (${known}), а он `
          + `помещается (scrollWidth ${scrollWidth} при clientWidth ${clientWidth}). `
          + 'Починили — уберите строку из KNOWN_WIDE.',
        ).toBeGreaterThan(clientWidth);
        return;
      }

      expect(
        scrollWidth,
        `${section}: страница уезжает вбок на ${scrollWidth - clientWidth} пикселей `
        + `(scrollWidth ${scrollWidth} при clientWidth ${clientWidth}, экран ${PHONE_WIDTH})`,
      ).toBe(clientWidth);
    },
    30_000,
  );

  /**
   * Обратная сторона той же правки: поле переносится, а не сжимается.
   *
   * <p><b>Почему одной проверки ширины страницы мало.</b> Уезд вбок лечится
   * двумя способами, и один из них хуже болезни: разрешить полю сжиматься
   * (`min-width: 0`) и не оставить признака переноса. Страница тогда
   * помещается в телефон идеально — а поля формы колеса садятся в один ряд
   * по 84 пикселя, и приёмщик не видит, что вводит. Сторож выше такую
   * «починку» пропустит: он меряет страницу, а не поле.
   *
   * <p>Поэтому здесь меряется само поле. Порог — 250 пикселей при экране 390:
   * это заметно больше сжатых 84 (основа 0) и 152 (основа 8rem), которые
   * давали пробные варианты правки, и заметно меньше 280, которые поле
   * занимает, когда ряд перенесён. Флажки исключены: подпись у них короткая,
   * и ширина им не нужна — по той же причине, по какой они исключены
   * из правила в `app.css`.
   *
   * <p>Число полей проверяется отдельно: пустая выборка прошла бы любое
   * утверждение о ширине, а форма, переставшая рисоваться, — ровно та
   * поломка, которую тест обязан замечать.
   */
  it('поля формы колеса переносятся, а не сжимаются', async () => {
    const { container } = render(<WheelsScreen canIntake rights={rightsAs('OWNER')} />);
    await waitFor(() => expect(container.textContent).not.toBe(''));

    const widths = await measureWidths(
      await settled(container),
      '.card .filter-row .field:not(.field--check)',
    );

    expect(
      widths.length,
      'Формы колеса на экране нет вовсе — мерить нечего, и проверка ниже '
      + 'прошла бы сама собой.',
    ).toBeGreaterThanOrEqual(12);

    const squeezed = widths.filter((width) => width < 250);
    expect(
      squeezed,
      `Поля формы колеса сжаты, а не перенесены: ${squeezed.length} из `
      + `${widths.length} уже 250 пикселей при экране ${PHONE_WIDTH}. `
      + 'В такое поле не видно, что вводишь.',
    ).toEqual([]);
  }, 30_000);

  /**
   * Отбор продавца — состояние, в котором раздел «Продажа» открывается
   * не сразу, и потому мимо обхода выше он проходит целиком.
   *
   * <p>Перебор меряет раздел в том виде, в каком тот открывается: у продавца
   * это одно поле и кнопка «Найти», а десять списков отбора появляются
   * только после поиска — то есть ровно тогда, когда продавец с телефона
   * и работает. Ряд из десяти полей — это как раз тот случай, на котором
   * уже уезжали вбок форма колеса (0041) и рамка отбора выгрузок (0031).
   *
   * <p>Мерится и то и другое: страница не шире экрана **и** поле не уже
   * читаемого. Одной проверки ширины мало — уезд лечится и сжатием поля
   * до 84 пикселей, в которое не видно, что вводишь.
   */
  it('отбор продавца переносится, а не уводит страницу вбок', async () => {
    const { container } = render(
      <SellerScreen canSell rights={rightsAs('OWNER')} company="t_1" memberId={7} openDealId={null} />,
    );
    await waitFor(() => expect(container.textContent).not.toBe(''));

    const input = container.querySelector('input') as HTMLInputElement;
    fireEvent.change(input, { target: { value: 'фара' } });
    fireEvent.click([...container.querySelectorAll('button')]
      .find((b) => b.textContent === 'Найти') as HTMLButtonElement);
    await waitFor(() => expect(container.querySelectorAll('.filter-row .field').length)
      .toBeGreaterThan(0));

    const html = await settled(container);
    const { scrollWidth, clientWidth } = await measurePage(html);
    expect(
      scrollWidth,
      `Отбор продавца уводит страницу вбок на ${scrollWidth - clientWidth} пикселей `
      + `(scrollWidth ${scrollWidth} при clientWidth ${clientWidth}, экран ${PHONE_WIDTH})`,
    ).toBe(clientWidth);

    const widths = await measureWidths(html, '.filter-row .field');
    expect(
      widths.length,
      'Отбора на экране нет вовсе — мерить нечего, и проверка ниже прошла бы '
      + 'сама собой.',
    ).toBeGreaterThanOrEqual(10);
    const squeezed = widths.filter((width) => width < 250);
    expect(
      squeezed,
      `Поля отбора сжаты, а не перенесены: ${squeezed.length} из ${widths.length} `
      + `уже 250 пикселей при экране ${PHONE_WIDTH}.`,
    ).toEqual([]);
  }, 30_000);

  it('меряет все разделы, а не те, до которых дошли руки', () => {
    const missed = Object.keys(RENDERERS).filter((id) => !measured.has(id));
    expect(
      missed,
      `Эти разделы не измерены ни разу: ${missed.join(', ')}. Проверка, `
      + 'не нашедшая экранов, зеленеет на чём угодно.',
    ).toEqual([]);
  });

  /**
   * Вкладка «Входы» меряется отдельно, потому что перебор до неё не доходит.
   *
   * <p>Сторож открывает раздел в том виде, в каком тот открывается, а «Журнал
   * действий» открывается на «Изменениях»: журнал сессий — вторая вкладка того
   * же экрана, и ни один прогон её не видел бы. Таблица там своя, из пяти
   * колонок, и самая длинная клетка — «Завершена: сотрудник выключен» вместе
   * с длительностью работы.
   *
   * <p>Задача 0043 называет это прямо: экран табличный и длинный, значит
   * `.table-scroll`, обёртка и проверка сторожем — иначе он войдёт в список
   * экранов, уводящих страницу вбок.
   */
  it('вкладка «Входы» журнала не уводит страницу вбок', async () => {
    const { container } = render(<AuditJournalScreen />);
    await waitFor(() => expect(container.textContent).not.toBe(''));

    fireEvent.click([...container.querySelectorAll('button')]
      .find((b) => b.textContent === 'Входы') as HTMLButtonElement);
    await waitFor(() => expect(container.textContent)
      .toContain('Владимир Петров-Заречный'));

    const html = await settled(container);
    const { scrollWidth, clientWidth } = await measurePage(html);
    expect(
      scrollWidth,
      `Журнал сессий уводит страницу вбок на ${scrollWidth - clientWidth} пикселей `
      + `(scrollWidth ${scrollWidth} при clientWidth ${clientWidth}, экран ${PHONE_WIDTH})`,
    ).toBe(clientWidth);
  }, 30_000);

  it('меряет все разделы, а не те, до которых дошли руки', () => {
    const missed = Object.keys(RENDERERS).filter((id) => !measured.has(id));
    expect(
      missed,
      `Эти разделы не измерены ни разу: ${missed.join(', ')}. Проверка, `
      + 'не нашедшая экранов, зеленеет на чём угодно.',
    ).toEqual([]);
  });

  it('длинные названия складов не расширяют форму и очередь перемещения', async () => {
    const name = 'Основной склад на Ткацкой, второй этаж, дальний бокс выдачи товаров';
    vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL) => {
      const url = String(input);
      if (url === '/api/features') return Response.json({ stagedMoves: true });
      if (url.includes('warehouses')) return Response.json([{ id: 1, name }]);
      if (url.endsWith('/queue')) return Response.json([{ id: 1, fromWarehouse: name,
        toWarehouse: 'Дальний', number: 350, title: 'Дверь', qty: 1, dealNumber: 12 }]);
      return Response.json([]);
    }));
    const view = render(<FeatureAvailability><StockMovesScreen rights={rightsAs('OWNER')} /></FeatureAvailability>);
    await view.findByText(name);
    async function check() {
      const html = await settled(view.container);
      for (const width of [360, 390]) {
        const { scrollWidth, clientWidth } = await measurePage(html, width);
        expect(scrollWidth).toBe(clientWidth);
      }
    }
    await check();
    fireEvent.click(await view.findByText('Новое перемещение'));
    await waitFor(() => expect(view.container.querySelectorAll('option[value="1"]')).toHaveLength(2));
    fireEvent.click(await view.findByText('+ Добавить'));
    await view.findByText('Добавить товары');
    await check();
  }, 30_000);

  /**
   * Доска сделок — второе состояние раздела «Сделки», и обход до него
   * не дотягивается: раздел открывается списком, а «По статусам»
   * переключают руками.
   *
   * <p>Пять колонок в телефон не помещаются никак — это не поломка, а форма
   * доски: прокручиваться обязана она сама, а не страница вместе с рельсом
   * и шапкой. Меряется поэтому и то и другое: страница не шире экрана
   * **и** колонка не сжата. Одной проверки ширины мало — уезд лечится
   * и сжатием колонок до полосок, в которых номер сделки и сумма
   * превращаются в многоточия.
   */
  it('доска сделок прокручивается сама, а не уводит страницу вбок', async () => {
    const { container } = render(<DealsScreen onOpenDeal={() => {}} />);
    fireEvent.click([...container.querySelectorAll('button')]
      .find((b) => b.textContent === 'По статусам') as HTMLButtonElement);
    await waitFor(() => expect(container.querySelectorAll('.deal-board__column').length)
      .toBe(5));

    const html = await settled(container);
    const { scrollWidth, clientWidth } = await measurePage(html);
    expect(
      scrollWidth,
      `Доска уводит страницу вбок на ${scrollWidth - clientWidth} пикселей `
      + `(scrollWidth ${scrollWidth} при clientWidth ${clientWidth}, экран ${PHONE_WIDTH})`,
    ).toBe(clientWidth);

    const widths = await measureWidths(html, '.deal-board__column');
    expect(
      widths.length,
      'Колонок на доске нет вовсе — мерить нечего, и проверка ниже прошла бы '
      + 'сама собой.',
    ).toBe(5);
    const squeezed = widths.filter((width) => width < 200);
    expect(
      squeezed,
      `Колонки сжаты, а не прокручиваются: ${squeezed.length} из ${widths.length} `
      + `уже 200 пикселей при экране ${PHONE_WIDTH}. В такой колонке номер `
      + 'сделки и сумма — две строки многоточий.',
    ).toEqual([]);
  }, 30_000);

  /**
   * Раздел «Срок резервирования» меряется отдельно — по той же причине, что
   * вкладка «Входы»: обход открывает «Настройки» на источниках платежей,
   * и третий пункт подменю (задача 0049) ни один прогон не увидел бы.
   *
   * <p>Сам пункт при этом уже ломал страницу: третья кнопка не поместилась
   * в ряд подменю на телефоне и увела вбок всё вместе с рельсом — 409 при
   * 390. Лечится переносом (`flex-wrap` у `.settings-nav`), а не сжатием:
   * по обрезанному названию не понять, куда нажимаешь.
   */
  it('раздел «Срок резервирования» не уводит страницу вбок', async () => {
    const { container } = render(<SettingsScreen />);
    fireEvent.click([...container.querySelectorAll('button')]
      .find((b) => b.textContent === 'Срок резервирования') as HTMLButtonElement);
    await waitFor(() => expect(container.textContent).toContain('3 дня'));

    const html = await settled(container);
    const { scrollWidth, clientWidth } = await measurePage(html);
    expect(
      scrollWidth,
      `Срок резервирования уводит страницу вбок на ${scrollWidth - clientWidth} пикселей `
      + `(scrollWidth ${scrollWidth} при clientWidth ${clientWidth}, экран ${PHONE_WIDTH})`,
    ).toBe(clientWidth);
  }, 30_000);

  it('меряет все разделы, а не те, до которых дошли руки', () => {
    const missed = Object.keys(RENDERERS).filter((id) => !measured.has(id));
    expect(
      missed,
      `Эти разделы не измерены ни разу: ${missed.join(', ')}. Проверка, `
      + 'не нашедшая экранов, зеленеет на чём угодно.',
    ).toEqual([]);
  });
});

/**
 * Справочники как свойство экрана — те же, что приезжают запросом: два
 * набора разошлись бы, и половина экранов мерилась бы на пустых списках.
 */
function reference(): never {
  return REFERENCE as never;
}

/**
 * Разметка экрана, когда он **догрузился**.
 *
 * <p>Экран рисуется в два-три шага: сперва «Загружаем…», потом кэш, потом
 * ответ сервера. Первый шаг помещается в телефон всегда — там одна строка
 * текста, — и померенный на нём раздел зелен при любой вёрстке. Хуже того,
 * какой именно шаг успеет отрисоваться, зависит от машины: сторож зеленел бы
 * то так, то этак. Поэтому ждём, пока разметка перестанет меняться, и меряем
 * её. Ожидание — по состоянию, а не по часам: это та же ловушка, на которой
 * краснела `main` из-за `DromFeedStreamTest`.
 */
async function settled(container: HTMLElement): Promise<string> {
  let previous = '';
  for (let step = 0; step < 40; step += 1) {
    await act(async () => {
      await new Promise((resolve) => { setTimeout(resolve, 10); });
    });
    const html = container.innerHTML;
    if (html !== '' && html === previous) return html;
    previous = html;
  }
  return container.innerHTML;
}
