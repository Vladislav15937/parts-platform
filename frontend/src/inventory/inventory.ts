import { request } from '../api/client';
import { get, put, update, STORE_INVENTORY } from '../storage/db';
import { normalizeCode } from '../scan/codes';
import { titleWithCondition } from './catalog';

/**
 * Инвентаризация с телефона.
 *
 * <p><b>Лист обхода скачивается целиком при открытии сессии.</b> Склад
 * на разборке — от трёх до пятидесяти тысяч позиций, это несколько мегабайт,
 * и качать их по мере обхода нельзя: полки стоят в ангаре, где связи нет,
 * и кладовщик упрётся в пустой экран ровно там, где работает. Открывают
 * сессию за столом, туда же и качают.
 *
 * <p><b>Подсчёты уходят по одному, а не пачкой.</b> В отличие от приёмки:
 * между позициями проходят минуты, обход длится часами, и терять его целиком
 * из-за одного отказа нельзя. Приёмка же собирается за минуты, и там пачка
 * означает одну повторяемую операцию вместо тридцати.
 */

export interface InventorySelection {
  mode: 'LOCATION' | 'PARTS' | 'WHEELS';
  zone?: number;
  row?: number;
  section?: number;
  shelf?: number;
  partNameId?: number;
  sideFr?: string;
  sideLr?: string;
  wheelKind?: string;
  description?: string;
}

/** Старый одиночный лист и его очередь сохраняют прежний ключ без склада. */
export function lineKey(line: { partId: number; warehouseId?: number | null | undefined }): string {
  return line.warehouseId == null ? String(line.partId) : `${line.partId}:${line.warehouseId}`;
}

export interface InventoryLine {
  warehouseId?: number | null;
  warehouseName?: string | null;
  partId: number;
  /** Порядковый номер позиции — им кладовщик называет деталь вслух. */
  number: number;
  title: string;
  /**
   * Состояние кодом (задача 0318); слово ставит `ConditionWord`. Кладовщик ищет
   * на полке конкретную деталь, а «Фара…» новая и б/у лежат рядом.
   * Необязательное: лист обхода, скачанный до правки, лежит в телефоне без него.
   */
  condition?: string | null;
  /**
   * Основной номер производителя, как хранится (задача 0329); основного нет —
   * пусто. Необязательное: ответ прежней версии и кэш телефона его не несут.
   */
  primaryOem?: string | null;
  cellId: number | null;
  cellCode: string | null;
  /** Архивное состояние на момент последней загрузки строки. */
  archived?: boolean;
  qtyExpected: string;
  /** Пусто — до полки не дошли. Это не то же самое, что «не нашли». */
  qtyCounted: string | null;
}

/**
 * Подпись подсчёта в очереди отправки: «Фара левая · б/у · 2 шт».
 *
 * <p>Со словом состояния (задача 0318): запись, ушедшая в «требует внимания»,
 * обязана назвать ту же деталь, что и строка листа обхода, — а «Фара левая»
 * новая и б/у лежат рядом. Пометку в наименовании, которая это говорила,
 * снимают (0315, 0316).
 */
export function countLabel(line: InventoryLine, qty: string): string {
  return `${titleWithCondition(line.title, line.condition)}${line.warehouseName == null ? '' : ` · ${line.warehouseName}`} · ${qty} шт`;
}

/**
 * Статус пересчёта — ровно те четыре значения, что живут в базе и в Java
 * ({@code InventorySession.SessionStatus}, ограничение
 * `inventory_session_status_ck`).
 *
 * <p>Тип, а не `string`: пока статус был строкой, показ его человеку
 * приходилось страховать запасным `?? session.status`, то есть внутренним
 * написанием «COUNTED» вместо «Подсчёт завершён». С union'ом
 * {@link SESSION_STATUS_LABEL} покрывает все случаи, и запасной путь
 * не нужен вовсе — а новый статус, если он появится, уронит сборку здесь,
 * а не покажет своё имя кладовщику.
 */
export type SessionStatus = 'OPEN' | 'COUNTED' | 'APPLIED' | 'CANCELLED';

export interface InventorySession {
  id: number;
  warehouseId: number | null;
  status: SessionStatus;
  startedAt: string;
  lines: number;
  counted: number;
  /**
   * Комментарий сводящего расхождения или `null`. Пустой строки не бывает —
   * сервер её стирает.
   */
  note: string | null;
  /**
   * Комментарий того, кто ходил по полкам, или `null` (задача 0169).
   * Отдельное поле: пиши оба в одно, второй затирал бы первого.
   *
   * <p>Необязательное в типе намеренно: лист обхода, скачанный до этой
   * правки, лежит в IndexedDB без поля, и тип обязан это признать.
   */
  counterNote?: string | null;
}

/**
 * Строка списка пересчётов — журнал, а не поиск по складу.
 *
 * <p>До этого закрытый пересчёт нельзя было найти вовсе: экран умел искать
 * только открытую сессию по складу, а журнал склада на пересчёт ссылается
 * («Пересчёт №4») и после проведения, и после отмены.
 */
export interface SessionSummary {
  id: number;
  warehouseId: number | null;
  warehouseName: string;
  /** Склад и ячейка словами: «Основной · A-01-03» или «Основной · весь склад». */
  selection: string;
  status: SessionStatus;
  startedAt: string;
  appliedAt: string | null;
  lines: number;
  counted: number;
  /**
   * Комментарий сводящего расхождения — то, ради чего в журнал заходят:
   * «83619 не найден», «Не сканировали». `null` — не писали вовсе.
   */
  note: string | null;
  /** Комментарий ходившего по полкам (задача 0169); `null` — не писал. */
  counterNote: string | null;
}

/**
 * Пункты воронки слева, в порядке, заданном задачей, и статусы, которые
 * каждый накрывает.
 *
 * <p><b>«Выполненные» — это и «Подсчёт завершён», и «Выполнен».</b> Нормально
 * закрытый пересчёт всегда `APPLIED`: завершение подсчёта — промежуточный
 * шаг, а не конец. Пока воронка накрывала один `COUNTED`, проведённый
 * документ не попадал ни в одну из трёх — только в «Все пересчёты», — то есть
 * главный вопрос журнала «когда эту полку считали в последний раз и что тогда
 * написали» отвечал пустотой.
 *
 * <p>Группировка живёт здесь, а не на сервере: сервер отбирает по набору
 * статусов, и имена воронок ему знать незачем — иначе два списка разошлись бы
 * на первой правке, как уже расходились белые списки вида товара и свойств
 * колеса.
 */
export const SESSION_FUNNEL = [
  { key: 'OPEN', label: 'В работе', statuses: ['OPEN'] },
  { key: 'DONE', label: 'Выполненные', statuses: ['COUNTED', 'APPLIED'] },
  { key: 'CANCELLED', label: 'Отменённые', statuses: ['CANCELLED'] },
  { key: 'ALL', label: 'Все пересчёты', statuses: [] },
] as const satisfies readonly {
  key: string;
  label: string;
  statuses: readonly SessionStatus[];
}[];

export type SessionFunnelKey = (typeof SESSION_FUNNEL)[number]['key'];

export const SESSION_STATUS_LABEL: Record<SessionStatus, string> = {
  OPEN: 'Идёт подсчёт',
  COUNTED: 'Подсчёт завершён',
  // «Выполнен», как у документа склада в «Движении товара» и у возврата:
  // одно и то же называется одними словами (tasks/0367, решение 9).
  APPLIED: 'Выполнен',
  CANCELLED: 'Отменён',
};

/**
 * Правится ли комментарий: закрытый пересчёт показывает его текстом.
 *
 * <p>То же условие, что на сервере ({@code InventorySession.changeNote}):
 * проведение записало корректировки в журнал, отмена выбросила лист обхода,
 * и приписка задним числом объясняла бы случившееся не тем, что видел
 * писавший. Кнопка, которую сервер отобьёт, хуже отсутствующей.
 */
export function noteEditable(status: SessionStatus): boolean {
  return status !== 'APPLIED' && status !== 'CANCELLED';
}

/**
 * Пишет комментарий к пересчёту.
 *
 * <p>Пустая строка стирает его: сервер приводит её к `NULL`, и «не заполнено»
 * не выдаёт себя за ответ человека.
 */
export function saveSessionNote(sessionId: number, note: string): Promise<InventorySession> {
  return request<InventorySession>(`/api/inventory/sessions/${sessionId}/note`, {
    method: 'POST',
    body: { note },
  });
}

/**
 * Страница журнала: показанные строки и сколько всего в воронке.
 *
 * <p>Общее число едет вместе со страницей — как у витрины склада и вкладки
 * колёс. Подвал считает по нему, а не по длине списка: счётчик, считающий
 * показанное, врёт ровно на то, чего не видно.
 */
export interface SessionPage {
  rows: SessionSummary[];
  total: number;
}

/**
 * Список пересчётов по воронке — «Все пересчёты» шлёт запрос без фильтра,
 * остальные перечисляют свои статусы повтором параметра.
 */
export function listSessions(funnel: SessionFunnelKey): Promise<SessionPage> {
  const chosen = SESSION_FUNNEL.find((f) => f.key === funnel);
  const statuses: readonly SessionStatus[] = chosen?.statuses ?? [];
  const query = statuses.length === 0
    ? ''
    : `?${statuses.map((s) => `status=${s}`).join('&')}`;
  return request<SessionPage>(`/api/inventory/sessions${query}`);
}

/** Одна сессия любого статуса — открывается нажатием на строку списка. */
export function sessionSummary(sessionId: number): Promise<SessionSummary> {
  return request<SessionSummary>(`/api/inventory/sessions/${sessionId}`);
}

/**
 * Сентинел «без адреса» — тот же, что на сервере ({@code InventoryService.NO_CELL}).
 * Настоящие ячейки нумеруются с единицы, поэтому ноль безопасно означает
 * «позиции без ячейки» и не путается с «любая» ({@code undefined}).
 */
export const NO_CELL_ID = 0;

/**
 * Код детали по всему складу сессии, а не только по её выборке.
 *
 * <p>Нужен сканеру детали: лист обхода при выборке по ячейке содержит только
 * её позиции, и без списка кодов всего склада нельзя отличить «деталь лежит
 * в другой ячейке» от «код не найден на этом складе».
 */
export interface WarehouseCode {
  archived?: boolean;
  warehouseId?: number | null;
  warehouseName?: string | null;
  partId: number;
  /**
   * Порядковый номер позиции (задача 0168): отсканированная деталь, которой
   * не было в листе обхода, заводится строкой листа из этой записи — и без
   * номера она оказалась бы единственной строкой, которую нечем назвать
   * вслух тому, кто сводит расхождения.
   */
  number: number;
  title: string;
  /** Состояние кодом: строка «вне списка» заводится из этой записи (задача 0318). */
  condition?: string | null;
  /**
   * Основной номер производителя, как хранится (задача 0329); основного нет —
   * пусто. Необязательное: ответ прежней версии и кэш телефона его не несут.
   */
  primaryOem?: string | null;
  publicCode: string | null;
  barcode: string | null;
  cellId: number | null;
  cellCode: string | null;
}

/**
 * Внесённый подсчёт, ещё не подтверждённый сервером.
 *
 * <p>Момент подсчёта хранится по часам устройства и на сервер как момент
 * не уходит: туда идёт давность. Часы телефона врут смещением — сброшенное
 * устройство приходит из ангара с датой другого года, — а смещение в разности
 * двух своих же отсчётов сокращается.
 */
export interface LocalCount {
  qty: string;
  countedAt: number;
}

const KEY_SESSION = 'session';
const KEY_LINES = 'lines';
const KEY_COUNTS = 'counts';
const KEY_CODES = 'codes';
const KEY_NOTE = 'note';

/**
 * Комментарий ходившего, записанный на этом телефоне.
 *
 * <p>Хранится рядом с листом обхода, а не только в очереди: кладовщик обязан
 * видеть то, что написал (задача 0169, пункт 10), и после перезапуска
 * приложения, и после того, как очередь запись уже отправила и убрала.
 * Привязан к сессии: комментарий к вчерашнему пересчёту под сегодняшним
 * листом был бы неправдой.
 */
export interface LocalNote {
  sessionId: number;
  text: string;
}

/**
 * Открывает инвентаризацию склада — целиком или одной ячейкой. Только
 * онлайн: снимок остатка делает сервер.
 *
 * @param cellId {@code undefined} — «Любая» (весь склад, как раньше);
 *               {@link NO_CELL_ID} — «Без адреса»; иначе — конкретная ячейка
 */
export async function openSession(
  warehouseId: number | null,
  cellId?: number,
  selection?: InventorySelection,
): Promise<InventorySession> {
  const session = await request<InventorySession>('/api/inventory/sessions', {
    method: 'POST',
    body: { warehouseId, cellId, selection },
  });
  await adopt(session);
  return session;
}

/** Подхватывает уже открытую сессию с той же выборкой: обход мог начать другой кладовщик. */
export async function findOpenSession(
  warehouseId: number | null,
  cellId?: number,
  selection?: InventorySelection,
): Promise<InventorySession | null> {
  const query = selectionQuery(warehouseId, cellId, selection);
  const session = await request<InventorySession | undefined>(
    `/api/inventory/sessions/open?${query}`,
  );
  if (session === undefined) {
    return null;
  }
  await adopt(session);
  return session;
}

/** Сколько позиций попадёт в лист обхода при этой выборке — счётчик формы открытия. */
export async function countPositions(
  warehouseId: number | null, cellId?: number, selection?: InventorySelection,
): Promise<number> {
  const result = await request<{ count: number }>(
    `/api/inventory/count?${selectionQuery(warehouseId, cellId, selection)}`,
  );
  if (typeof result.count !== 'number' || !Number.isFinite(result.count) || result.count < 0) {
    throw new Error('Не удалось получить число товаров');
  }
  return result.count;
}

/** Один набор параметров на предпросмотр и точное продолжение. */
function selectionQuery(warehouseId: number | null, cellId?: number, selection?: InventorySelection): string {
  const query = new URLSearchParams();
  if (warehouseId !== null) query.set('warehouseId', String(warehouseId));
  if (cellId !== undefined) query.set('cellId', String(cellId));
  if (selection !== undefined) {
    for (const [key, value] of Object.entries(selection)) {
      if (value !== undefined && key !== 'description') query.set(key, String(value));
    }
  }
  return query.toString();
}

/**
 * Забирает лист обхода и коды всего склада, кладёт локально.
 *
 * <p>Подсчёты при этом сбрасываются: они относились к прежней сессии, и перенос
 * их в новую означал бы зачесть вчерашний обход за сегодняшний.
 *
 * <p>Коды склада — не только выборки сессии — нужны сканеру детали, чтобы
 * отличить «деталь в другой ячейке» от «код не найден», и должны быть
 * под рукой офлайн, поэтому забираются вместе с листом, а не по запросу.
 */
async function adopt(session: InventorySession): Promise<void> {
  const stored = await get<InventorySession>(STORE_INVENTORY, KEY_SESSION);
  const [lines, codes] = await Promise.all([
    linesOfSession(session.id),
    request<WarehouseCode[]>(`/api/inventory/sessions/${session.id}/codes`),
  ]);

  await put(STORE_INVENTORY, session, KEY_SESSION);
  await put(STORE_INVENTORY, lines, KEY_LINES);
  await put(STORE_INVENTORY, codes, KEY_CODES);
  if (stored?.id !== session.id) {
    await put(STORE_INVENTORY, {}, KEY_COUNTS);
    await put(STORE_INVENTORY, undefined, KEY_NOTE);
  }
}

export async function loadLocal(): Promise<{
  session: InventorySession | null;
  lines: InventoryLine[];
  counts: Record<string, LocalCount>;
  codes: WarehouseCode[];
  note: LocalNote | null;
}> {
  const [session, lines, counts, codes, note] = await Promise.all([
    get<InventorySession>(STORE_INVENTORY, KEY_SESSION),
    get<InventoryLine[]>(STORE_INVENTORY, KEY_LINES),
    get<Record<string, LocalCount>>(STORE_INVENTORY, KEY_COUNTS),
    get<WarehouseCode[]>(STORE_INVENTORY, KEY_CODES),
    get<LocalNote>(STORE_INVENTORY, KEY_NOTE),
  ]);
  return {
    session: session ?? null,
    lines: lines ?? [],
    counts: counts ?? {},
    codes: codes ?? [],
    // Запись другой сессии не показывается: она о другом пересчёте.
    note: note !== undefined && note !== null && note.sessionId === session?.id ? note : null,
  };
}

/** Запоминает комментарий ходившего на телефоне — до и после его отправки. */
export async function rememberNote(sessionId: number, text: string): Promise<LocalNote> {
  const note: LocalNote = { sessionId, text };
  await put(STORE_INVENTORY, note, KEY_NOTE);
  return note;
}

/** Запоминает подсчёт локально: экран обязан показывать пройденное сразу. */
export async function rememberCount(partId: number, qty: string, warehouseId?: number | null): Promise<LocalCount> {
  const count: LocalCount = { qty, countedAt: Date.now() };
  await update<Record<string, LocalCount>>(STORE_INVENTORY, KEY_COUNTS, (counts) => ({
    ...counts, [lineKey({ partId, warehouseId })]: count,
  }));
  return count;
}

/**
 * Добавляет локально позицию, которой не было в листе, — найденный сканом
 * излишек («вне списка»).
 *
 * <p>Пишется в тот же список, что и лист обхода, а не только в состояние
 * экрана: иначе перезапуск приложения до ухода очереди на сервер потерял бы
 * строку, а с ней и то, что кладовщик уже прошёл эту деталь сканером.
 */
export async function rememberUnlistedLine(line: InventoryLine): Promise<void> {
  await update<InventoryLine[]>(STORE_INVENTORY, KEY_LINES, (stored) => {
    const lines = stored ?? [];
    return lines.some((l) => lineKey(l) === lineKey(line)) ? lines : [...lines, line];
  });
}

/** Забывает локальную сессию: обход завершён или отменён. */
export async function forgetSession(): Promise<void> {
  await put(STORE_INVENTORY, {}, KEY_COUNTS);
  await put(STORE_INVENTORY, [], KEY_LINES);
  await put(STORE_INVENTORY, [], KEY_CODES);
  await put(STORE_INVENTORY, undefined, KEY_NOTE);
  await put(STORE_INVENTORY, undefined, KEY_SESSION);
}

/**
 * Строки одной ячейки.
 *
 * <p>Позиции без ячейки показываются отдельной группой, а не прячутся:
 * деталь без адреса всё равно лежит на складе и в пересчёт входит.
 */
export function linesOfCell(lines: InventoryLine[], cellId: number | null): InventoryLine[] {
  return lines.filter((line) => line.cellId === cellId);
}

/** Ячейки листа обхода в порядке кодов — маршрут кладовщика. */
export function cellsOf(lines: InventoryLine[]): { id: number | null; code: string }[] {
  const seen = new Map<number | null, string>();
  for (const line of lines) {
    if (!seen.has(line.cellId)) {
      seen.set(line.cellId, line.cellCode ?? 'без ячейки');
    }
  }
  return Array.from(seen, ([id, code]) => ({ id, code })).sort((a, b) =>
    a.code.localeCompare(b.code, 'ru'),
  );
}

/**
 * Три состояния строки пересчёта — три группы и статуса на экране.
 *
 * <p>«Вне списка» узнаётся по учётному нулю ({@code qtyExpected === 0}),
 * а не по отдельному флагу: строку с таким учётом заводит только скан детали,
 * которой не было в снимке при открытии ({@code open()} берёт только позиции
 * с {@code qty > 0}), — обычная строка листа обхода нуля в учёте не имеет
 * никогда.
 */
export type LineStatus = 'unscanned' | 'problem' | 'scanned';

export function statusOf(line: InventoryLine, counts: Record<string, LocalCount>): LineStatus {
  if (Number(line.qtyExpected) === 0) {
    return 'problem';
  }
  return counts[lineKey(line)] === undefined ? 'unscanned' : 'scanned';
}

/**
 * Разбирает скан штрихкода детали против кодов всего склада сессии.
 *
 * <p>Ищет и по коду товара (наши этикетки), и по владельческому штрихкоду
 * (этикетка производителя): на разборке нет единого источника, и продавец
 * либо кладовщик читает то, что наклеено на детали. Совпавшая деталь,
 * которой нет среди строк текущей выборки, — «вне списка», а не «неизвестно»:
 * она лежит на этом же складе, просто в другом месте.
 */
export type PartScanMatch =
  | { kind: 'listed'; partId: number; warehouseId?: number | null }
  | { kind: 'choose-warehouse' }
  | { kind: 'unlisted'; code: WarehouseCode }
  | { kind: 'not-found' };

export function resolvePartScan(
  codes: WarehouseCode[],
  lines: InventoryLine[],
  text: string,
  warehouseId?: number,
): PartScanMatch {
  const scanned = normalizeCode(text);
  if (scanned === '') {
    return { kind: 'not-found' };
  }
  // Этикетка с задачи 0366 кодирует номер товара, а прежние этикетки —
  // публичный код; на складе висят обе, и сканер находит по любой.
  // Номер спрашивается первым: его печатаем теперь мы, а штрихкод владельца
  // из цифр, совпавший с чужим номером, — случай его ввода, а не этикетки.
  const inWarehouse = warehouseId === undefined ? codes : codes.filter((c) => c.warehouseId === warehouseId);
  const byNumber = inWarehouse.filter((c) => String(c.number) === scanned);
  const candidates = byNumber.length > 0 ? byNumber : inWarehouse.filter((c) =>
    (c.publicCode !== null && normalizeCode(c.publicCode) === scanned)
    || (c.barcode !== null && normalizeCode(c.barcode) === scanned));
  if (new Set(candidates.map((c) => c.warehouseId)).size > 1) return { kind: 'choose-warehouse' };
  const found =
    inWarehouse.find((c) => String(c.number) === scanned)
    ?? inWarehouse.find(
      (c) =>
        (c.publicCode !== null && normalizeCode(c.publicCode) === scanned) ||
        (c.barcode !== null && normalizeCode(c.barcode) === scanned),
    );
  if (found === undefined) {
    return { kind: 'not-found' };
  }
  return lines.some((line) => lineKey(line) === lineKey(found))
    ? { kind: 'listed', partId: found.partId, ...(found.warehouseId == null ? {} : { warehouseId: found.warehouseId }) }
    : { kind: 'unlisted', code: found };
}

/**
 * Сведение расхождений — не с телефона.
 *
 * <p>Кладовщик обходит полки, а завершает пересчёт и проводит его тот, кто
 * отвечает за склад: списанная недостача — это убыток. До появления этих
 * вызовов завершить и провести можно было только запросом к API, то есть
 * с разработчиком.
 */
export interface Discrepancy {
  warehouseId?: number | null;
  warehouseName?: string | null;
  partId: number;
  /** Порядковый номер позиции: публичного кода в расхождениях нет вовсе. */
  number: number | null;
  title: string | null;
  /** Состояние кодом (задача 0318); слово ставит экран. */
  condition?: string | null;
  /**
   * Основной номер производителя, как хранится (задача 0329); основного нет —
   * пусто. Необязательное: ответ прежней версии и кэш телефона его не несут.
   */
  primaryOem?: string | null;
  /** Текущий архивный признак при загрузке, не состояние на дату подсчёта. */
  archived?: boolean;
  qtyExpectedAtOpen: number;
  qtyExpectedAtCount: number;
  qtyCounted: number;
  delta: number;
  shortage: boolean;
  /** Проведена ли строка: расхождение считается на момент подсчёта и после
   *  проведения никуда не девается. */
  applied: boolean;
}

export interface Applied {
  sessionId: number;
  adjusted: number;
  /** Что не проведено: недостача по детали, которую держит резерв. */
  blocked: string[];
}

export function finishCounting(sessionId: number): Promise<InventorySession> {
  return request<InventorySession>(`/api/inventory/sessions/${sessionId}/finish`, {
    method: 'POST',
  });
}

export function discrepanciesOf(sessionId: number): Promise<Discrepancy[]> {
  return request<Discrepancy[]>(`/api/inventory/sessions/${sessionId}/discrepancies`);
}

export function applySession(sessionId: number): Promise<Applied> {
  return request<Applied>(`/api/inventory/sessions/${sessionId}/apply`, { method: 'POST' });
}

/**
 * Отменяет сессию, не трогая склад.
 *
 * <p>Единственный выход из ошибочно открытой инвентаризации: вторую на том же
 * складе открыть нельзя — две дадут двойную корректировку, — и кладовщик,
 * выбравший не тот склад, запирал пересчёт на нём насовсем.
 */
export function cancelSession(sessionId: number): Promise<InventorySession> {
  return request<InventorySession>(`/api/inventory/sessions/${sessionId}/cancel`, {
    method: 'POST',
  });
}

/** Лист обхода. Зовёт его adopt — он выше по файлу, объявление поднимается. */
export function linesOfSession(sessionId: number): Promise<InventoryLine[]> {
  return request<InventoryLine[]>(`/api/inventory/sessions/${sessionId}/lines`);
}
