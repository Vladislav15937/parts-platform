import { OemWord } from '../inventory/OemWord';
import { createPortal } from 'react-dom';
import { useEffect, useState } from 'react';
import { ApiError, request } from '../api/client';
import { useMounted } from '../ui/useMounted';
import { count, shown } from '../ui/plural';
import { listWarehouses, type Warehouse } from '../organization/warehouses';
import { defaultQuery, loadCatalog, moveTitle, type CatalogRow } from '../inventory/catalog';
import { EMPTY_WHEEL_QUERY, listWheels, rowOfWheel } from '../inventory/wheels';
import { partNumber } from '../inventory/partNumber';
import type { MoveLine } from '../inventory/moves';
import { MoveProgress, MoveQueue, stageTitles, type MoveRequest, type MoveStage } from './MoveQueue';

interface Header {
  id: number; number: number; stage: MoveStage; createdAt: string; deleted: boolean;
  fromWarehouse: string; toWarehouse: string; note: string | null; author: string | null;
}
interface Detail {
  header: Header; lines: MoveLine[]; requests: MoveRequest[];
  history: { text: string; author: string | null; at: string }[];
}
const filters = {
  QUEUE: 'Нужно переместить', COLLECTING: 'Собираются', READY: 'Ждут отправки',
  IN_TRANSIT: 'Перемещаются', DONE: 'Выполненные', CANCELLED: 'Отменённые', ALL: 'Все перемещения',
};

function message(cause: unknown) {
  return cause instanceof ApiError ? cause.message : 'Не удалось загрузить перемещения';
}

export function StagedMoves({ opened, open, onChanged, deletedId }: {
  deletedId?: number | null;
  opened: number | 'new' | null; open: (id: number | 'new' | null) => void; onChanged: () => void;
}) {
  const [filter, setFilter] = useState('QUEUE');
  const [docs, setDocs] = useState<Header[] | null>(null);
  const [queue, setQueue] = useState<MoveRequest[] | null>(null);
  const [selected, setSelected] = useState(new Set<number>());
  const [error, setError] = useState('');
  // Удаление выполняет нижний журнал. Обновляем реестр на той же вкладке.
  useEffect(() => {
    if (opened !== null) return;
    let active = true;
    setError('');
    setDocs(null);
    setQueue(null);
    setSelected(new Set());
    Promise.all([request<Header[]>('/api/stock/transfers'), request<MoveRequest[]>('/api/stock/transfers/queue')])
      .then(([list, rows]) => { if (active) { setDocs(list); setQueue(rows); } })
      .catch(cause => { if (active) setError(message(cause)); });
    return () => { active = false; };
  }, [opened, deletedId]);
  if (typeof opened === 'number') return <Document key={`${opened}-${opened === deletedId}`} id={opened} close={() => open(null)} onChanged={onChanged} />;
  if (opened === 'new') return <NewMove queue={queue ?? []} initial={selected} open={open} />;
  if (error) return <p className="note note--error">{error}</p>;
  if (!queue || !docs) return <p>Загружаем…</p>;
  const filtered = docs.filter(d => filter === 'ALL' || d.stage === filter);
  return <>
    <div className="row">
      <button type="button" onClick={() => open('new')}>Новое перемещение</button>
      {Object.entries(filters).map(([key, title]) =>
        <button type="button" key={key} aria-pressed={key === filter}
          className={key === filter ? '' : 'button--ghost'} onClick={() => setFilter(key)}>{title}</button>)}
    </div>
    {filter === 'QUEUE'
      ? <MoveQueue rows={queue} total={queue.length} selected={selected}
          onToggle={r => setSelected(toggle(selected, r.id))} />
      : filtered.length === 0 ? <p>Ничего не найдено</p> :
        <div className="table-scroll"><table className="report">
          <thead><tr><th>Номер/дата</th><th>Склад отправления</th><th>Склад приёмки</th>
            <th>Статус</th><th>Комментарий к перемещению</th></tr></thead>
          <tbody>{filtered.map(d => <tr key={d.id}>
            <td><button type="button" className="button--ghost" onClick={() => open(d.id)}>
              №{d.number} · {new Date(d.createdAt).toLocaleString('ru-RU')}</button></td>
            <td>{d.fromWarehouse}</td><td>{d.toWarehouse}</td>
            <td>{stageTitles[d.stage]}{d.deleted && ' (Удалён)'}</td><td>{d.note}</td>
          </tr>)}</tbody>
        </table></div>}
  </>;
}

function toggle(ids: Set<number>, id: number) {
  const next = new Set(ids);
  if (!next.delete(id)) next.add(id);
  return next;
}

type Pick = { row: CatalogRow; quantity: string };
function NewMove({ queue, initial, open }: {
  queue: MoveRequest[]; initial: Set<number>; open: (id: number | null) => void;
}) {
  const [warehouses, setWarehouses] = useState<Warehouse[] | null>(null);
  const [from, setFrom] = useState('');
  const [to, setTo] = useState('');
  const [note, setNote] = useState('');
  const [adding, setAdding] = useState(false);
  const [tab, setTab] = useState('Нужно переместить');
  const [selected, setSelected] = useState(initial);
  const [items, setItems] = useState<Pick[]>([]);
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);
  const [requestId] = useState(() => crypto.randomUUID());
  const mounted = useMounted();
  useEffect(() => {
    let active = true;
    listWarehouses().then(rows => { if (active) setWarehouses(rows); })
      .catch(() => { if (active) setError('Не удалось загрузить склады'); });
    return () => { active = false; };
  }, []);
  const rows = queue.filter(r => selected.has(r.id));
  const mismatch = rows.some(r => String(r.fromWarehouseId) !== from || String(r.toWarehouseId) !== to);
  const empty = !rows.length && !items.length;
  const choose = (r: MoveRequest) => setSelected(toggle(selected, r.id));
  const options = <>
    <option value="">- Не выбран -</option>
    {warehouses?.map(w => <option key={w.id} value={w.id}>{w.name}</option>)}
  </>;
  async function create() {
    setBusy(true);
    setError('');
    try {
      const result = await request<{ id: number }>('/api/stock/transfers', { method: 'POST', body: {
        requestId, fromWarehouseId: Number(from), toWarehouseId: Number(to), note,
        requests: [...selected], items: items.map(p => ({ partId: p.row.id, quantity: Number(p.quantity) })),
      } });
      if (mounted.current) open(result.id);
    } catch (cause) {
      if (mounted.current) { setError(message(cause)); setBusy(false); }
    }
  }
  return <fieldset className="move-form" disabled={busy}>
    <legend>Новое перемещение</legend>
    <MoveProgress stage="NEW" />
    {error && <p className="note note--error">{error}</p>}
    {warehouses?.length === 0 && <p>Склады не найдены</p>}
    {!warehouses && !error && <p>Загружаем…</p>}
    <div className="row">
      <label className="field">Откуда<select value={from} onChange={e => setFrom(e.target.value)}>{options}</select></label>
      <label className="field">Куда<select value={to} onChange={e => setTo(e.target.value)}>{options}</select></label>
      <label className="field">Комментарий к перемещению<textarea value={note} onChange={e => setNote(e.target.value)} /></label>
      <button type="button" onClick={() => setAdding(true)}>+ Добавить</button>
    </div>
    {adding && <div role="dialog" aria-label="Добавить товары" className="card">
      <h3>Добавить товары</h3>
      <div className="row">
        {['Нужно переместить', 'Автозапчасти', 'Шины и диски'].map(name =>
          <button type="button" key={name} aria-pressed={tab === name} onClick={() => setTab(name)}>{name}</button>)}
      </div>
      {tab === 'Нужно переместить'
        ? <MoveQueue rows={queue} total={queue.length} selected={selected} onToggle={choose} />
        : <Goods key={tab} wheels={tab === 'Шины и диски'} from={from} chosen={items} setItems={setItems} />}
      <button type="button" onClick={() => setAdding(false)}>Закрыть</button>
    </div>}
    {empty && <p>Документ пуст</p>}
    {!adding && rows.length > 0 && <MoveQueue rows={rows} total={rows.length} selected={selected} onToggle={choose} />}
    {items.map(({ row, quantity }) => <div className="row" key={row.id}>
      <label className="field">{partNumber(row.number)} · {moveTitle(row.title, row.condition)}<OemWord number={row.oem} />
        <input type="number" step="0.001" min="0.001" value={quantity}
          onChange={e => setItems(items.map(i => i.row.id === row.id ? { row, quantity: e.target.value } : i))} />
      </label>
      <button type="button" onClick={() => setItems(items.filter(i => i.row.id !== row.id))}>Убрать</button>
    </div>)}
    {mismatch && <p>Выберите склады отправления и приёмки всех отмеченных заявок</p>}
    {from && from === to && <p>Выберите разные склады</p>}
    <div className="row">
      <button type="button" disabled={empty || !from || !to || from === to || mismatch || adding
        || items.some(i => !(Number(i.quantity) > 0))} onClick={() => void create()}>Создать перемещение</button>
      <button type="button" onClick={() => open(null)}>Отменить</button>
    </div>
    <h3>История документа</h3><p>Нет истории</p>
  </fieldset>;
}

function Goods({ wheels, from, chosen, setItems }: {
  wheels: boolean; from: string; chosen: Pick[]; setItems: (items: Pick[]) => void;
}) {
  const [q, setQ] = useState('');
  const [page, setPage] = useState(0);
  const [result, setResult] = useState<{ rows: CatalogRow[]; total: number } | null>(null);
  const [error, setError] = useState('');
  useEffect(() => {
    let active = true;
    setResult(null);
    setError('');
    const loading = wheels
      ? listWheels({ ...EMPTY_WHEEL_QUERY, q, page }).then(r => ({ rows: r.rows.map(rowOfWheel), total: r.total }))
      : loadCatalog({ ...defaultQuery(50), q, page });
    loading.then(r => { if (active) setResult(r); }).catch(cause => { if (active) setError(message(cause)); });
    return () => { active = false; };
  }, [q, page, wheels]);
  return <>
    <input placeholder="Номер товара или наименование" value={q} onChange={e => { setQ(e.target.value); setPage(0); }} />
    {error ? <p>{error}</p> : !result ? <p>Загружаем…</p> : <>
      {result.total === 0 ? <p>Ничего не найдено</p> : <p>{shown(result.rows.length, result.total, 'товар', 'товара', 'товаров')}</p>}
      {result.rows.map(row => {
        const picked = chosen.some(i => i.row.id === row.id);
        const free = Number(row.stock[from] ?? 0) - Number(row.reserved?.[from] ?? 0);
        return <label key={row.id} className="row">
          <input type="checkbox" checked={picked} disabled={!picked && !!from && free <= 0}
            onChange={() => setItems(picked ? chosen.filter(i => i.row.id !== row.id) : [...chosen, { row, quantity: '1' }])} />
          {partNumber(row.number)} · {moveTitle(row.title, row.condition)}<OemWord number={row.oem} /> {from && ' · ' + count(free)}
        </label>;
      })}
      <div className="row">
        <button type="button" disabled={!page} onClick={() => setPage(page - 1)}>Назад</button>
        <button type="button" disabled={!result.rows.length || (page + 1) * 50 >= result.total}
          onClick={() => setPage(page + 1)}>Далее</button>
      </div>
    </>}
  </>;
}

// Кавычки защищают разделитель, но табличный редактор может выполнить
// формулу даже в кавычках. Убираем управляющие символы и защищаем начало.
export function csvCell(value: string) {
  const clean = value.replace(/[\u0000-\u001f\u007f-\u009f\u200b-\u200f\u202a-\u202e\u2060-\u206f]/g, ' ');
  const safe = /^[=+@\-＝＋＠－]/u.test(clean.trimStart()) ? "'" + clean : clean;
  return '"' + safe.replaceAll('"', '""') + '"';
}

function Document({ id, close, onChanged }: { id: number; close: () => void; onChanged: () => void }) {
  const [detail, setDetail] = useState<Detail | null>(null);
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);
  const [expanded, setExpanded] = useState(false);
  const [wheels, setWheels] = useState(false);
  const mounted = useMounted();
  useEffect(() => {
    let current = true;
    request<Detail>(`/api/stock/transfers/${id}`).then(found => {
      if (current) setDetail(found);
    }).catch(cause => { if (current) setError(message(cause)); });
    return () => { current = false; };
  }, [id]);

  async function advance(path: string) {
    setBusy(true);
    setError('');
    try {
      await request(path, { method: 'POST' });
      if (!mounted.current) return;
      onChanged();
      const updated = await request<Detail>(`/api/stock/transfers/${id}`);
      if (mounted.current) setDetail(updated);
    } catch (cause) {
      if (mounted.current) setError(message(cause));
    } finally { if (mounted.current) setBusy(false); }
  }
  const header = detail?.header;
  const stage = header?.stage;
  const lines = detail?.lines ?? [];
  const deals = (partId: number) => detail?.requests.filter(r => r.partId === partId)
    .map(r => count(r.dealNumber)).join(', ') || '—';
  const selected = lines.filter(r => Boolean(r.wheel) === wheels);
  const columns = ['Номер', 'Наименование', 'Номер производителя', 'Сделка', 'Кол-во в документе'];
  function values(row: MoveLine) {
    return [partNumber(row.number), moveTitle(row.title, row.condition),
      row.primaryOem ?? '', deals(row.partId), count(row.qty)];
  }
  function table(rows: MoveLine[], detailed = false, printing = false) {
    const fixed = stage === 'DONE' && !printing && !detailed;
    return <table className="report print-table"><thead><tr>
      {fixed && <th aria-label="Выбор" />}
      {(detailed ? columns : ['Номер', 'Наименование', 'Кол-во', 'Сделка']).map(c => <th key={c}>{c}</th>)}
    </tr></thead>
    <tbody>{rows.map(row => <tr key={row.partId}>
      {fixed && <td><input type="checkbox" disabled aria-label={`Товар № ${partNumber(row.number)}`} /></td>}
      {detailed ? values(row).map((text, i) => <td key={i}>{i === 2 ? <span className="oem-word">{text}</span> : text}</td>) : <>
        <td>{partNumber(row.number)}</td><td>{moveTitle(row.title, row.condition)}<OemWord number={row.primaryOem} whole={printing} /></td>
        <td>{count(row.qty)}</td><td>{deals(row.partId)}</td>
      </>}
    </tr>)}</tbody></table>;
  }
  function download() {
    const text = [columns, ...selected.map(values)]
      .map(row => row.map(csvCell).join(';')).join('\r\n');
    const url = URL.createObjectURL(new Blob(['\uFEFF', text], { type: 'text/csv;charset=utf-8' }));
    const link = document.createElement('a');
    link.href = url;
    link.download = `Перемещение-${header?.number}-${wheels ? 'колёса' : 'запчасти'}.csv`;
    link.click();
    URL.revokeObjectURL(url);
  }
  return <>
    <button type="button" className="button--ghost" disabled={busy} onClick={close}>Назад</button>
    {error && <p className="note note--error">{error}</p>}
    {!detail && !error && <p>Загружаем…</p>}
    {detail && header && <>
      {createPortal(<div className="move-invoice print-sheet">
        <style>{`
          @media screen { .move-invoice { display: none } }
          @media print {
            @page { size: A4 portrait; margin: 12mm }
            body > :not(.move-invoice) { display:none !important }
            .move-invoice table { min-width: 0; width:100%; overflow-wrap:anywhere; white-space: normal }
            .move-invoice td { white-space: normal }
            .move-invoice tr { break-inside: avoid }
          }
        `}</style>
        <article className="print-doc">
          <h1>Накладная на перемещение №{header.number}</h1>
          <p>{new Date(header.createdAt).toLocaleString('ru-RU')} · {stageTitles[header.stage]}{header.deleted && ' (Удалён)'}</p>
          <p>Склад отправления — {header.fromWarehouse}</p>
          <p>Склад приёмки — {header.toWarehouse}</p>
          <p>{header.note}</p>
          {table(lines, false, true)}
          <p>Отпустил _____________________</p><p>Принял _____________________</p>
        </article>
      </div>, document.body)}
      <div>
        <h3>Перемещение №{header.number} · {new Date(header.createdAt).toLocaleString('ru-RU')}</h3>
        <MoveProgress stage={header.stage} />
        {header.deleted && <p className="moves__deleted">Выполнен (Удалён)</p>}
        {stage === 'DONE' && !header.deleted && <p>Товары перемещены</p>}
        <p>{header.fromWarehouse} → {header.toWarehouse} · {detail.history.at(-1)?.author ?? header.author ?? '—'}</p>
        <p>{header.note}</p>
        {expanded ? <>
          <div className="row">
            <button type="button" aria-pressed={!wheels} onClick={() => setWheels(false)}>Автозапчасти</button>
            <button type="button" aria-pressed={wheels} onClick={() => setWheels(true)}>Шины и диски</button>
          </div>
          {selected.length ? <div className="table-scroll">{table(selected, true)}</div> : <p>Ничего не найдено</p>}
        </> : <div className="table-scroll">{table(lines)}</div>}
      </div>
      <div className="row">
        {stage === 'COLLECTING' && <button type="button" disabled={busy}
          onClick={() => void advance(`/api/stock/transfers/${id}/ready`)}>Ждет отправки</button>}
        {stage === 'READY' && <button type="button" disabled={busy}
          onClick={() => void advance(`/api/stock/transfers/${id}/send`)}>Перемещается</button>}
        {stage === 'IN_TRANSIT' && <button type="button" disabled={busy}
          onClick={() => void advance(`/api/stock/transfers/${id}/receive`)}>Выполнен</button>}
        {(stage === 'COLLECTING' || stage === 'READY') && <button type="button" disabled={busy}
          onClick={() => void advance(`/api/stock/transfers/${id}/cancel`)}>Отменить перемещение</button>}
        <button type="button" onClick={() => window.print()}>Печать накладной</button>
        <button type="button" onClick={() => setExpanded(!expanded)}>Товары подробно</button>
        {expanded && <button type="button" disabled={!selected.length} onClick={download}>Скачать таблицу</button>}
      </div>
      <h3>История документа</h3>
      {!detail.history.length && <p>Нет истории</p>}
      {detail.history.map((entry,i) => <p key={i}>
        {new Date(entry.at).toLocaleString('ru-RU')} · {entry.author ?? '—'} · {entry.text}
      </p>)}
    </>}
  </>;
}
