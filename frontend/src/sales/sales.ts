import { request } from '../api/client';

/**
 * Продажи: работа продавца за столом.
 *
 * <p><b>Ни очереди, ни кэша — и это главное отличие от приёмки.</b> Там всё
 * построено вокруг того, что связи нет: экран кладёт запись в IndexedDB
 * и считает работу сделанной. Здесь ровно наоборот.
 *
 * <p>Кэшировать остаток нельзя: закэшированный ответ склада — это деталь,
 * которой уже нет, у продавца на экране. Он пообещает её клиенту по телефону,
 * а она продана десять минут назад.
 *
 * <p>Ставить сделку в очередь нельзя: резерв обещает товар конкретному
 * клиенту, и обещание, лежащее в телефоне продавца, ничего не резервирует.
 * Двое продавцов офлайн продадут одну деталь дважды и узнают об этом, когда
 * оба клиента приедут. Нет связи — продавец должен это видеть, а не думать,
 * что сделка оформлена.
 */

/** Деталь на конкретном складе. Свободный остаток, а не статус карточки. */
export interface StockRow {
  partId: number;
  /**
   * Порядковый номер позиции — тот, которым её называют вслух. Продавец
   * и есть тот, кто произносит его в трубку: публичный код не диктуют.
   */
  number: number;
  publicCode: string | null;
  title: string;
  price: string | null;
  status: string;
  warehouseId: number;
  warehouseName: string;
  cellCode: string | null;
  qty: string;
  qtyReserved: string;
  /**
   * Свободно к продаже. У ожидаемой позиции (`expected`) это не складской
   * остаток, а сколько ещё можно отложить предзаказом: обещано по поставке
   * минус уже отложенное.
   */
  qtyAvailable: string;
  /**
   * Позиция ожидается по поставке, на складе её нет (задача 0170). Продаётся
   * предзаказом: резерва склада под неё не ставится, деталь придёт.
   */
  expected: boolean;
  /** Ожидаемая дата поставки; пусто — её не называли. */
  expectedOn: string | null;
  /**
   * Состояние кодом (`PartCondition`: «NEW», «USED»…); слово — `conditionTitle`.
   * Своим полем, а не пометкой в наименовании (задача 0314): пометка уходит
   * из наименования, а после смены состояния и сегодня врёт.
   */
  condition: string | null;
  /**
   * Основной номер производителя, как хранится («84140-12530»; задача 0327);
   * ставит `OemWord` за словом состояния. Пусто — основного нет: кросс-номер
   * сервер вместо него не отдаёт. Необязательное: ответ прежнего сервера его
   * не несёт.
   */
  primaryOem?: string | null;
}

export interface Customer {
  id: number;
  name: string | null;
  phone: string | null;
  email: string | null;
  customerType: string;
}

export interface DealItem {
  id: number;
  partId: number;
  /**
   * Порядковый номер позиции — тот, которым её называют вслух (задача 0168).
   * Пусто, если карточку удалили: строка сделки переживает запчасть.
   */
  number: number | null;
  /** Пусто, если карточку удалили: строка сделки переживает запчасть. */
  title: string | null;
  /**
   * Состояние кодом (`PartCondition`); слово — `conditionTitle` (задача 0318).
   * Необязательное: ответ прежнего сервера его не несёт.
   */
  condition?: string | null;
  /**
   * Основной номер производителя, как хранится (задача 0327); ставит `OemWord`.
   * Пусто — основного нет или карточку удалили. Необязательное: ответ прежнего
   * сервера его не несёт.
   */
  primaryOem?: string | null;
  returnableQuantity?: number | string | null;
  quantity: string;
  price: string;
  discount: string | null;
  warehouseId: number;
  status: string;
}

export interface Deal {
  id: number;
  number: number | null;
  customerId: number;
  /**
   * Имя контрагента. Пусто — клиента нет вовсе (заказ с площадки:
   * покупателя она не называет). У обычной продажи здесь либо имя
   * покупателя, либо «Частное лицо», и различить их можно только
   * по имени — номер не говорит об этом ничего.
   */
  customerName: string | null;
  managerId: number | null;
  /**
   * Имя ответственного. Пусто — сотрудника удалили, или заказ с площадки
   * ещё не принят и привязки нет вовсе. Читается на сервере одним запросом
   * на всю выдачу: `GET /api/members`, откуда его можно было бы взять
   * на клиенте, доступен только владельцу, а вкладку «Сделки» карточки
   * клиента видит и продавец.
   */
  managerName: string | null;
  /**
   * Стадия работы над сделкой — та же, по которой раскладывается доска:
   * `NEW`, `EXPIRED`, `AWAITING_PAYMENT`, `PARTLY_PAID`, `READY`. Считает
   * её сервер одним выражением на весь проект; экран подписывает сделку
   * по ней, а не по {@link Deal.status} (`dealStageStatus`).
   *
   * <p>Пусто у закрытой сделки — выданной, отменённой, возвращённой:
   * стадии у неё нет, и слово берётся из состояния документа.
   */
  stage: string | null;
  status: string;
  reservedUntil: string | null;
  totalAmount: string;
  paidAmount: string;
  debt: string;
  createdAt: string;
  issuedAt: string | null;
  /**
   * Склад выдачи сделки. Без выбора действуют склады самих позиций.
   */
  warehouseId: number | null;
  /** Площадка, если сделка пришла заказом: DROM или AVITO. Иначе пусто. */
  marketplace: string | null;
  /** Номер заказа у площадки — тот, который называет покупатель. */
  externalOrderNo: string | null;
  /** Срок ответа площадке. У Дрома пропущенный — возврат денег покупателю. */
  replyDeadline: string | null;
  orderAcceptedAt: string | null;
  deliveryNote: string | null;
  items: DealItem[];
  /** Доставка и упаковка: деньги сделки, а не примечание к ней. */
  services: DealServiceLine[];
  /**
   * В сделке есть предзаказ — деталь по ожидаемой поставке ещё не пришла
   * (задача 0170). Срок резерва у такой сделки не «истёк», а выдать её
   * нельзя, пока поставка не принята.
   */
  preorder: boolean;
  /** Все открытые позиции — предзаказ; у смешанной сделки срок обычной позиции истекает. */
  preorderOnly: boolean;
  /**
   * Оплата больше суммы открытой сделки: после снятия просроченного
   * предзаказа внесённое превысило новую сумму (задача 0260). Деньги сами не
   * двигаются — признак просит решения продавца. Нет в ответе — как `false`.
   */
  overpaid?: boolean;
  /** Ожидаемая дата поставки по предзаказам сделки; пусто — её не называли. */
  expectedOn: string | null;
  /**
   * Дата прихода, названная клиенту до сдвига. Вместе с {@link Deal.shiftTo}
   * — пометка «клиенту ещё не сказали»: гаснет, когда продавец нажал
   * «Клиенту сообщил» либо деталь пришла.
   */
  shiftFrom: string | null;
  shiftTo: string | null;
}

/** Услуга в сделке. Склад не двигает — у неё нет детали. */
export interface DealServiceLine {
  id: number;
  serviceId: number;
  /** Название услуги: без него строка — это номер, как было у запчастей. */
  name: string | null;
  quantity: string;
  price: string;
}

/** Строка справочника услуг. Цена — подсказка, а не тариф. */
export interface ServiceKind {
  id: number;
  name: string;
  price: string | null;
}

/** Строка справочника источников: откуда пришла продажа. */
export interface DealSource {
  id: number;
  name: string;
}

export function dealSources(): Promise<DealSource[]> {
  return request<DealSource[]>('/api/deals/sources');
}

/**
 * Источник платежа: способ приёма денег — «ККМ», «Карта Сбер», «В долг».
 *
 * <p>Отдельный тип от {@link DealSource}: тот про то, откуда пришла продажа,
 * этот про то, чем заплатили, и путать их нельзя — оба справочника правятся
 * на экране «Настройки» независимо.
 *
 * @param sourceType одно из пяти значений схемы (`CASH`, `BANK_ACCOUNT`,
 *                   `ACQUIRING`, `CREDIT`, `MARKETPLACE`) либо пусто —
 *                   «Не указан». Подпись для экрана — в {@link PAYMENT_SOURCE_TYPES}.
 */
export interface PaymentSourceEntry {
  id: number;
  name: string;
  sourceType: string | null;
  archived: boolean;
}

/**
 * Значение типа → подпись на экране, дословно из задачи 0024. Тот же
 * словарь и для колонки «Тип источника» в таблице, и для выпадающего
 * списка при заведении: разъехавшись, они дали бы значение, которое один
 * список показывает, а другой не предлагает.
 */
export const PAYMENT_SOURCE_TYPES: ReadonlyArray<{ value: string; label: string }> = [
  { value: '', label: 'Не указан' },
  { value: 'CASH', label: 'Наличный расчёт' },
  { value: 'BANK_ACCOUNT', label: 'Расчётный счёт' },
  { value: 'ACQUIRING', label: 'Интернет-эквайринг' },
  { value: 'CREDIT', label: 'В долг' },
  { value: 'MARKETPLACE', label: 'Площадка' },
];

export function paymentSourceTypeLabel(type: string | null): string {
  return PAYMENT_SOURCE_TYPES.find((t) => t.value === (type ?? ''))?.label ?? (type ?? 'Не указан');
}

/** Все источники платежей, включая архивные — для экрана «Настройки». */
export function paymentSources(): Promise<PaymentSourceEntry[]> {
  return request<PaymentSourceEntry[]>('/api/payment-sources');
}

export function createPaymentSource(
  name: string, sourceType: string | null,
): Promise<PaymentSourceEntry> {
  return request<PaymentSourceEntry>('/api/payment-sources', {
    method: 'POST',
    body: { name, sourceType: sourceType === '' ? null : sourceType },
  });
}

export function archivePaymentSource(id: number): Promise<PaymentSourceEntry> {
  return request<PaymentSourceEntry>(`/api/payment-sources/${id}/archive`, { method: 'POST' });
}

export function unarchivePaymentSource(id: number): Promise<PaymentSourceEntry> {
  return request<PaymentSourceEntry>(`/api/payment-sources/${id}/unarchive`, { method: 'POST' });
}

/**
 * Строка справочника источников сделок для экрана «Настройки» — то же самое,
 * что {@link DealSource}, но с признаком архивности: тот тип отдаёт только
 * активные для выпадающего списка при продаже, а здесь нужна таблица целиком.
 */
export interface DealSourceEntry {
  id: number;
  name: string;
  archived: boolean;
}

export function dealSourceEntries(): Promise<DealSourceEntry[]> {
  return request<DealSourceEntry[]>('/api/deal-sources');
}

export function createDealSourceEntry(name: string): Promise<DealSourceEntry> {
  return request<DealSourceEntry>('/api/deal-sources', { method: 'POST', body: { name } });
}

export function archiveDealSourceEntry(id: number): Promise<DealSourceEntry> {
  return request<DealSourceEntry>(`/api/deal-sources/${id}/archive`, { method: 'POST' });
}

export function unarchiveDealSourceEntry(id: number): Promise<DealSourceEntry> {
  return request<DealSourceEntry>(`/api/deal-sources/${id}/unarchive`, { method: 'POST' });
}

/**
 * Умолчание источника платежа для продавца: тот, которым он платил в прошлый
 * раз, а при первой в жизни оплате — первый неархивный по алфавиту.
 *
 * <p>За кассой стоит один и тот же человек, и девять оплат из десяти идут
 * одним способом — спрашивать его каждый раз незачем. Список уже приходит
 * отсортированным по имени (`ORDER BY name`), но сортируется здесь и на
 * клиенте: полагаться на порядок ответа сервера молча — значит однажды
 * разойтись с ним при правке запроса.
 */
export function defaultPaymentSource(
  sources: PaymentSourceEntry[], company: string, memberId: number,
): number | null {
  const active = [...sources.filter((s) => !s.archived)]
    .sort((a, b) => a.name.localeCompare(b.name, 'ru'));
  const remembered = lastPaymentSource(company, memberId);
  if (remembered !== null && active.some((s) => s.id === remembered)) {
    return remembered;
  }
  return active.length > 0 ? active[0]!.id : null;
}

/**
 * Запоминает выбранный источник — ключ на арендатора и на сотрудника: войдя
 * другой компанией или другим продавцом на том же устройстве, читать чужое
 * умолчание нельзя, как и с локальными данными приёмки.
 */
export function rememberPaymentSource(company: string, memberId: number, sourceId: number): void {
  try {
    localStorage.setItem(paymentSourceKey(company, memberId), String(sourceId));
  } catch {
    // localStorage может быть недоступен (приватное окно) — умолчание тогда
    // просто не запомнится, а оплата всё равно проходит.
  }
}

function lastPaymentSource(company: string, memberId: number): number | null {
  try {
    const raw = localStorage.getItem(paymentSourceKey(company, memberId));
    return raw === null ? null : Number(raw);
  } catch {
    return null;
  }
}

function paymentSourceKey(company: string, memberId: number): string {
  return `partsflow.lastPaymentSource.${company}.${memberId}`;
}

export function serviceKinds(): Promise<ServiceKind[]> {
  return request<ServiceKind[]>('/api/deals/services');
}

/**
 * Услуга, добавляемая в сделку.
 *
 * <p>Цена вводится в строке, а не берётся из справочника: доставка до Надыма
 * и до соседней улицы стоит по-разному.
 */
export interface ServiceLine {
  kind: ServiceKind;
  price: string;
}

export interface HistoryEntry {
  eventType: string;
  message: string;
  authorId: number | null;
  /**
   * Пусто — действие сделала система либо сотрудника удалили. «Автор 3»
   * вместо имени не говорит ничего: историю разбирают через недели, когда
   * по номеру никто никого не вспомнит.
   */
  authorName: string | null;
  createdAt: string;
}

/**
 * Выдача вместе с числом найденного.
 *
 * <p>Список обрезан на полусотне, и молча этого делать нельзя: продавец
 * видел пятьдесят строк из семисот сорока одной и не знал об этом ничего.
 * Ответить «нет такого», глядя на обрезанный список, — то же, что ответить
 * так на пустой, только тут продавец уверен, что посмотрел всё.
 */
export interface StockSearch {
  rows: StockRow[];
  total: number;
  facets: StockFacets;
}

/**
 * Из чего продавцу выбирать отбор.
 *
 * <p>Считается сервером по найденному, а не по всему складу: полторы сотни
 * марок склада — это предложение выбрать то, чего в выдаче нет. Список при
 * этом не сужается уже поставленным отбором, иначе с Toyota нельзя было бы
 * переключиться на Nissan.
 */
export interface StockFacets {
  vehicles: { brand: string; model: string | null }[];
  grades: string[];
}

/**
 * Чем продавец сужает найденное.
 *
 * <p>Всё строками: это состояние полей формы, а пустое поле означает
 * «не задано». Число разбирает сервер — он же и отвечает отказом на то,
 * что числом не является.
 */
export interface StockFilter {
  brand: string;
  model: string;
  yearFrom: string;
  yearTo: string;
  side: string;
  position: string;
  warehouseId: string;
  grade: string;
  priceFrom: string;
  priceTo: string;
  /** `price`, `intake` или пусто — тогда порядок по совпадению с запросом. */
  sort: string;
  desc: boolean;
}

export const NO_STOCK_FILTER: StockFilter = {
  brand: '', model: '', yearFrom: '', yearTo: '', side: '', position: '',
  warehouseId: '', grade: '', priceFrom: '', priceTo: '', sort: '', desc: false,
};

/**
 * Отбор уходит в запрос к серверу, а не применяется к показанным строкам.
 *
 * <p>Список обрезан пятьюдесятью, а «фара» на живом складе находит 181:
 * сузив показанное, «фара + Nissan» не нашла бы ничего при полной полке
 * ниссановских фар — они остались за списком до того, как продавец успел
 * назвать марку.
 */
export function searchStock(
  query: string, filter: StockFilter = NO_STOCK_FILTER,
): Promise<StockSearch> {
  const params = new URLSearchParams({ q: query });
  const named: [string, string][] = [
    ['brand', filter.brand], ['model', filter.model],
    ['yearFrom', filter.yearFrom], ['yearTo', filter.yearTo],
    ['side', filter.side], ['position', filter.position],
    ['warehouseId', filter.warehouseId], ['grade', filter.grade],
    ['priceFrom', filter.priceFrom], ['priceTo', filter.priceTo],
    ['sort', filter.sort],
  ];
  for (const [name, value] of named) {
    if (value.trim() !== '') {
      params.set(name, value.trim());
    }
  }
  // Направление без сортировки ничего не значит и в запросе не нужно.
  if (filter.sort !== '' && filter.desc) {
    params.set('desc', 'true');
  }
  return request<StockSearch>(`/api/parts/stock?${params.toString()}`);
}

export function searchCustomers(query: string): Promise<Customer[]> {
  return request<Customer[]>(`/api/customers?q=${encodeURIComponent(query)}`);
}

export function createCustomer(name: string, phone: string): Promise<Customer> {
  return request<Customer>('/api/customers', { method: 'POST', body: { name, phone } });
}

/**
 * Контрагент розничной продажи — тот, что стоит в форме по умолчанию.
 *
 * <p>Половина покупателей на разборке не называет себя, и заводить их
 * в справочник нечем и незачем. Он один на компанию: повторный запрос
 * возвращает того же.
 */
export function retailCustomer(): Promise<Customer> {
  return request<Customer>('/api/customers/retail');
}

/**
 * Карточка клиента целиком — поля, которые до раздела «Клиенты» лежали
 * в схеме и не были доступны ни на одном экране: почта, тип, ИНН,
 * название организации, примечание и заметка.
 *
 * @param note       заметка для себя — нигде не выводится
 * @param publicNote примечание клиенту — печатается в накладной. Перепутать
 *                   их местами значит показать клиенту чужую заметку.
 * @param balance    **не** остаток лицевого счёта: чистая позиция клиента —
 *                   остаток счёта минус долг по выданным и не оплаченным
 *                   целиком сделкам. То, что отдаёт {@link accountOf}
 *                   (подпись «На счету» в карточке), в минус не уходит
 *                   ни одной операцией, и колонка «Баланс» на нём никогда
 *                   не показала бы должника красным. Путать их нельзя —
 *                   это разные книги
 */
export interface CustomerDetail {
  id: number;
  name: string | null;
  phone: string | null;
  email: string | null;
  customerType: string;
  note: string | null;
  publicNote: string | null;
  inn: string | null;
  companyName: string | null;
  balance: number;
}

/**
 * Раздел «Клиенты»: список с балансом, растущий предел вместо курсора —
 * тот же приём, что у реестра возвратов ({@link listReturns}).
 */
export interface CustomersPage {
  items: CustomerDetail[];
  total: number;
}

export function listCustomers(query: string, size = 50): Promise<CustomersPage> {
  const params = new URLSearchParams();
  if (query.trim() !== '') {
    params.set('q', query.trim());
  }
  params.set('size', String(size));
  return request<CustomersPage>(`/api/customers/directory?${params.toString()}`);
}

export function customerOf(customerId: number): Promise<CustomerDetail> {
  return request<CustomerDetail>(`/api/customers/${customerId}`);
}

/**
 * Правка карточки — владельцу и менеджеру. Продавец её видит, но сохранить
 * не может: телефон в чужой сделке поправить он не должен.
 */
export function updateCustomer(
  customerId: number,
  fields: {
    name: string;
    phone: string;
    email: string;
    publicNote: string;
    note: string;
    customerType: string;
    inn: string;
    companyName: string;
  },
): Promise<CustomerDetail> {
  return request<CustomerDetail>(`/api/customers/${customerId}`, {
    method: 'PUT',
    body: fields,
  });
}

/** Платёж клиента — касса, а не движение лицевого счёта ({@link AccountEntry}). */
export interface PaymentRow {
  id: number;
  paidAt: string;
  dealId: number | null;
  /** Пусто — платёж без сделки: пополнение или выдача со счёта. */
  dealNumber: number | null;
  amount: string;
  direction: string;
  comment: string | null;
}

export function customerPayments(customerId: number): Promise<PaymentRow[]> {
  return request<PaymentRow[]>(`/api/deals/payments?customerId=${customerId}`);
}

/**
 * Воронка реестра платежей: слова — на экране, направление — на сервере.
 *
 * <p>Слова взяты из задачи 0045 дословно («Все · Приходные · Расходные»),
 * а сервер отбирает по `direction`; тот же приём, что у воронки сделок
 * и журнала пересчётов — знай обе стороны имена воронок, они разошлись бы
 * на первой правке.
 *
 * <p>Открывается на «Все»: кассу сводят целиком, а не отдельно приход
 * и отдельно расход.
 */
export const PAYMENT_FUNNEL = [
  { key: 'ALL', label: 'Все', direction: '' },
  { key: 'IN', label: 'Приходные', direction: 'IN' },
  { key: 'OUT', label: 'Расходные', direction: 'OUT' },
] as const satisfies readonly { key: string; label: string; direction: string }[];

export type PaymentFunnelKey = (typeof PAYMENT_FUNNEL)[number]['key'];

/**
 * Строка реестра платежей.
 *
 * @see listPayments
 */
export interface PaymentListRow {
  id: number;
  paidAt: string;
  /** `IN` — приход, `OUT` — расход; сумма всегда положительная. */
  direction: string;
  /**
   * Число, а не строка: `numeric` из Postgres Jackson отдаёт **числом** JSON,
   * и объявленная строкой цена уже роняла экран выгрузок на `.trim()` —
   * компилятор верит объявлению и молчит.
   */
  amount: number;
  comment: string | null;
  dealId: number | null;
  /** Пусто — платёж без сделки: пополнение или выдача со счёта. */
  dealNumber: number | null;
  customerId: number | null;
  /** Пусто — клиента у платежа нет: так возвращают деньги по заказу площадки. */
  customerName: string | null;
  sourceId: number | null;
  /** Пусто — способ не записан: до задачи 0024 его не писали вовсе. */
  sourceName: string | null;
}

/**
 * @param total   сколько нашлось по отбору — список обрезан пределом,
 *                и подвал обязан назвать, сколько показано из скольких
 * @param income  приход по всей выборке отбора
 * @param expense расход по всей выборке отбора, числом положительным
 * @param net     итог: приход минус расход, посчитанный сервером своим
 *                запросом, а не сложением показанных строк
 */
export interface PaymentsPage {
  items: PaymentListRow[];
  total: number;
  income: number;
  expense: number;
  net: number;
}

/**
 * Реестр платежей — все деньги компании одним списком (задача 0045).
 *
 * <p>Вместо курсора — растущий предел `size`, как у реестра возвратов
 * и списка сделок: реестр читают с конца и вглубь не листают.
 *
 * @param funnel воронка: все, приходные или расходные
 * @param from   начало периода (ISO-момент); пусто — с начала времён
 * @param to     конец периода (ISO-момент); пусто — по текущий момент
 * @param size   сколько строк вернуть
 */
export function listPayments(
  funnel: PaymentFunnelKey,
  from: string,
  to: string,
  size = 50,
): Promise<PaymentsPage> {
  const params = new URLSearchParams();
  const direction = PAYMENT_FUNNEL.find((f) => f.key === funnel)?.direction ?? '';
  if (direction !== '') {
    params.set('direction', direction);
  }
  if (from !== '') {
    params.set('from', from);
  }
  if (to !== '') {
    params.set('to', to);
  }
  params.set('size', String(size));
  return request<PaymentsPage>(`/api/payments?${params.toString()}`);
}

export interface BasketLine {
  row: StockRow;
  quantity: number;
  /** Цена может отличаться от карточной: скидку дают в разговоре. */
  price: string;
}

/**
 * Оформить продажу. Клиент необязателен: пусто — розничная продажа,
 * и сервер подставит контрагента «Частное лицо».
 */
export function createDeal(
  customerId: number | null,
  lines: BasketLine[],
  services: ServiceLine[] = [],
  dealSourceId: number | null = null,
  reservedUntil: string | null = null,
  pickupWarehouseId?: number,
): Promise<Deal> {
  return request<Deal>('/api/deals', {
    method: 'POST',
    body: {
      customerId,
      dealSourceId,
      // Пусто — срок по настройке компании; у предзаказа срок всегда
      // называет продавец (сервер без него откажет словами).
      reservedUntil,
      pickupWarehouseId,
      items: lines.map((line) => ({
        partId: line.row.partId,
        quantity: line.quantity,
        price: line.price === '' ? null : line.price,
        warehouseId: line.row.warehouseId,
      })),
      services: servicesBody(services),
    },
  });
}

function servicesBody(services: ServiceLine[]) {
  return services
    // Нулевую и пустую не отправляем: строка «Доставка 0 ₽» в документе
    // означает, что доставку оказали бесплатно, а не что её не было.
    .filter((s) => s.price !== '' && Number(s.price) > 0)
    .map((s) => ({ serviceId: s.kind.id, quantity: 1, price: s.price }));
}

export function dealsOf(customerId: number): Promise<Deal[]> {
  return request<Deal[]>(`/api/deals?customerId=${customerId}`);
}

export function deal(dealId: number): Promise<Deal> {
  return request<Deal>(`/api/deals/${dealId}`);
}

export function issueDeal(dealId: number): Promise<Deal> {
  return request<Deal>(`/api/deals/${dealId}/issue`, { method: 'POST' });
}

export function cancelDeal(dealId: number, reason: string): Promise<Deal> {
  return request<Deal>(`/api/deals/${dealId}/cancel`, { method: 'POST', body: { reason } });
}

export function payDeal(
  dealId: number, amount: string, paymentSourceId: number | null = null,
): Promise<unknown> {
  return request(`/api/deals/${dealId}/payments`, {
    method: 'POST',
    body: { amount, paymentSourceId },
  });
}

/** randomUUID требует HTTPS, getRandomValues доступен и в локальной сети разборки. */
export function returnRequestId(): string {
  if (typeof crypto.randomUUID === 'function') return crypto.randomUUID();
  const bytes = crypto.getRandomValues(new Uint8Array(16));
  bytes[6] = (bytes[6]! & 15) | 64;
  bytes[8] = (bytes[8]! & 63) | 128;
  const hex = Array.from(bytes, (b) => b.toString(16).padStart(2, '0')).join('');
  return [hex.slice(0, 8), hex.slice(8, 12), hex.slice(12, 16), hex.slice(16, 20), hex.slice(20)].join('-');
}

/** Позиция, которую возвращают. */
export interface ReturnLine {
  dealItemId: number;
  /**
   * Сколько возвращают. Пусто — вся строка целиком: у б/у детали количество
   * почти всегда единица, и заставлять продавца писать «1» незачем.
   */
  quantity?: string;
  amount?: string;
  /**
   * Снимают для брака: деньги клиенту вернуть, а в остаток не ставить.
   * Продать сломанное второй раз нельзя, и висеть на складе оно не должно.
   */
  restocked: boolean;
}

export interface ReturnDoc {
  id: number;
  number: number | null;
  dealId: number;
  warehouseId: number;
  status: string;
  amount: string;
  reason: string | null;
  createdAt: string;
}

/**
 * Возврат выданного товара.
 *
 * <p>Отдельный документ со своим номером, а не отмена сделки: деталь у клиента,
 * деньги в кассе, и оба факта надо отразить. Выданную сделку не отменяют
 * вовсе — отменять уже нечего.
 *
 * <p>Возврат проводится сразу и обратно не отыгрывается: деталь принята
 * на склад, деньги отданы. Поэтому экран спрашивает подтверждение, а кнопки
 * «отменить возврат» у него нет — сервер такую отмену отклонит.
 *
 * @param warehouseId склад возврата. Не обязан совпадать со складом выдачи:
 *                    клиент приезжает туда, куда ему удобно, а деталь встаёт
 *                    на ту полку, где он её оставил
 * @param refundToAccount зачислить деньги на лицевой счёт вместо выдачи
 *                    из кассы. Запись о выдаче создаётся независимо от того,
 *                    есть ли в кассе деньги, — а утром её может не быть,
 *                    и тогда касса к вечеру не сойдётся на сумму возврата
 */
export function registerReturn(
  dealId: number,
  warehouseId: number,
  items: ReturnLine[],
  reason: string,
  refundToAccount = false,
  paymentSourceId: number | null = null,
  requestId?: string,
): Promise<ReturnDoc> {
  return request<ReturnDoc>(`/api/deals/${dealId}/returns`, {
    method: 'POST',
    body: { warehouseId, items, reason, refundToAccount, paymentSourceId, requestId },
  });
}

export function returnsOf(dealId: number): Promise<ReturnDoc[]> {
  return request<ReturnDoc[]>(`/api/deals/${dealId}/returns`);
}

/**
 * Строка реестра возвратов: обзор без входа в сделку клиента.
 *
 * <p>Раньше единственным списком был {@link returnsOf} — по открытой сделке,
 * то есть только если уже известны клиент и его сделка. Продавец, сменившийся
 * со смены, свой же возврат найти не мог: искать разговором «кто вернул
 * деталь через неделю» не с чем.
 */
export interface ReturnListRow {
  id: number;
  number: number | null;
  createdAt: string;
  dealId: number;
  dealNumber: number | null;
  customerId: number | null;
  /** Пусто — у сделки нет клиента; экран показывает «Частное лицо». */
  customerName: string | null;
  warehouseId: number | null;
  /**
   * Склад, на который принят товар. У брака ({@code !restocked}) на склад
   * ничего не вставало, и экран показывает это словами, а не адресом.
   */
  warehouseName: string | null;
  restocked: boolean;
  status: string;
  amount: string;
  reason: string | null;
}

/**
 * @param total       сколько нашлось по отбору — список может быть обрезан пределом
 * @param totalAmount сумма найденного без отменённых возвратов
 */
export interface ReturnsPage {
  items: ReturnListRow[];
  total: number;
  totalAmount: string;
}

/**
 * Реестр возвратов.
 *
 * <p>Вместо курсора — растущий предел {@code size}: список читают с конца
 * и вглубь не листают, а строка вычисляется тем же условием, что и подвал
 * таблицы (количество и сумма), — иначе они разойдутся на первой же правке.
 *
 * @param query      поиск: точное совпадение по номеру сделки, вхождение —
 *                   по клиенту и по причине
 * @param from       начало периода (ISO-момент); пусто — с начала времён
 * @param to         конец периода (ISO-момент); пусто — по текущий момент
 * @param size       сколько строк вернуть
 * @param customerId непусто — только возвраты этого клиента: вкладка
 *                   «Возвраты» карточки клиента переиспользует этот же
 *                   запрос, а не заводит свой
 */
export function listReturns(
  query: string,
  from: string,
  to: string,
  size = 50,
  customerId: number | null = null,
): Promise<ReturnsPage> {
  const params = new URLSearchParams();
  if (query.trim() !== '') {
    params.set('q', query.trim());
  }
  if (from !== '') {
    params.set('from', from);
  }
  if (to !== '') {
    params.set('to', to);
  }
  params.set('size', String(size));
  if (customerId !== null) {
    params.set('customerId', String(customerId));
  }
  return request<ReturnsPage>(`/api/deals/returns?${params.toString()}`);
}

/**
 * Переносит позиции в новую сделку.
 *
 * <p>Клиент забирает половину сейчас, остальное оставляет на потом. Резерв
 * при этом не снимается — товар просто меняет документ, и вторая половина
 * остаётся обещанной тому же клиенту.
 */
export function transferItems(dealId: number, itemIds: number[]): Promise<Deal> {
  return request<Deal>(`/api/deals/${dealId}/transfer`, {
    method: 'POST',
    body: { itemIds },
  });
}

/**
 * Что можно перенести: только отложенное.
 *
 * <p>Выданное переносить нечего — оно у клиента; возвращённое и снятое тем
 * более. Иначе продавец отметит уже возвращённую строку, а откажет ему сервер.
 */
export function transferable(deal: Deal): DealItem[] {
  return deal.items.filter((item) => item.status === 'RESERVED');
}

/**
 * Что можно вернуть: только выданное.
 *
 * <p><b>Возвращённое сюда не попадает.</b> При частичном возврате сделка
 * остаётся выданной, и в ней лежат строки обоих видов; предложи мы вернуть
 * возвращённое — деталь встала бы на склад дважды, а деньги ушли бы клиенту
 * второй раз.
 */
export function returnable(deal: Deal): DealItem[] {
  return deal.items.filter((item) => item.returnableQuantity === undefined
    ? item.status === 'ISSUED' : Number(item.returnableQuantity) > 0);
}

/**
 * Склад, который подставляется в возврат.
 *
 * <p><b>Тот, откуда деталь выдали.</b> Раньше подставлялся первый склад
 * из ответа сервера, а тот отсортирован по названию: сделка, выданная
 * с «Основного», открывала форму возврата с «Дальним». Поле заполнено
 * и выглядит осмысленно, поэтому в него не смотрят, — и деталь встаёт
 * на чужую полку. В возврате это хуже, чем в приёмке: деталь уже была
 * на учёте, и искать её будут по прежнему адресу.
 *
 * <p>Сначала склад выдачи самой сделки, потом — тот, с которого ушли
 * выданные позиции. Позиции с разных складов не дают ответа вовсе: пусто
 * честнее, чем наугад, потому что промах будет таким же тихим. Продавец
 * выберет сам — он и так меняет склад, когда клиент привёз на другой.
 */
export function returnWarehouseDefault(deal: Deal): number | null {
  if (deal.warehouseId != null) {
    return deal.warehouseId;
  }
  const sources = [...new Set(returnable(deal).map((item) => item.warehouseId))];
  return sources.length === 1 ? sources[0] ?? null : null;
}

/**
 * Ссылка на сделку для клиента.
 *
 * <p>Отправляет её продавец сам — в Telegram, WhatsApp или SMS со своего
 * телефона. Своего отправителя нет намеренно: это договор с провайдером
 * и деньги, а ссылка работает в любом канале и не требует ничего.
 *
 * <p>Повторный вызов возвращает прежнюю ссылку, пока она не просрочена:
 * продавец нажимает второй раз, потому что потерял её в переписке.
 */
export function shareDeal(dealId: number): Promise<{ path: string; expires: string }> {
  return request<{ path: string; expires: string }>(`/api/deals/${dealId}/share`, {
    method: 'POST',
  });
}

export function historyOf(dealId: number): Promise<HistoryEntry[]> {
  return request<HistoryEntry[]>(`/api/deals/${dealId}/history`);
}

/**
 * Карточка колонки доски.
 *
 * <p>Позиций и услуг в ней нет: доска — обзор, а не документ. Нажатие
 * открывает сделку, и там она приезжает целиком.
 */
export interface DealBoardCard {
  /**
   * Стадия, в которую карточку положил сервер, — ею карточка и подписана.
   *
   * <p>Стадия вычисляется, а `status` остаётся состоянием документа:
   * у полностью оплаченной невыданной сделки он так и стоит `RESERVED`.
   * Подписанная сырым статусом, карточка в колонке «Готов к выдаче»
   * говорила бы «Отложена до 15 сентября» — то есть «ещё не оплачена,
   * ждём до этой даты», прямо противоположное действительности.
   */
  stage: string;
  id: number;
  number: number | null;
  createdAt: string;
  /** Пусто — у сделки нет клиента: заказ с площадки покупателя не называет. */
  customerName: string | null;
  totalAmount: string;
  paidAmount: string;
  /** Состояние самого документа: по нему открывается сделка, но не подпись. */
  status: string;
  reservedUntil: string | null;
  /** Есть предзаказ: деталь по ожидаемой поставке ещё в пути. */
  preorder: boolean;
  /** Все открытые позиции — предзаказ: только к такой сделке «срок истёк» не применимо. */
  preorderOnly: boolean;
  /** Ожидаемая дата сдвинулась, а продавец клиенту ещё не сказал. */
  shiftFrom: string | null;
  shiftTo: string | null;
}

/**
 * @param title слово колонки приходит с сервера — там же, где `CASE`
 *              раскладывает по ним сделки: второй список названий на экране
 *              разошёлся бы с ним молча
 * @param count сколько сделок в колонке всего; карточек приезжает не больше
 *              сотни, и экран обязан сказать, что список обрезан
 */
export interface DealBoardColumn {
  key: string;
  title: string;
  count: number;
  cards: DealBoardCard[];
}

/** Значение отбора: то, что встретилось в незакрытых сделках. */
export interface DealBoardOption {
  id: number;
  name: string;
}

export interface DealBoard {
  columns: DealBoardColumn[];
  warehouses: DealBoardOption[];
  sources: DealBoardOption[];
  managers: DealBoardOption[];
}

/**
 * Доска сделок по состояниям — первый экран смены у продавца.
 *
 * <p>Она отвечает на «что мне сегодня делать»: пять колонок со счётчиками
 * над ними («Просрочено 58, ждут оплаты 4, готов к выдаче 1») читаются
 * за секунду, тогда как воронка списка требует переключаться и терять
 * из виду остальные.
 *
 * <p>Стадию считает сервер одним `CASE`, потому что сделка обязана попасть
 * ровно в одну колонку; сюда же приезжают и значения трёх отборов —
 * собранный на экране список разошёлся бы с тем, по чему сервер отбирает.
 * Просроченные резервы (`GET /api/deals/expired-reservations`) — это её
 * колонка «Истек срок», собранная тем же условием.
 *
 * @param warehouseId склад выдачи; пусто — все
 * @param sourceId    источник сделки; пусто — все
 * @param managerId   ответственный; пусто — все
 */
export function dealBoard(
  warehouseId: number | null,
  sourceId: number | null,
  managerId: number | null,
): Promise<DealBoard> {
  const params = new URLSearchParams();
  if (warehouseId !== null) {
    params.set('warehouseId', String(warehouseId));
  }
  if (sourceId !== null) {
    params.set('sourceId', String(sourceId));
  }
  if (managerId !== null) {
    params.set('managerId', String(managerId));
  }
  // Путь отдельной строкой, а не внутри подстановки: сторож эндпоинтов
  // сверяет литералы, и адрес, собранный из кусков, он не узнаёт — экран
  // считался бы не зовущим его вовсе.
  const query = params.toString();
  return request<DealBoard>('/api/deals/board' + (query === '' ? '' : `?${query}`));
}

/**
 * Воронка списка сделок: слова — на экране, состояния — на сервере.
 *
 * <p>Группировку задаёт здесь клиент, а сервер отбирает по набору состояний
 * (`?status=A&status=B`) — тот же приём, что у журнала пересчётов. Знай имена
 * воронок обе стороны, они разошлись бы на первой правке, и воронка молча
 * перестала бы находить.
 *
 * <p>По умолчанию открыты отложенные: это то, что требует действия. `READY`,
 * `DRAFT` и `RETURNED` попадают только в «Все» — первое не ставит ни один
 * путь в системе, второе живёт на вкладке «Заказы» (необеспеченный заказ
 * с площадки), третье закрыто встречным документом.
 */
export const DEAL_FUNNEL = [
  { key: 'RESERVED', label: 'Отложенные', statuses: ['RESERVED'] },
  { key: 'ISSUED', label: 'Выданные', statuses: ['ISSUED'] },
  { key: 'CANCELLED', label: 'Отменённые', statuses: ['CANCELLED'] },
  { key: 'ALL', label: 'Все', statuses: [] },
] as const satisfies readonly { key: string; label: string; statuses: readonly string[] }[];

export type DealFunnelKey = (typeof DEAL_FUNNEL)[number]['key'];

/**
 * Строка списка сделок.
 *
 * <p>Себестоимости и наценки здесь нет: список открыт продавцу, а это
 * отчёты владельца.
 *
 * @see listDeals
 */
export interface DealListRow {
  pickupName?: string | null;
  id: number;
  number: number | null;
  createdAt: string;
  customerId: number | null;
  /** Пусто — у сделки нет клиента: заказ с площадки покупателя не называет. */
  customerName: string | null;
  totalAmount: string;
  paidAmount: string;
  status: string;
  /** Срок резерва (задача 0012); показывается только у отложенной. */
  reservedUntil: string | null;
  managerId: number | null;
  /** Пусто — ответственного нет: сотрудника удалили либо заказ не принят. */
  managerName: string | null;
  /** Есть предзаказ: деталь по ожидаемой поставке ещё в пути. */
  preorder: boolean;
  /** Все открытые позиции — предзаказ: только к такой сделке «срок истёк» не применимо. */
  preorderOnly: boolean;
  /** Ожидаемая дата сдвинулась, а продавец клиенту ещё не сказал. */
  shiftFrom: string | null;
  shiftTo: string | null;
  /**
   * Чем найдена при цифровом поиске (задача 0099): `DEAL_NUMBER`,
   * `PART_NUMBER` или оба. Пусто — запрос не цифровой либо найдена
   * клиентом или кодом детали, которые видны в строке сами.
   */
  foundBy: string[];
}

/**
 * @param total сколько нашлось по отбору — список обрезан пределом, и подвал
 *              обязан назвать, сколько показано из скольких
 */
export interface DealsPage {
  products?: { dealId: number; status: string; number: number; title: string;
    condition: string | null; primaryOem: string | null }[];
  items: DealListRow[];
  total: number;
}

/**
 * Список сделок продавца.
 *
 * <p>Единственной дорогой к чужой сделке была ссылка «Найти сделку клиента»,
 * и она спрашивала только клиента: «мне звонили, деталь номер такой-то»
 * не работало вовсе.
 *
 * <p>Вместо курсора — растущий предел `size`, как у реестра возвратов:
 * список читают с конца и вглубь не листают.
 *
 * @param funnel воронка по состоянию; «Все» отдаёт все состояния разом
 * @param query  поиск: номер сделки и номер позиции точно, клиент
 *               и публичный код детали — вхождением. Номер позиции (0069) —
 *               то, с чего начинается звонок: «мне звонили, позиция 347»;
 *               «№ 347» понимается так же, как «347»
 * @param mine   только свои сделки; чужие продавцу тоже нужны — возвращают
 *               не тому, кто продавал
 * @param size   сколько строк вернуть
 */
export function listDeals(
  funnel: DealFunnelKey,
  query: string,
  mine: boolean,
  size = 50,
  products = false,
): Promise<DealsPage> {
  const params = new URLSearchParams();
  for (const status of DEAL_FUNNEL.find((f) => f.key === funnel)?.statuses ?? []) {
    params.append('status', status);
  }
  if (query.trim() !== '') {
    params.set('q', query.trim());
  }
  if (mine) {
    params.set('mine', 'true');
  }
  params.set('size', String(size));
  if (products) params.set('products', 'true');
  return request<DealsPage>(`/api/deals/registry?${params.toString()}`);
}

/**
 * Продление срока резерва: клиент позвонил и попросил подержать ещё.
 *
 * <p>Склад это не двигает — товар и так отложен под того же клиента.
 * Просроченный резерв продлевается тоже: у живого клиента просрочена
 * половина отложенных сделок, и звонок приходит как раз по ним.
 */
export function extendReservation(dealId: number, reservedUntil: string): Promise<Deal> {
  return request<Deal>(`/api/deals/${dealId}/reservation`, {
    method: 'POST',
    body: { reservedUntil },
  });
}

/**
 * Смена контрагента сделки: «Частное лицо» оказалось Гридиным.
 *
 * <p>Порядок разговора на разборке — сначала товар, потом (если назвался)
 * клиент, поэтому это обычный шаг, а не исправление ошибки. Пишется
 * в историю документа отдельной строкой с обоими именами.
 */
export function changeDealCustomer(dealId: number, customerId: number): Promise<Deal> {
  return request<Deal>(`/api/deals/${dealId}/customer`, {
    method: 'POST',
    body: { customerId },
  });
}

/**
 * Начало выбранного дня в местном времени.
 *
 * <p>Пара к {@link endOfDay}: отбор «с» по возвратам берёт полночь того же
 * дня по местному времени, а не по Гринвичу — иначе на востоке страны
 * начало периода сдвинулось бы на день назад.
 */
export function startOfDay(date: string): string {
  const [year, month, day] = date.split('-');
  return new Date(Number(year), Number(month) - 1, Number(day), 0, 0, 0).toISOString();
}

/**
 * Конец выбранного дня в местном времени.
 *
 * <p>Поле выбора даты отдаёт «2026-09-12» без времени, а держать товар
 * до полуночи этого дня — не то же самое, что до его начала: резерв «до
 * двенадцатого» в разговоре означает, что двенадцатого он ещё держится.
 * Местное время, а не UTC: `new Date('2026-09-12')` — это полночь по
 * Гринвичу, то есть на востоке страны уже тринадцатое.
 */
export function endOfDay(date: string): string {
  const [year, month, day] = date.split('-');
  return new Date(Number(year), Number(month) - 1, Number(day), 23, 59, 59).toISOString();
}

/**
 * Срок резерва для показа: до какого числа держим и не вышел ли срок.
 *
 * <p>Пусто у всего, кроме отложенной сделки: у выданной и отменённой срок
 * уже ни о чём — товар либо у клиента, либо снова на полке, — и дата рядом
 * с ними читается как обещание, которого никто не давал.
 *
 * <p>Просроченный не показывает вчерашнее число: «до 3 сентября» пятого
 * продавец прочтёт как срок, а это очередь на обзвон. Резерв при этом
 * не снимается сам — «до завтра» на разборке часто значит «до послезавтра».
 */
export function reservationTerm(
  deal: {
    status: string;
    reservedUntil: string | null;
    preorder?: boolean;
    /** Все открытые позиции — предзаказ; у смешанной сделки срок обычной позиции истекает. */
    preorderOnly?: boolean;
  },
  now: number = Date.now(),
): { day: string; expired: boolean } | null {
  if (deal.status !== 'RESERVED' || deal.reservedUntil === null) {
    return null;
  }
  const until = new Date(deal.reservedUntil);
  return {
    day: until.toLocaleDateString('ru-RU', { day: 'numeric', month: 'long' }),
    // Предзаказ срока не теряет, пока деталь не пришла (решение владельца
    // продукта, задача 0170): резерва склада у него нет, и «подержите ещё»
    // не про что. Просрочка появится, когда приёмка сделает его обычным.
    // Смешанная сделка (предзаказ плюс обычная позиция со склада) срок
    // обычной позиции имеет: иначе просроченный резерв настоящей детали не
    // видит никто (ответ владельца 9.10.2026). Ответ без признака читается
    // как раньше: «есть предзаказ» значило «только он».
    expired: (deal.preorderOnly ?? deal.preorder === true) !== true && until.getTime() < now,
  };
}

/**
 * Запас на забор: на столько дней после ожидаемой даты предлагается держать
 * предзаказ. Контейнер приходит не в минуту, а покупателю надо доехать.
 *
 * <p>Это умолчание поля, а не правило: срок называет продавец («тот, кто
 * деталь кладёт, решает сам» — владелец продукта, 30.09.2026), и настройка
 * компании «Срок резервирования сделок» к предзаказу не применяется.
 * Семь дней выбраны исполнителем и ждут подтверждения владельца.
 */
export const PREORDER_MARGIN_DAYS = 7;

/** День «2026-10-20» как дата без времени, в местном часовом поясе. */
function localDate(iso: string): Date {
  const [year, month, day] = iso.split('-');
  return new Date(Number(year), Number(month) - 1, Number(day));
}

/** Самая поздняя из названных дат; ISO-дни сравниваются строками. */
function latestOf(dates: (string | null)[]): string | undefined {
  return dates.filter((date): date is string => date !== null).sort().at(-1);
}

/** Дата в поле выбора: «2026-10-20». Местная, а не по Гринвичу. */
export function dateInput(date: Date): string {
  const month = String(date.getMonth() + 1).padStart(2, '0');
  const day = String(date.getDate()).padStart(2, '0');
  return `${date.getFullYear()}-${month}-${day}`;
}

/** «20 октября» из «2026-10-20». Без времени: разбирается строкой, а не через UTC. */
export function dayLabel(iso: string): string {
  return localDate(iso).toLocaleDateString('ru-RU', { day: 'numeric', month: 'long' });
}

/**
 * Сколько дней от сегодняшнего дня до названного срока: «2026-10-20» → 9.
 *
 * <p>Срок предзаказа задают либо числом дней, либо датой («установленное
 * количество дней или срок до какого числа» — определение владельца, 9 октября
 * 2026), и второе поле считается из первого. Считается по календарным дням
 * местного часового пояса, а не по 24-часовым отрезкам: переход на летнее
 * время сдвинул бы число на единицу. Пустой или непонятный срок — `null`.
 */
export function daysUntilTerm(termDay: string, now: Date = new Date()): number | null {
  if (!/^\d{4}-\d{2}-\d{2}$/.test(termDay)) {
    return null;
  }
  const today = new Date(now.getFullYear(), now.getMonth(), now.getDate());
  const target = localDate(termDay);
  return Math.round((target.getTime() - today.getTime()) / 86_400_000);
}

/** Срок «через N дней» как день для поля даты; `null`, если число не годится. */
export function termFromDays(days: string, now: Date = new Date()): string | null {
  if (!/^\d{1,4}$/.test(days.trim())) {
    return null;
  }
  const count = Number(days);
  if (count < 1) {
    return null;
  }
  const day = new Date(now.getFullYear(), now.getMonth(), now.getDate());
  day.setDate(day.getDate() + count);
  return dateInput(day);
}

/**
 * Что стоит в поле срока предзаказа, когда оформление открывается.
 *
 * <p>Пустое не годится: оформление одним нажатием — самый частый путь
 * продавца, и пустой срок дал бы сделку без обещания. Ориентир — самая
 * поздняя из ожидаемых дат корзины плюс запас на забор. Если ни у одной
 * позиции дата не названа, подставлять нечего: поле остаётся пустым, а
 * кнопка называет причину.
 */
export function defaultPreorderTerm(expectedDates: (string | null)[]): string {
  const last = latestOf(expectedDates);
  if (last === undefined) {
    return '';
  }
  const latest = localDate(last);
  latest.setDate(latest.getDate() + PREORDER_MARGIN_DAYS);
  return dateInput(latest);
}

/**
 * Предупреждение, когда названный срок раньше ожидаемой даты прихода.
 *
 * <p>Это обещание, которое нельзя выполнить по построению: деталь не успеет
 * приехать. Узнать об этом надо при оформлении, а не при просрочке, когда
 * она уже обещана. Предупреждение, а не запрет: продавец мог договориться
 * с покупателем «если не приедет — снимем», и запретить это значило бы
 * решить за него.
 */
export function preorderTermWarning(
  termDay: string, expectedDates: (string | null)[],
): string | null {
  if (termDay === '') {
    return null;
  }
  const latest = latestOf(expectedDates);
  if (latest === undefined || termDay >= latest) {
    return null;
  }
  return `Срок раньше ожидаемой даты прихода (${dayLabel(latest)}): деталь не успеет приехать, `
    + 'а обещана покупателю';
}

/**
 * Пометка «ожидаемая дата сдвинулась» — слова для всех мест, где продавец
 * видит срок. Одна строка на четыре поверхности: два написания одного
 * сообщения разошлись бы молча.
 */
export function shiftNote(
  deal: { shiftFrom?: string | null; shiftTo?: string | null },
): string | null {
  // `== null`, а не `=== null`: пометку несёт сервер, но ответ, собранный
  // прежней версией (или заглушкой), поля не содержит вовсе — и отсутствие
  // пометки не должно ронять карточку.
  if (deal.shiftFrom == null || deal.shiftTo == null) {
    return null;
  }
  return `Дата прихода сдвинулась: было ${dayLabel(deal.shiftFrom)}, `
    + `стало ${dayLabel(deal.shiftTo)}`;
}

/** Продавец сказал клиенту о сдвиге: пометка на сделке гаснет. */
export function markShiftSeen(dealId: number): Promise<Deal> {
  return request<Deal>(`/api/deals/${dealId}/shift-seen`, { method: 'POST' });
}

/**
 * Заказ, оформленный покупателем на площадке.
 *
 * <p>Заводится руками: продавец видит заказ в кабинете Дрома и переносит его
 * сюда. Ключ к API защищённых сделок Дром выдаёт по запросу; когда он появится,
 * поменяется только то, кто зовёт этот метод.
 *
 * <p>Повтор по тому же номеру не создаёт вторую сделку — сервер вернёт
 * прежнюю с {@code replayed}. Это не ошибка и показывать её как ошибку нельзя:
 * продавец мог завести заказ дважды, и правильный ответ ему — «этот заказ
 * уже заведён, вот он».
 */
export interface OrderResult {
  deal: Deal;
  replayed: boolean;
  /** Чего не хватило на складе. Непусто — товар не зарезервирован. */
  missing: string[];
}

export function receiveOrder(
  marketplace: string,
  orderNo: string,
  /**
   * Клиента у заказа с площадки может не быть: покупателя она не называет,
   * а выдумывать его значит засорять справочник и врать отчёту по клиентам.
   */
  customerId: number | null,
  lines: BasketLine[],
  replyDeadline: string | null,
  deliveryNote: string,
  services: ServiceLine[] = [],
  dealSourceId: number | null = null,
): Promise<OrderResult> {
  return request<OrderResult>('/api/deals/orders', {
    method: 'POST',
    body: {
      marketplace,
      orderNo,
      customerId,
      dealSourceId,
      replyDeadline,
      deliveryNote: deliveryNote === '' ? null : deliveryNote,
      items: lines.map((line) => ({
        partId: line.row.partId,
        quantity: line.quantity,
        price: line.price === '' ? null : line.price,
        warehouseId: line.row.warehouseId,
      })),
      services: servicesBody(services),
    },
  });
}

/** Заказы площадок, по которым продавец ещё не ответил. Горящие сверху. */
export function ordersAwaitingReply(): Promise<Deal[]> {
  return request<Deal[]>('/api/deals/orders/awaiting-reply');
}

export function acceptOrder(dealId: number): Promise<Deal> {
  return request<Deal>(`/api/deals/orders/${dealId}/accept`, { method: 'POST' });
}

/**
 * Сколько осталось до срока ответа площадке.
 *
 * <p>Отдельная функция, потому что показывать надо не дату, а остаток: «до
 * 4 авг» продавец сопоставит с сегодняшним числом сам и ошибётся, а «осталось
 * 2 часа» не требует считать. Отрицательное — срок уже прошёл, и деньги
 * покупателю площадка, скорее всего, вернула.
 */
export function hoursUntilDeadline(deal: Deal, now: number = Date.now()): number | null {
  if (!deal.replyDeadline) {
    return null;
  }
  return (new Date(deal.replyDeadline).getTime() - now) / 3_600_000;
}

/**
 * Итого по корзине — то же число, что посчитает сервер.
 *
 * <p>Услуги входят: продавец называет клиенту одну сумму, и она обязана
 * совпасть с той, что окажется в документе, — иначе разговор про доставку
 * начнётся после оплаты.
 */
export function basketTotal(lines: BasketLine[], services: ServiceLine[] = []): number {
  const goods = lines.reduce((sum, line) => sum + Number(line.price || 0) * line.quantity, 0);
  const work = services.reduce((sum, s) => sum + Number(s.price || 0), 0);
  return goods + work;
}

/**
 * Сколько ещё можно положить в корзину.
 *
 * <p>Свободный остаток минус уже отложенное в этой же корзине: сервер
 * отклонит перебор, но узнать об этом в момент нажатия лучше, чем при
 * оформлении, когда клиент уже ждёт на линии.
 */
export function roomFor(row: StockRow, lines: BasketLine[]): number {
  const taken = lines
    .filter((line) => line.row.partId === row.partId && line.row.warehouseId === row.warehouseId)
    .reduce((sum, line) => sum + line.quantity, 0);
  return Math.max(0, Number(row.qtyAvailable) - taken);
}

/**
 * Лицевой счёт клиента: остаток и журнал операций.
 *
 * <p>Переплата ложится на него сама, а увидеть её продавцу было негде —
 * и при следующем приезде про свою тысячу помнил только клиент.
 */
export interface AccountEntry {
  id: number;
  entryType: string;
  amount: number;
  signedAmount: number;
  comment: string | null;
  createdAt: string;
  /** Номер сделки; пусто — движение к сделке не относится (пополнение, выдача, правка). */
  dealNumber: number | null;
  /** Кто сделал движение; пусто — движение сделал фоновый процесс. */
  authorName: string | null;
}

export interface CustomerAccount {
  customerId: number;
  balance: number;
  entries: AccountEntry[];
}

export function accountOf(customerId: number): Promise<CustomerAccount> {
  return request<CustomerAccount>(`/api/customers/${customerId}/account`);
}

/**
 * Зачёт с лицевого счёта в оплату сделки.
 *
 * <p>Отдельно от обычной оплаты: платежа в кассу не создаётся — деньги
 * получены раньше, тогда же записан приход. Второй платёж задвоил бы выручку.
 */
export function payDealFromAccount(dealId: number, amount: string): Promise<unknown> {
  return request(`/api/deals/${dealId}/payments/from-account`, {
    method: 'POST',
    body: { amount },
  });
}

/**
 * Выдача со счёта наличными.
 *
 * <p>В отличие от зачёта создаёт расход в кассе: там деньги остаются у нас
 * и меняют назначение, здесь уходят клиенту.
 */
export function withdrawFromAccount(
  customerId: number, amount: string, paymentSourceId: number | null = null,
): Promise<unknown> {
  return request(`/api/customers/${customerId}/account/withdraw`, {
    method: 'POST',
    body: { amount, paymentSourceId },
  });
}

/** Пополнение счёта: клиент оставил деньги авансом. */
export function topUpAccount(
  customerId: number, amount: string, paymentSourceId: number | null = null,
): Promise<unknown> {
  return request(`/api/customers/${customerId}/account/top-up`, {
    method: 'POST',
    body: { amount, paymentSourceId },
  });
}

/**
 * Ручная правка остатка — со знаком и с обязательной причиной.
 *
 * <p>Только для того, что случилось вне системы: деньги приняли мимо кассы,
 * старый долг простили, при переезде остаток приехал не тем. Расхождения,
 * растущие из самой системы, лечатся в ней.
 */
export function correctAccount(
  customerId: number, amount: string, reason: string,
): Promise<unknown> {
  return request(`/api/customers/${customerId}/account/correct`, {
    method: 'POST',
    body: { amount, reason },
  });
}
