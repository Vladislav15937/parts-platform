import { request } from '../api/client';
import type { PartDonor } from '../inventory/catalog';

/**
 * Машины арендатора целиком — в отличие от справочника приёмки, который
 * отдаёт только те, с которых можно снимать: в разборе и разобранные.
 * Купленной и той, что в пути, там нет.
 *
 * <p>Заведённая машина обязана быть видна тому, кто её завёл. Пока списка
 * не было, купленная машина исчезала из системы до тех пор, пока кто-то
 * не поставит её в разбор запросом к API: на приёмке её нет, на экране
 * машин её нет, и понять это по интерфейсу нельзя.
 */
export interface DonorEntry {
  id: number;
  /** Номер, которым машину зовёт клиент, а не наш внутренний. */
  code: string;
  brand: string | null;
  model: string | null;
  year: number | null;
  vin: string | null;
  previewUrl?: string | null;
  status: DonorStatus;
  note: string | null;
  /** Где машина стоит: ряд, площадка, бокс. Свободный текст владельца. */
  location: string | null;
}

export type DonorStatus = 'PURCHASED' | 'DISMANTLING' | 'DISMANTLED' | 'SCRAPPED';

const STATUS_TITLES: Record<string, string> = {
  PURCHASED: 'куплена',
  DISMANTLING: 'в разборе',
  DISMANTLED: 'разобрана',
  SCRAPPED: 'сдана в лом',
};

export function statusTitle(status: string): string {
  return STATUS_TITLES[status] ?? status;
}

/**
 * То немногое, чем машина подписана в списке. Общее для списка машин
 * и справочника приёмки: две подписи разошлись бы на первой же правке.
 */
export interface DonorLabel {
  code: string;
  note: string | null;
  brand: string | null;
  model: string | null;
  year: number | null;
}

/**
 * Как машину называет владелец.
 *
 * <p>Марки, модели и года мало: у переехавшего клиента 200 машин из 442
 * совпадают по этой тройке, и выбирать между четырьмя «Toyota Camry 2007»
 * нечем. Ошибка тут не косметическая — деталь уедет с чужой применимостью,
 * то есть покупателю, которому не подойдёт, а затраты лягут на чужую машину.
 * Различают их номер клиента («350») и его же заметка («ACV40 2AZFE»,
 * «Синий маркер!!!»).
 *
 * <p>Начало заметки отбрасывается, если оно повторяет марку с моделью:
 * перенос складывает заметку как «Toyota Camry ACV40 2AZFE», и в строке
 * это выглядит заиканием, за которым теряется само отличие.
 */
export function donorTitle(donor: DonorLabel): string {
  const vehicle = [donor.brand, donor.model, donor.year].filter(Boolean).join(' ');
  return [donor.code, vehicle, noteTail(donor.note, [donor.brand, donor.model])]
    .filter((part) => part !== null && part !== '')
    .join(' · ');
}

function noteTail(note: string | null, prefix: (string | null)[]): string {
  let rest = (note ?? '').trim();
  for (const word of prefix) {
    if (word !== null && rest.toLowerCase().startsWith(word.toLowerCase())) {
      rest = rest.slice(word.length).trim();
    }
  }
  return rest;
}

export function listDonors(): Promise<DonorEntry[]> {
  return request<DonorEntry[]>('/api/intake/donors');
}

/**
 * Машина попадает в приёмку, только когда поставлена в разбор: деталь,
 * снятая с машины, которую ещё везут, — ошибка выбора, а не работа.
 */
export function startDismantling(id: number): Promise<unknown> {
  return request<unknown>(`/api/intake/donors/${id}/dismantling`, { method: 'POST' });
}

/**
 * Заводит поставку — партию, к которой привязывают машины и детали.
 *
 * <p>Эндпоинт был написан с самого начала, и звать его было некому: список
 * поставок приезжал справочником, а новую завести было нельзя ниоткуда.
 * Следующий пришедший контейнер записать было не на что — приёмщик выбрал бы
 * «не указана», и связь детали с партией потерялась бы навсегда.
 */
export function registerSupply(
  number: string,
  kind: string,
  supplierName: string | null,
): Promise<{ id: number; number: string }> {
  return request<{ id: number; number: string }>('/api/intake/supplies', {
    method: 'POST',
    body: { number, kind, supplierName },
  });
}

/**
 * Переставляет машину: «где она стоит».
 *
 * <p><b>Зачем.</b> `POST /api/intake/donors/{id}/location` написан с самого
 * начала, поле приезжало в карточку — а звать этот путь было некому, и
 * показывать значение тоже негде. На площадке с полусотней машин «где она
 * стоит» это единственный способ её найти, и держалось оно в голове того,
 * кто её ставил. Найдено перебором эндпоинтов против того, что зовёт
 * фронтенд (`tools/endpoint-coverage.py`).
 *
 * <p>Пустая строка законна: машину увезли, и «неизвестно где» честнее
 * прежнего ряда, которого там уже нет.
 */
export function moveDonor(id: number, location: string): Promise<unknown> {
  return request<unknown>(
    `/api/intake/donors/${id}/location?location=${encodeURIComponent(location)}`,
    { method: 'POST' },
  );
}

/**
 * Отмечает, что партия приехала.
 *
 * <p>Дата приходит явно, а не подставляется сервером. Он умеет и без неё —
 * тогда встанет сегодняшняя, — но контейнер отмечают и задним числом,
 * а подставленное молча значение читается как факт: приёмщик его не видит
 * и не оспаривает. На экране оно стоит в поле перед нажатием.
 */
export function markSupplyArrived(id: number, on: string): Promise<unknown> {
  return request<unknown>(`/api/intake/supplies/${id}/arrived?on=${on}`, { method: 'POST' });
}

/**
 * Машины, пришедшие этой партией: «что было в контейнере».
 *
 * <p>Отдаёт тот же список, что и экран машин, — с номером клиента, маркой
 * и заметкой. Прежде этот путь возвращал внутренний код, которого владелец
 * никогда не видел: столбец шестнадцатеричных знаков вместо «350 · Toyota
 * Camry 2007». Ровно на этом краснел отчёт окупаемости.
 */
export function donorsOfSupply(id: number): Promise<DonorEntry[]> {
  return request<DonorEntry[]>(`/api/intake/supplies/${id}/donors`);
}

/** Сколько документов и на какую закупочную сумму. */
export interface ReceiptCount {
  count: number;
  amount: number;
}

/**
 * Итоги поставки (задача 0375): как отработал контейнер — три блока окна
 * поставки у ориентира. Штуки считаются по журналу движений, сумма
 * поступлений — закупочная; удалённые поступления не входят ни в одну строку.
 */
export interface SupplySummary {
  receipts: { drafts: ReceiptCount; done: ReceiptCount; cancelled: ReceiptCount; total: ReceiptCount };
  goods: { remaining: number; sold: number; writtenOff: number; total: number };
  donors: { count: number; cost: number };
}

export function supplySummary(id: number): Promise<SupplySummary> {
  return request<SupplySummary>(`/api/intake/supplies/${id}/summary`);
}

/**
 * Позиция, заведённая владельцем заранее по ожидаемой поставке
 * (задача 0170): товар, которого ещё нет на складе, но по которому уже
 * можно отложить деталь под клиента.
 *
 * @param quantity   обещано по поставке
 * @param received   уже принято на склад по этой позиции
 * @param preordered отложено под клиентов, но не принято
 */
export interface ExpectedPartEntry {
  id: number;
  number: number;
  title: string;
  /** Состояние кодом (задача 0318); слово ставит экран. */
  condition?: string | null;
  quantity: number;
  price: number;
  received: number;
  preordered: number;
}

/** Ожидаемые позиции поставки. Владелец. */
export function expectedPartsOf(supplyId: number): Promise<ExpectedPartEntry[]> {
  return request<ExpectedPartEntry[]>(`/api/intake/supplies/${supplyId}/expected-parts`);
}

/**
 * Заводит товар по ожидаемой поставке: вид детали, машина, цена, количество.
 * Отвечает списком позиций поставки целиком — экран показывает его после
 * заведения, и второй запрос был бы ожиданием, пока владелец набирает
 * следующую позицию.
 */
export function addExpectedPart(
  supplyId: number,
  body: {
    rawName: string;
    donorId: number | null;
    quantity: number;
    price: number;
    /**
     * Состояние кодом; `null` — «Не указано», позиция без состояния
     * (задача 0322). Форма предлагает «б/у».
     */
    condition: string | null;
    /** Ключ запроса: тот же при повторе, новый на следующую позицию. */
    requestId: string;
  },
): Promise<ExpectedPartEntry[]> {
  return request<ExpectedPartEntry[]>(`/api/intake/supplies/${supplyId}/expected-parts`, {
    method: 'POST',
    body,
  });
}

/**
 * Назначает или сдвигает ожидаемую дату поставки. Срок резерва открытых
 * предзаказов едет за ней, а продавцам на сделках остаётся пометка.
 */
export function setExpectedOn(supplyId: number, expectedOn: string): Promise<unknown> {
  return request<unknown>(`/api/intake/supplies/${supplyId}/expected-on`, {
    method: 'PUT',
    body: { expectedOn },
  });
}

/**
 * Значения формы машины (задача 0364) — кодами, как их принимает сервер.
 *
 * <p>Один тип на ответ и на запрос: форма правки отправляет ровно то, что
 * получила, с правками, — и то, чего человек не трогал (марка, поставка),
 * уезжает тем, что лежало.
 */
export interface DonorFields {
  brandId: number | null;
  modelId: number | null;
  generationId: number | null;
  year: number | null;
  bodyCode: string | null;
  engineCode: string | null;
  steering: string | null;
  transmissionType: string | null;
  transmissionModel: string | null;
  driveType: string | null;
  color: string | null;
  equipmentCode: string | null;
  vin: string | null;
  mileageKm: number | null;
  supplyId: number | null;
  /** «Заметка (для вас)»: видит только компания, в объявление не идёт. */
  note: string | null;
  /**
   * Номер донора (задача 0364) — тот, которым машину зовёт клиент. В правке
   * `null` — «не менять»: снять номер у машины нельзя.
   */
  number: number | null;
  /** Рестайлинг свободным текстом («1 рест.»): справочник его не знает. */
  restyling: string | null;
  /** Только в запросе: какое поколение видела форма, когда ввели слово. */
  restylingContext?: { generationId: number | null };
  /** «Описание (для клиента)» — текст для объявления. */
  clientDescription: string | null;
  videoUrl: string | null;
  /** Статус из списка компании; `null` — не задан. */
  statusId: number | null;
}

/** Карточка машины: словами для показа и кодами для правки. */
export interface DonorDetails {
  card: PartDonor;
  form: DonorFields;
  /** Сумма покупок; отсутствует без donor.costs. */
  purchaseCost?: number | null;
}

export function donorCard(id: number): Promise<DonorDetails> {
  return request<DonorDetails>(`/api/intake/donors/${id}`);
}

/**
 * Ответ правки: карточка, форма и сколько позиций машины переименовано
 * (задача 0383) — исправленный год или кузов доходит до названий её деталей.
 */
export interface DonorSaved extends DonorDetails {
  renamed: number;
}

/** Правка «карандашом»: форма целиком, пустое поле — «очищено». */
export function updateDonor(id: number, form: DonorFields): Promise<DonorSaved> {
  return request<DonorSaved>(`/api/intake/donors/${id}`, { method: 'PUT', body: form });
}

/**
 * Что сказать после правки машины. Число — затем, чтобы человек знал, что
 * исправленный год потянул за собой названия деталей; ноль про позиции
 * не говорит ничего. Слова — решение задачи 0383, а не ориентира.
 * Ответ прежней сборки числа не несёт — тогда тоже без слов про позиции.
 */
export function donorSavedMessage(saved: { renamed?: number | null }): string {
  const renamed = saved.renamed ?? 0;
  return renamed > 0
    ? `Машина исправлена; переименовано позиций: ${renamed}`
    : 'Машина исправлена.';
}

export interface DonorOption {
  code: string;
  title: string;
}

/**
 * Руль, КПП и привод словами — с сервера, а не копией на экране: слова
 * значений живут одним словарём (`ValueWords`), и копии их уже расходились.
 */
export interface DonorVocabulary {
  steering: DonorOption[];
  transmission: DonorOption[];
  drive: DonorOption[];
  /** Статусы машины из списка компании; код — номер статуса строкой. */
  statuses: DonorOption[];
}

export async function donorVocabulary(): Promise<DonorVocabulary> {
  // Ответ — обещание, а не гарантия: без списка форма машины не должна
  // падать целиком, выбор просто останется пустым.
  const words = await request<Partial<DonorVocabulary> | null>('/api/intake/donor-vocabulary');
  const list = (value: unknown): DonorOption[] => (Array.isArray(value) ? value : []);
  return {
    steering: list(words?.steering),
    transmission: list(words?.transmission),
    drive: list(words?.drive),
    statuses: list(words?.statuses),
  };
}

/**
 * Какой номер подставить в форму новой машины: наибольший плюс один,
 * а не очередное значение нумерации — вписанный руками или перенесённый
 * с Bazon номер нумерацию не двигает (задача 0364). Подсмотр, а не выдача:
 * форма шлёт номер, только если человек его изменил.
 */
export async function nextDonorNumber(): Promise<number> {
  const found = await request<{ number?: unknown } | null>('/api/intake/donors/next-number');
  // Ответ — обещание, а не гарантия: без числа поле останется пустым,
  // а не покажет «undefined».
  if (typeof found?.number !== 'number') throw new Error('номер не пришёл');
  return found.number;
}

/** Строка списка «Статусы машин» в настройках. */
export interface DonorStatusEntry {
  id: number;
  name: string;
  /** У скольких машин выбран — удалить можно только невыбранный. */
  donors: number;
}

export function listDonorStatuses(): Promise<DonorStatusEntry[]> {
  return request<DonorStatusEntry[]>('/api/intake/donor-statuses');
}

export function addDonorStatus(name: string): Promise<DonorStatusEntry[]> {
  return request<DonorStatusEntry[]>('/api/intake/donor-statuses', {
    method: 'POST', body: { name },
  });
}

export function renameDonorStatus(id: number, name: string): Promise<DonorStatusEntry[]> {
  return request<DonorStatusEntry[]>(`/api/intake/donor-statuses/${id}`, {
    method: 'PUT', body: { name },
  });
}

export function removeDonorStatus(id: number): Promise<DonorStatusEntry[]> {
  return request<DonorStatusEntry[]>(`/api/intake/donor-statuses/${id}`, {
    method: 'DELETE',
  });
}

/** Сдвиг на одно место; ответом приходит сохранённый порядок списка. */
export function moveDonorStatus(id: number, direction: 'UP' | 'DOWN'): Promise<DonorStatusEntry[]> {
  return request<DonorStatusEntry[]>(`/api/intake/donor-statuses/${id}/move`, {
    method: 'POST', body: { direction },
  });
}
