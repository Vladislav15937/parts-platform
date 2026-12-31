import { Fragment, useEffect, useState } from 'react';

import { ApiError } from '../api/client';
import {
  donorsOfSupply,
  donorTitle,
  markSupplyArrived,
  statusTitle,
  type DonorEntry,
} from '../intake/donors';
import type { SupplyRef } from '../reference/reference';
import { plural } from '../ui/plural';
import { useMounted } from '../ui/useMounted';
import { ExpectedGoods } from './ExpectedGoods';
import { SupplySummaryBlock } from './SupplySummaryBlock';

/**
 * Поставки: что заведено, что уже приехало и какие машины пришли партией.
 *
 * <p><b>Зачем.</b> Завести поставку экран умел, а дальше она была тупиком:
 * отметить приход было нечем — `POST /api/intake/supplies/{id}/arrived`
 * не звала ни одна строка фронтенда, — а «какие машины пришли этой партией»
 * (`GET /api/intake/supplies/{id}/donors`) нельзя было спросить вовсе.
 * При том что по партии и разбирают, что из контейнера ещё не продано:
 * ради этого вопроса поставки и заведены. Оба пути написаны с самого начала
 * и покрыты тестами — то есть выглядели работающей возможностью.
 *
 * <p>Здесь же, где поставку заводят и выбирают: контейнер и машины приходят
 * вместе, и занимается ими один человек за один заход.
 */
interface Props {
  supplies: SupplyRef[];
  revision?: number;
  online: boolean;
  /** Поставка изменилась: справочник приёмки надо перечитать. */
  onChanged: () => void;
  /**
   * Может ли вошедший заводить ожидаемый товар. Только владелец (решение
   * владельца продукта 29.09.2026) — и тот же запрет стоит на сервере.
   */
  canExpect?: boolean;
}

/**
 * Виды и состояния — словами.
 *
 * <p>«CONTAINER» и «EXPECTED» на экране это внутреннее представление, ровно
 * то, чего избегает выгрузка витрины, где стороны пишутся «Задн.» и «Лев.».
 */
const KINDS: Record<string, string> = {
  // Слово в слово с SupplyKinds на сервере: подпись «Поставка №5» собирают
  // и там (витрина, колёса, история, карточка машины), и здесь. Стережёт
  // WordingConsistencyTest — до него сервер звал OTHER «Поставкой»,
  // а форма заведения «Прочим».
  CONTAINER: 'Контейнер',
  PURCHASE: 'Закупка',
  OTHER: 'Поставка',
};

export function supplyLabel(supply: Pick<SupplyRef, 'kind' | 'number'>): string {
  const kind = KINDS[supply.kind] ?? supply.kind;
  return supply.number?.trim() ? `${kind} №${supply.number}` : kind;
}

export function supplyOptionName(supply: SupplyRef): string {
  return `${supplyLabel(supply)} · ${supply.supplierName ?? 'без поставщика'}`;
}

const STATUSES: Record<string, string> = {
  EXPECTED: 'ожидается',
  IN_TRANSIT: 'в пути',
  ARRIVED: 'приехала',
  CLOSED: 'закрыта',
};

/** Состояние поставки словом — тем же словарём, что в списке поставок (журнал, задача 0325). */
export function supplyStatusTitle(status: string): string {
  return STATUSES[status] ?? status;
}

export function SupplyList({ supplies, online, onChanged, canExpect = false, revision = 0 }: Props) {
  const [openId, setOpenId] = useState<number | null>(null);
  // Ожидаемый товар — своя панель под строкой, независимая от списка машин.
  const [expectedId, setExpectedId] = useState<number | null>(null);
  // Итоги — своя панель под строкой, как ожидаемый товар (задача 0375).
  const [summaryId, setSummaryId] = useState<number | null>(null);
  const [cars, setCars] = useState<DonorEntry[] | null>(null);
  // Три состояния, а не два: «грузим», «не смогли» и «пусто» — разные вещи,
  // и экран, который их путает, обещает пустую партию при истёкшей сессии.
  const [loadingCars, setLoadingCars] = useState(false);
  const [carsFailure, setCarsFailure] = useState<string | null>(null);
  const [busyId, setBusyId] = useState<number | null>(null);
  const [dates, setDates] = useState<Record<number, string>>({});
  const [failure, setFailure] = useState<string | null>(null);
  // Почему это общий хук, а не ref с эффектом на месте, — в ui/useMounted.ts.
  const mounted = useMounted();

  useEffect(() => {
    if (openId === null) return;
    let active = true;
    setLoadingCars(true);
    setCarsFailure(null);
    donorsOfSupply(openId)
      .then((found) => { if (active) setCars(found); })
      .catch((cause: unknown) => {
        if (active) setCarsFailure(cause instanceof ApiError ? cause.message : 'Машины партии не загрузились');
      })
      .finally(() => { if (active) setLoadingCars(false); });
    return () => { active = false; };
  }, [openId, revision]);

  if (supplies.length === 0) {
    return (
      <>
        <h3>Поставки</h3>
        <p className="note">Поставок пока нет — заведите первую выше.</p>
      </>
    );
  }

  return (
    <>
      <h3>Поставки</h3>
      {failure !== null && <p className="note note--error">{failure}</p>}
      {/* Та же обёртка, что у таблицы машин: поставки живут на том же экране,
          и без неё вбок уезжает он целиком — вместе с уже обёрнутой таблицей. */}
      <div className="table-scroll">
        <table>
          <thead>
            <tr>
              <th>Партия</th>
              <th>Поставщик</th>
              <th>Состояние</th>
              <th>Приход</th>
              <th />
            </tr>
          </thead>
          <tbody>
            {supplies.map((supply) => (
              <Fragment key={supply.id}>
                <tr>
                  <td>{supplyLabel(supply)}</td>
                  <td>{supply.supplierName ?? '—'}</td>
                  <td>{STATUSES[supply.status] ?? supply.status}</td>
                  <td>
                    {supply.arrivedOn === null && supply.expectedOn != null && (
                      <div className="muted">ожидается {day(supply.expectedOn)}</div>
                    )}
                    {supply.arrivedOn !== null ? (
                      day(supply.arrivedOn)
                    ) : (
                      // Дата стоит в поле до нажатия, а не подставляется молча
                      // на сервере: контейнер отмечают и задним числом, а
                      // невидимое значение читается как факт.
                      <input
                        type="date"
                        aria-label={`Дата прихода партии №${supply.number}`}
                        value={dates[supply.id] ?? today()}
                        onChange={(e) =>
                          setDates({ ...dates, [supply.id]: e.target.value })}
                      />
                    )}
                  </td>
                  <td className="filter-row">
                    {supply.arrivedOn === null && (
                      <button
                        type="button"
                        className="button--ghost"
                        disabled={!online || busyId === supply.id}
                        onClick={() => void arrive(supply)}
                      >
                        {busyId === supply.id ? 'Отмечаем…' : 'Отметить приход'}
                      </button>
                    )}
                    <button
                      type="button"
                      className="button--ghost"
                      onClick={() => setSummaryId(summaryId === supply.id ? null : supply.id)}
                    >
                      {summaryId === supply.id ? 'Скрыть итоги' : 'Итоги'}
                    </button>
                    <button
                      type="button"
                      className="button--ghost"
                      onClick={() => setOpenId(openId === supply.id ? null : supply.id)}
                    >
                      {openId === supply.id ? 'Свернуть' : 'Машины'}
                    </button>
                    {canExpect && (supply.status === 'EXPECTED' || supply.status === 'IN_TRANSIT') && (
                      <button
                        type="button"
                        className="button--ghost"
                        onClick={() => setExpectedId(expectedId === supply.id ? null : supply.id)}
                      >
                        {expectedId === supply.id ? 'Скрыть ожидаемое' : 'Ожидаемый товар'}
                      </button>
                    )}
                  </td>
                </tr>
                {summaryId === supply.id && (
                  <tr>
                    <td colSpan={5}>
                      <SupplySummaryBlock key={revision} supplyId={supply.id} />
                    </td>
                  </tr>
                )}
                {expectedId === supply.id && (
                  <tr>
                    <td colSpan={5}>
                      <ExpectedGoods supply={supply} online={online} onChanged={onChanged} />
                    </td>
                  </tr>
                )}
                {/* Раскрывается под своей же строкой, как затраты по машине:
                    результат нажатия обязан быть виден там, где нажали. */}
                {openId === supply.id && (
                  <tr>
                    <td colSpan={5}>{content()}</td>
                  </tr>
                )}
              </Fragment>
            ))}
          </tbody>
        </table>
      </div>
    </>
  );

  function content() {
    if (loadingCars) {
      return <p className="note">Загружаем…</p>;
    }
    if (carsFailure !== null) {
      return <p className="note note--error">{carsFailure}</p>;
    }
    if (cars === null || cars.length === 0) {
      return <p className="note">Машин этой партией не заводили.</p>;
    }
    return (
      <>
        <p className="note">
          {cars.length} {plural(cars.length, 'машина', 'машины', 'машин')} этой партией
        </p>
        <ul>
          {cars.map((car) => (
            <li key={car.id}>
              {donorTitle(car)} · {statusTitle(car.status)}
              {car.location !== null && car.location !== '' && ` · ${car.location}`}
            </li>
          ))}
        </ul>
      </>
    );
  }

  async function arrive(supply: SupplyRef): Promise<void> {
    setBusyId(supply.id);
    setFailure(null);
    try {
      await markSupplyArrived(supply.id, dates[supply.id] ?? today());
      // Справочник перечитывается: без этого отметка не видна до перезагрузки
      // экрана, и приёмщик жмёт кнопку второй раз.
      if (mounted.current) onChanged();
    } catch (cause) {
      if (mounted.current) {
        setFailure(cause instanceof ApiError ? cause.message : 'Отметить приход не удалось');
      }
    } finally {
      if (mounted.current) setBusyId(null);
    }
  }
}

function today(): string {
  return new Date().toISOString().slice(0, 10);
}

/**
 * Дата как везде на экранах: «30.08.2026», а не «2026-08-30».
 *
 * <p>Разбирается строкой, а не через {@code new Date(...)}: у даты без времени
 * тот разбирает её как полночь UTC, и западнее Гринвича `toLocaleDateString`
 * показывает вчерашний день. Партия, приехавшая тридцатого, у клиента
 * с отрицательным смещением значилась бы приехавшей двадцать девятого.
 */
function day(iso: string): string {
  const [year, month, date] = iso.split('-');
  return date === undefined ? iso : `${date}.${month}.${year}`;
}
