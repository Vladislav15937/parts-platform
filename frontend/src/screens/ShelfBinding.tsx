import { useEffect, useRef, useState } from 'react';
import { ApiError, request } from '../api/client';
import { loadPhotos, type PartPhoto } from '../inventory/catalog';
import { normalizeAddress } from '../inventory/storageAddress';
import { PART_NUMBER_TITLE, partNumber } from '../inventory/partNumber';
import { ScanOverlay } from '../scan/ScanOverlay';
import { useMounted } from '../ui/useMounted';
import { goods } from '../ui/plural';

interface Item { id: number; number: number; title: string; revision: string }
interface Contents { items: Item[]; total: number }

function readShelf(address: string, after = 0): Promise<Contents> {
  return request(`/api/parts/shelves/${address}?after=${after}`);
}

export function ShelfBinding({ onChanged }: { onChanged: () => void }) {
  const [open, setOpen] = useState(false);
  const [address, setAddress] = useState('');
  const [contents, setContents] = useState<Contents | null>(null);
  const [collecting, setCollecting] = useState(false);
  const [selected, setSelected] = useState<Item[]>([]);
  const [choice, setChoice] = useState<{ items: Item[]; same: boolean } | null>(null);
  const [overflow, setOverflow] = useState(false);
  const [camera, setCamera] = useState(false);
  const [manual, setManual] = useState(false);
  const [typed, setTyped] = useState('');
  const [busy, setBusy] = useState(false);
  const [message, setMessage] = useState('');
  const [error, setError] = useState('');
  const mounted = useMounted();
  const pending = useRef(false);
  const scope = useRef<AbortController | null>(null);
  const session = scope.current;
  const current = () => mounted.current && session !== null && !session.signal.aborted;
  const writing = useRef(false);
  const [uncertain, setUncertain] = useState(false);
  const [saving, setSaving] = useState(false);
  const input = useRef<HTMLInputElement>(null);
  const [queue, setQueue] = useState<Array<{ code: string; manual: boolean }>>([]);
  const queued = useRef(queue);
  queued.current = queue;
  const activeScan = useRef<(typeof queue)[number] | null>(null);

  // Сканер-клавиатура не ждёт ответа HTTP. Следующую этикетку разбираем после
  // отрисовки уже принятого товара, чтобы подтверждение увидело весь набор.
  useEffect(() => {
    const next = queue[0];
    if (!next || activeScan.current === next || busy || pending.current || !open) return;
    activeScan.current = next;
    void scan(next.code, next.manual).then(() => {
      if (current()) setQueue(rest => rest[0] === next ? rest.slice(1) : rest);
    });
  });

  function invalidate() {
    scope.current?.abort();
    queued.current = [];
    setQueue([]);
    pending.current = false;
    setBusy(false);
    writing.current = false;
    setSaving(false);
  }

  function close() {
    invalidate();
    setChoice(null);
    setOverflow(false);
    setUncertain(false);
    setOpen(false);
    setAddress('');
    setContents(null);
    setSelected([]);
    setCollecting(false);
    setManual(false);
    setCamera(false);
    setTyped('');
    setError('');
  }

  async function run(work: () => Promise<void>) {
    if (!current() || pending.current) return;
    pending.current = true;
    setBusy(true);
    setError('');
    try {
      await work();
    } catch (cause) {
      if (!current()) return;
      setCamera(false);
      const lostConfirmation = writing.current && (!(cause instanceof ApiError) || cause.kind === 'transient');
      if (lostConfirmation) setUncertain(true);
      const problem = lostConfirmation
        ? 'Нет подтверждения от склада. Запись могла сохраниться. Повторите подтверждение той же полки.'
        : cause instanceof ApiError && cause.kind !== 'transient'
        ? cause.message : 'Нет ответа от склада. Повторите сканирование.';
      const missed = queued.current.length > 1;
      setQueue([]);
      setError(!missed ? problem
        : problem + ' Следующие этикетки нужно отсканировать ещё раз.');
    } finally {
      if (current()) {
        pending.current = false;
        writing.current = false;
        setSaving(false);
        setBusy(false);
        input.current?.focus();
      }
    }
  }

  function enqueue(code: string, manual: boolean) {
    if (!current() || writing.current || overflow || choice) return;
    if (queued.current.length >= 64) {
      invalidate();
      setCamera(false);
      setOverflow(true);
      setError('Сканер опередил ответы склада. Отмените набор и отсканируйте товары заново.');
      return;
    }
    const next = [...queued.current, { code, manual }];
    queued.current = next;
    setQueue(next);
  }

  function add(item: Item) {
    if (selected.some(previous => previous.number === item.number)) {
      setMessage(`Товар № ${partNumber(item.number)} уже в наборе.`);
    } else {
      setSelected(previous => [...previous, item]);
      setMessage(`Добавлен товар № ${partNumber(item.number)} · ${item.title}`);
    }
  }

  async function confirm() {
    if (!current() || writing.current) return;
    if (!selected.length) throw new ApiError('permanent', 400, 'Сначала добавьте товары.');
    writing.current = true;
    setSaving(true);
    setCamera(false);
    await request(`/api/parts/shelves/${address}`, {
      method: 'PUT', body: selected.map(({ number, revision }) => ({ number, revision })),
    });
    if (!current()) return;
    close();
    setMessage(`Привязано к полке ${address}: ${goods(selected.length)}.`);
    onChanged();
  }

  async function scan(raw: string, byNumber: boolean) {
    await run(async () => {
      const code = raw.trim();
      const shelf = byNumber ? null : normalizeAddress(code);
      setMessage('');
      if (uncertain) {
        if (shelf !== address) throw new ApiError('permanent', 400, 'Для повтора отсканируйте ту же полку.');
        await confirm();
      } else if (!address) {
        setCamera(false);
        if (!shelf) throw new ApiError('permanent', 400, 'Отсканируйте этикетку полки с адресом из пяти частей.');
        const found = await readShelf(shelf);
        if (!current()) return;
        setAddress(shelf);
        setContents(found);
      } else if (collecting && shelf !== null) {
        const matches = await request<Item[]>(`/api/parts/shelves/label?code=${encodeURIComponent(code)}`);
        if (!current()) return;
        if (matches.length) {
          setChoice({ items: matches, same: shelf === address });
          setCamera(false);
          setQueue([]);
          setMessage('Код подходит товару и полке. Уточните действие. Этикетки, считанные после этого кода, отсканируйте повторно.');
          return;
        }
        if (shelf !== address) throw new ApiError('permanent', 400, 'Для завершения отсканируйте ту же полку.');
        await confirm();
      } else if (collecting) {
        const params = new URLSearchParams({ code, manual: String(byNumber) });
        const item = await request<Item>(`/api/parts/shelves/item?${params}`);
        if (!current()) return;
        add(item);
        setManual(false);
      }
    });
  }

  const hint = !address ? 'Этикетка полки' : manual ? PART_NUMBER_TITLE : 'Этикетка товара или той же полки';
  return <>
    {!open ? <button type="button" onClick={() => { scope.current = new AbortController(); setOpen(true); setMessage(''); }}>
      Сканировать полку
    </button> : <div className="card">
      {address && <h3>Полка {address}</h3>}
      {contents && <>
        <p>На полке: {goods(contents.total)}</p>
        <Items items={contents.items} />
        {contents.items.length < contents.total && <>
          <p>Показано {contents.items.length} из {contents.total}</p>
          <button type="button" disabled={busy} onClick={() => void run(async () => {
            const next = await readShelf(address, contents.items.at(-1)?.number);
            if (current()) setContents({ items: [...contents.items, ...next.items], total: next.total });
          })}>Показать ещё</button>
        </>}
      </>}
      {address && !collecting && <button type="button" onClick={() => setCollecting(true)}>Привязать товары</button>}
      {collecting && <>
        <p>Набрано: {goods(selected.length)}. Для завершения отсканируйте ту же полку.</p>
        <Items items={selected} onResumeScan={() => input.current?.focus()} />
      </>}
      {choice && !overflow && <>
        {choice.items.length === 1 && choice.items.map(item => <button key={item.number} type="button" onClick={() => {
          add(item); setChoice(null);
        }}>Добавить товар № {partNumber(item.number)} · {item.title}</button>)}
        {choice.items.length > 1 && <button type="button" onClick={() => {
          setChoice(null); setManual(true);
        }}>Ввести номер товара вручную</button>}
        {choice.same && selected.length > 0 && <button type="button" disabled={busy} onClick={() => {
          setChoice(null); void run(confirm);
        }}>Завершить набор на полке {address}</button>}
      </>}
      {!choice && !overflow && !saving && (!address || collecting) && <form onSubmit={event => {
        event.preventDefault();
        const code = typed.trim();
        if (!code) return;
        setTyped('');
        enqueue(code, manual);
      }}>
        <label className="field">{hint}
          <input key={hint} autoFocus ref={input} value={typed} onChange={event => setTyped(event.target.value)} />
        </label>
        <div className="filter-row">
          <button type="submit" disabled={!typed.trim()}>{manual ? 'Добавить' : 'Прочитать'}</button>
          <button type="button" disabled={busy} onClick={() => { setManual(false); setCamera(true); }}>Сканировать</button>
          {collecting && !manual && !uncertain && <button type="button" disabled={busy}
            onClick={() => { setManual(true); setTyped(''); }}>Вручную</button>}
        </div>
      </form>}
      <button type="button" className="button--ghost" disabled={saving} onClick={() => { if (writing.current) return; close(); setMessage(''); if (uncertain) onChanged(); }}>{uncertain ? 'Закрыть' : 'Отмена'}</button>
      {busy && <p role="status">{saving ? 'Сохраняем набор на складе…' : 'Ждём ответ склада…'}</p>}
    </div>}
    {error && <p className="note note--error" role="alert">{error}</p>}
    {message && <p className="note" role="status">{message}</p>}
    {camera && <ScanOverlay continuous={collecting} hint={error || message || hint}
      onScan={text => enqueue(text, false)} onClose={() => setCamera(false)} />}
  </>;
}

function Items({ items, onResumeScan }: { items: Item[]; onResumeScan?: () => void }) {
  const [shown, setShown] = useState<number | null>(null);
  return items.length > 0 && <ul>{items.map(item => {
    const expanded = shown === item.id;
    return <li key={item.number}>
      <span>№ {partNumber(item.number)} · {item.title}</span>
      {onResumeScan && <>
        {' '}<button type="button" className="button--ghost" aria-expanded={expanded} onClick={() => {
          setShown(expanded ? null : item.id);
          if (expanded) onResumeScan();
        }}>{expanded ? 'К сканированию' : 'Фото'}</button>
        {expanded && <ShelfPhotos item={item} />}
      </>}
    </li>;
  })}</ul>;
}

function ShelfPhotos({ item }: { item: Item }) {
  const [photos, setPhotos] = useState<PartPhoto[] | null>(null);
  const [error, setError] = useState(false);
  const [failed, setFailed] = useState<number[]>([]);
  const mounted = useMounted();
  useEffect(() => {
    // Подписанные ссылки берём при открытии строки, пока они действительны.
    void loadPhotos(item.id).then(
      found => { if (mounted.current) setPhotos(found); },
      () => { if (mounted.current) setError(true); },
    );
  }, [item.id, mounted]);

  if (error) return <p role="alert">Не удалось загрузить фотографии.</p>;
  if (photos === null) return <p role="status">Загружаем фотографии…</p>;
  if (!photos.length) return <p className="note">Снимков нет.</p>;
  return <div>{photos.map((photo, index) => failed.includes(photo.photoId)
    ? <p key={photo.photoId} role="alert">Снимок {index + 1} недоступен.</p>
    : <img key={photo.photoId} className="card-view__main" src={photo.url}
        alt={`Снимок ${index + 1} товара № ${partNumber(item.number)}`}
        onError={() => setFailed(previous => [...previous, photo.photoId])} />)}</div>;
}
