import { useEffect, useState } from 'react';
import type { FormEvent } from 'react';
import { ApiError } from '../api/client';
import { conditionTitle, defaultQuery, loadCatalog, type CatalogPage, type CatalogRow } from '../inventory/catalog';
import { partNumber } from '../inventory/partNumber';
import { addIncomeItem, newRequestId, type Income } from '../intake/incomes';
import { count } from '../ui/plural';
import { useLockedScroll } from '../ui/useLockedScroll';
import { useMounted } from '../ui/useMounted';

type Selected = { row: CatalogRow; quantity: string; cost: string; overhead: string; requestId: string };

/** Повторная закупка: выбор карточек не правит их розничную цену или себестоимость. */
export function NewIncomeGoods({ incomeId, editorToken, existingIds, seesMoney, onAdded, onClose }: {
  incomeId: number;
  editorToken?: string;
  existingIds: number[];
  seesMoney: boolean;
  onAdded: (doc: Income) => void;
  onClose: () => void;
}) {
  const [catalogOpen, setCatalogOpen] = useState(false);
  const [search, setSearch] = useState('');
  const [manufacturer, setManufacturer] = useState('');
  const [query, setQuery] = useState({ search: '', manufacturer: '', page: 0 });
  const [page, setPage] = useState<CatalogPage | null>(null);
  const [selected, setSelected] = useState<Selected[]>([]);
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);
  const mounted = useMounted();
  useLockedScroll();

  useEffect(() => {
    if (!catalogOpen) return;
    let alive = true;
    setPage(null);
    setError('');
    loadCatalog({ ...defaultQuery(50), missing: true, q: query.search, page: query.page,
      columns: { condition: conditionTitle('NEW') ?? '' },
      words: query.manufacturer === '' ? {} : { manufacturer: query.manufacturer },
    }).then((found) => { if (alive && mounted.current) setPage(found); })
      .catch((cause) => { if (alive && mounted.current) setError(describe(cause, 'Справочник не загрузился')); });
    return () => { alive = false; };
  }, [catalogOpen, query, mounted]);

  function change(id: number, field: 'quantity' | 'cost' | 'overhead', value: string) {
    setSelected((rows) => rows.map((row) => row.row.id === id ? { ...row, [field]: value } : row));
  }

  const obstacle = selected.length === 0 ? 'Выберите товары из справочника'
    : selected.some((s) => !valid(s.quantity, 3, true)) ? 'Количество — число больше нуля, не более трёх знаков после запятой'
      : seesMoney && selected.some((s) => !valid(s.cost, 2, false) || !valid(s.overhead, 2, false))
        ? 'Закупочная цена и накладные расходы — числа от нуля, не более двух знаков после запятой' : null;

  async function add(): Promise<void> {
    if (obstacle !== null) return;
    setBusy(true);
    setError('');
    try {
      // Успешные строки снимаются по одной: при обрыве повторятся только
      // оставшиеся, с теми же ключами; ответ каждой обновляет документ за окном.
      for (const s of selected) {
        const doc = await addIncomeItem(incomeId, { partId: s.row.id,
          quantity: numberOf(s.quantity), price: null, costPrice: seesMoney ? numberOf(s.cost) : 0,
          overhead: seesMoney ? numberOf(s.overhead) : 0, note: null, requestId: s.requestId }, editorToken);
        if (!mounted.current) return;
        onAdded(doc);
        setSelected((rows) => rows.filter((row) => row.row.id !== s.row.id));
      }
      if (mounted.current) onClose();
    } catch (cause) {
      if (mounted.current) setError(describe(cause, 'Оставшиеся товары не добавлены. Повторите добавление'));
    } finally {
      if (mounted.current) setBusy(false);
    }
  }

  function find(e: FormEvent) {
    e.preventDefault();
    setQuery({ search: search.trim(), manufacturer: manufacturer.trim(), page: 0 });
  }

  return (
    <div className="modal-backdrop" role="dialog" aria-label="Добавление нового товара">
      <div className="modal modal--charts">
        <h3>Добавление нового товара</h3>
        <button type="button" className="button--ghost" disabled={busy} onClick={() => setCatalogOpen(true)}>+ Добавить из справочника</button>
        {catalogOpen && <>
          <h4>Справочник новых запчастей</h4>
          <form onSubmit={find} className="row">
            <label className="field">Поиск по номеру
              <input value={search} onChange={(e) => setSearch(e.target.value)} placeholder="Номер производителя или кросс-номер" />
            </label>
            <label className="field">Производитель
              <input value={manufacturer} onChange={(e) => setManufacturer(e.target.value)} />
            </label>
            <button type="submit" disabled={busy}>Найти</button>
          </form>
          {page === null && error === '' && <p className="note">Загружаем…</p>}
          {page !== null && <>
            {page.rows.length === 0 ? <p className="note">Ничего не найдено</p> : <div className="table-scroll"><table className="report">
              <thead><tr><th>Номер товара</th><th>Наименование</th><th>Номер производителя</th><th>Производитель</th><th>Цена в рознице</th><th /></tr></thead>
              <tbody>{page.rows.map((row) => {
                const chosen = selected.some((s) => s.row.id === row.id);
                const existing = existingIds.includes(row.id);
                return <tr key={row.id}><td>{partNumber(row.number)}</td><td>{row.title}</td><td>{row.oem ?? ''}</td><td>{row.manufacturer ?? ''}</td><td>{row.price == null ? '' : count(row.price)}</td><td>
                  <button type="button" disabled={busy || chosen || existing} onClick={() => setSelected((rows) => [...rows,
                    { row, quantity: '1', cost: '0', overhead: '0', requestId: newRequestId() }])}>
                    {existing ? 'В поступлении' : chosen ? 'Выбрано' : 'Выбрать'}
                  </button>
                </td></tr>;
              })}</tbody>
            </table></div>}
            <p className="note">Показано {count(page.rows.length)} из {count(page.total)}</p>
            <div className="row">
              <button type="button" disabled={busy || query.page === 0} onClick={() => setQuery({ ...query, page: query.page - 1 })}>Назад</button>
              <button type="button" disabled={busy || (query.page + 1) * 50 >= page.total} onClick={() => setQuery({ ...query, page: query.page + 1 })}>Дальше</button>
            </div>
          </>}
        </>}
        <h4>Выбранные товары</h4>
        <div className="table-scroll"><table className="report">
          <thead><tr><th>Номер</th><th>Наименование</th><th>Количество</th>{seesMoney && <><th>Закупочная цена</th><th>Накладные расходы</th></>}<th /></tr></thead>
          <tbody>{selected.map((s) => <tr key={s.row.id}>
            <td>{partNumber(s.row.number)}</td><td>{s.row.title}</td>
            <td><input aria-label={`Количество: ${s.row.number}`} inputMode="decimal" value={s.quantity} disabled={busy} onChange={(e) => change(s.row.id, 'quantity', e.target.value)} /></td>
            {seesMoney && <>
              <td><input aria-label={`Закупочная цена: ${s.row.number}`} inputMode="decimal" value={s.cost} disabled={busy} onChange={(e) => change(s.row.id, 'cost', e.target.value)} /></td>
              <td><input aria-label={`Накладные расходы: ${s.row.number}`} inputMode="decimal" value={s.overhead} disabled={busy} onChange={(e) => change(s.row.id, 'overhead', e.target.value)} /></td>
            </>}
            <td><button type="button" className="button--ghost" disabled={busy} onClick={() => setSelected((rows) => rows.filter((row) => row.row.id !== s.row.id))}>Убрать</button></td>
          </tr>)}</tbody>
        </table></div>
        {error !== '' && <p className="note note--error" role="alert">{error}</p>}
        {obstacle !== null && <p className="note">{obstacle}</p>}
        <div className="row">
          <button type="button" disabled={busy || obstacle !== null} onClick={() => void add()}>Добавить в документ</button>
          <button type="button" className="button--ghost" disabled={busy} onClick={() => setSelected([])}>Очистить список</button>
          <button type="button" className="button--ghost" disabled={busy} onClick={onClose}>Закрыть окно</button>
        </div>
      </div>
    </div>
  );
}

function numberOf(text: string): number { return Number(text.replace(',', '.')); }
function valid(text: string, scale: number, positive: boolean): boolean {
  const n = numberOf(text);
  return text.trim() !== '' && /^\d+([.,]\d+)?$/.test(text) && Number.isFinite(n)
    && (positive ? n > 0 && n < 1e9 : n >= 0 && n < 1e12)
    && (text.split(/[.,]/)[1]?.length ?? 0) <= scale;
}
function describe(cause: unknown, fallback: string): string {
  return cause instanceof ApiError ? cause.message : fallback;
}
