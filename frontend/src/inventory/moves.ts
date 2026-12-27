import { titleWithCondition } from './catalog';
import { request } from '../api/client';

/**
 * Журнал перевозок между складами.
 *
 * <p>Список — по документам, а не по строкам: у переехавшего клиента
 * документ на семьдесят позиций, и построчный отчёт ориентира удобен
 * для выгрузки в таблицу и неудобен для чтения. Состав документа читается
 * отдельным запросом, по нажатию на строку.
 */
export interface MoveDocument {
  id: number;
  number: number;
  createdAt: string;
  fromWarehouse: string;
  toWarehouse: string;
  lines: number;
  note: string | null;
  /** Пусто у переноса из прежней системы — там вошедшего нет и быть не может. */
  author: string | null;
  /**
   * Удалённый документ остаётся в журнале с отметкой (задача 0367).
   * Необязательные — ответ прежней версии их не несёт.
   */
  deletedAt?: string | null;
  deletedBy?: string | null;
  /** Может ли вошедший удалить документ: признак ставит сервер по своему праву. */
  deletable?: boolean;
  /** Право, которого не хватает на удаление: «Удалить» погашена с причиной (0044). */
  deleteNeeds?: string | null;
}

export interface MoveLine {
  wheel?: boolean;
  partId: number;
  /** Порядковый номер позиции — им называют увезённое вслух (задача 0168). */
  number: number;
  publicCode: string;
  title: string;
  /** Состояние кодом (задача 0318); слово ставит экран. */
  condition?: string | null;
  /**
   * Основной номер производителя, как хранится (задача 0329); основного нет —
   * пусто. Необязательное: ответ прежней версии и кэш телефона его не несут.
   */
  primaryOem?: string | null;
  qty: number;
}

export function loadMoveJournal(): Promise<MoveDocument[]> {
  return request<MoveDocument[]>('/api/stock/moves');
}

/** Состав документа — только по нажатию: список журнала от него не тяжелеет. */
export function loadMoveLines(documentId: number): Promise<MoveLine[]> {
  return request<MoveLine[]>(`/api/stock/moves/${documentId}/lines`);
}

/** Складское название 0336 уже несёт «(б/у)». У контрактной та же
 * пометка, поэтому её точное состояние обязательно оставляем. */
export function moveTitle(title: string, condition?: string | null) {
  return condition === 'USED' && /(?:^|\s)\(б\/у\)(?:$|\s)/iu.test(title)
    ? title : titleWithCondition(title, condition);
}
