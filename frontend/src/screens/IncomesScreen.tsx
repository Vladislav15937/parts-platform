import { useCallback, useEffect, useRef, useState } from 'react';
import type { FormEvent } from 'react';
import { ApiError } from '../api/client';
import type { Reference } from '../reference/reference';
import {
  INCOME_TABS, addIncomeItem, addSupply, cancelIncome, createIncome, incomeStatusWord,
  loadIncome, loadIncomes, newRequestId, postIncome, unpostIncome,
  pulseIncomeEditor, releaseIncomeEditor, type IncomeEditor,
  type Income, type IncomeHistoryEntry, type IncomePage, type IncomeTab,
} from '../intake/incomes';
import { count, plural } from '../ui/plural';
import { CONDITION } from '../inventory/catalog';
import { MONTHS } from '../ui/shortDate';
import { NewIncomeGoods } from './NewIncomeGoods';
import { useMounted } from '../ui/useMounted';

/**
 * Раздел «Поступления» (задача 0360): список документов, форма нового
 * и сам документ — по описанию кабинета ориентира, слова оттуда дословно.
 *
 * <p>Три вида внутри одного раздела, а не три вкладки рельса: из списка
 * открывают документ, из формы — только что созданный черновик, и обратно
 * ведёт «К списку». Роутера в приложении нет намеренно.
 */
export function IncomesScreen({ reference, onSupplyAdded, seesMoney }: {
  reference: Reference;
  /**
   * Право «Смотреть закупочную цену и себестоимость» (`part.money.view`, решение
   * владельца 30.10.2026). Без него сервер сумм и закупочных цен не присылает,
   * а экран не рисует ни колонок, ни плиток, ни поля ввода закупочной цены:
   * пустая колонка «Сумма» читалась бы как «закупили даром».
   */
  seesMoney: boolean;
  /** Новая поставка заведена — справочники приёмки перечитываются. */
  onSupplyAdded: () => void;
}) {
  const [view, setView] = useState<
    { kind: 'list' } | { kind: 'new' } | { kind: 'doc'; id: number }
  >({ kind: 'list' });

  if (view.kind === 'new') {
    return (
      <NewIncomeForm
        reference={reference}
        seesMoney={seesMoney}
        onSupplyAdded={onSupplyAdded}
        onCancel={() => setView({ kind: 'list' })}
        onCreated={(id) => setView({ kind: 'doc', id })}
      />
    );
  }
  if (view.kind === 'doc') {
    return <IncomeDocument key={view.id} id={view.id} seesMoney={seesMoney} onBack={() => setView({ kind: 'list' })} />;
  }
  return (
    <IncomeList
      seesMoney={seesMoney}
      onNew={() => setView({ kind: 'new' })}
      onOpen={(id) => setView({ kind: 'doc', id })}
    />
  );
}

function IncomeList({ onNew, onOpen, seesMoney }: {
  onNew: () => void;
  onOpen: (id: number) => void;
  seesMoney: boolean;
}) {
  const [tab, setTab] = useState<IncomeTab>('drafts');
  const [page, setPage] = useState<IncomePage | null>(null);
  const [error, setError] = useState('');
  const [loadingMore, setLoadingMore] = useState(false);
  const mounted = useMounted();

  useEffect(() => {
    setPage(null);
    setError('');
    loadIncomes(tab)
      .then((found) => { if (mounted.current) setPage(found); })
      .catch((cause) => {
        if (mounted.current) setError(describe(cause, 'Список поступлений не загрузился'));
      });
  }, [tab, mounted]);

  async function more(): Promise<void> {
    const last = page?.rows[page.rows.length - 1];
    if (page === null || last === undefined) return;
    setLoadingMore(true);
    try {
      const next = await loadIncomes(tab, last.number);
      if (!mounted.current) return;
      setPage({ rows: [...page.rows, ...next.rows], counts: next.counts, more: next.more });
    } catch (cause) {
      if (mounted.current) setError(describe(cause, 'Следующая страница не загрузилась'));
    } finally {
      if (mounted.current) setLoadingMore(false);
    }
  }

  const counts = page?.counts;
  const total = counts === undefined ? null : counts[tab];

  return (
    <section className="screen screen--wide">
      <div className="screen-head">
        <h2>Поступления</h2>
        <button type="button" onClick={onNew}>Новое поступление</button>
      </div>

      <div className="funnel-layout">
        <nav className="funnel">
          {INCOME_TABS.map((t) => (
            <button
              key={t.key}
              type="button"
              className={tab === t.key ? 'funnel__item funnel__item--active' : 'funnel__item'}
              onClick={() => setTab(t.key)}
            >
              {t.label}
              {/* Счётчик — только у черновиков, как у ориентира: это то,
                  что ещё ждёт действия. */}
              {t.key === 'drafts' && counts !== undefined && ` ${count(counts.drafts)}`}
            </button>
          ))}
        </nav>

        <div className="funnel-body">
          {/* Три состояния: грузим, пусто, не смогли узнать. */}
          {error !== '' && <p className="note note--error">{error}</p>}
          {page === null && error === '' && <p className="note">Загружаем…</p>}
          {page !== null && (
            page.rows.length === 0 ? (
              <p className="note">Документов нет</p>
            ) : (
              <>
                <div className="table-scroll">
                  <table className="report">
                    <thead>
                      <tr>
                        <th>Номер/дата</th>
                        <th>Поставка</th>
                        <th>Склад оприходования</th>
                        {seesMoney && <th className="num">Сумма</th>}
                        <th>Статус</th>
                        <th>Комментарий</th>
                      </tr>
                    </thead>
                    <tbody>
                      {page.rows.map((row) => (
                        <tr key={row.id} className="row--clickable" onClick={() => onOpen(row.id)}>
                          <td>
                            № {row.number}
                            <div className="muted">{dayTime(row.createdAt)}</div>
                          </td>
                          <td>{row.supply ?? ''}</td>
                          <td>{row.warehouse}</td>
                          {seesMoney && <td className="num">{row.amount === null ? '' : <>{money(row.amount)}+{money(row.overhead ?? 0)}</>}</td>}
                          <td>{incomeStatusWord(row.status, row.deleted)}</td>
                          <td>{row.note ?? ''}</td>
                        </tr>
                      ))}
                    </tbody>
                  </table>
                </div>
                {page.more && (
                  <button type="button" className="button--ghost" disabled={loadingMore}
                    onClick={() => void more()}>
                    Показать ещё
                  </button>
                )}
              </>
            )
          )}
          {total !== null && (
            <p className="note">
              {count(total)} {plural(total, 'документ', 'документа', 'документов')}
              {page !== null && page.more && ` · показаны ${count(page.rows.length)}`}
            </p>
          )}
        </div>
      </div>
    </section>
  );
}

function NewIncomeForm({ reference, onSupplyAdded, onCancel, onCreated, seesMoney }: {
  reference: Reference;
  seesMoney: boolean;
  onSupplyAdded: () => void;
  onCancel: () => void;
  onCreated: (id: number) => void;
}) {
  // Ключ формы — при её открытии, и не меняется при повторе нажатия.
  const [requestId] = useState(newRequestId);
  const [supplyId, setSupplyId] = useState<number | null>(null);
  const [warehouseId, setWarehouseId] = useState<number | null>(null);
  const [note, setNote] = useState('');
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  // Заведённые здесь поставки видны в списке сразу, не дожидаясь справочников.
  const [added, setAdded] = useState<{ id: number; number: string }[]>([]);
  const [supplyOpen, setSupplyOpen] = useState(false);
  const mounted = useMounted();

  const supplies = [
    ...added.filter((a) => !reference.supplies.some((s) => s.id === a.id)),
    ...reference.supplies.map((s) => ({ id: s.id, number: s.number })),
  ];
  // Причина серой кнопки — одним выражением на кнопку и на подпись.
  const obstacle = warehouseId === null ? 'Выберите склад оприходования' : null;

  async function create(): Promise<void> {
    setBusy(true);
    setError('');
    try {
      const created = await createIncome({
        warehouseId, supplyId, note: note.trim() === '' ? null : note.trim(), requestId,
      });
      if (mounted.current) onCreated(created.id);
    } catch (cause) {
      if (mounted.current) setError(describe(cause, 'Поступление не создано'));
    } finally {
      if (mounted.current) setBusy(false);
    }
  }

  return (
    <section className="screen screen--wide">
      <h2>Новое поступление</h2>
      <div className="income-layout">
        <div className="income-main">
          {seesMoney && (
            <div className="income-tiles">
              <div className="income-tile"><span className="muted">Сумма</span> 0</div>
              <div className="income-tile"><span className="muted">Наклад. расх.</span> 0</div>
            </div>
          )}

          <label className="field">
            Поставка
            <span className="income-supply">
              <select value={supplyId ?? ''}
                onChange={(e) => setSupplyId(e.target.value === '' ? null : Number(e.target.value))}>
                <option value="">- Не выбрана -</option>
                {supplies.map((s) => <option key={s.id} value={s.id}>{s.number}</option>)}
              </select>
              <button type="button" className="button--ghost" onClick={() => setSupplyOpen(true)}>
                + Новая поставка
              </button>
            </span>
          </label>

          <label className="field">
            Склад оприходования
            <select value={warehouseId ?? ''}
              onChange={(e) => setWarehouseId(e.target.value === '' ? null : Number(e.target.value))}>
              <option value="">- Не выбран -</option>
              {reference.warehouses.map((w) => <option key={w.id} value={w.id}>{w.name}</option>)}
            </select>
          </label>

          <label className="field">
            Комментарий к поступлению
            <textarea value={note} onChange={(e) => setNote(e.target.value)} />
          </label>

          {error !== '' && <p className="note note--error">{error}</p>}
          <div className="row">
            <button type="button" disabled={busy || obstacle !== null} onClick={() => void create()}>
              Создать поступление
            </button>
            {/* Отменить не оставляет документа: черновик заводит только
                «Создать поступление» (критерий 4). */}
            <button type="button" className="button--ghost" onClick={onCancel}>Отменить</button>
          </div>
          {obstacle !== null && <p className="note">{obstacle}</p>}

          <p className="note">Создайте поступление, чтобы добавить товары</p>
        </div>
        <aside className="income-side">
          <h3>История документа</h3>
          <p className="note">Нет истории</p>
        </aside>
      </div>

      {supplyOpen && (
        <NewSupplyDialog
          onClose={() => setSupplyOpen(false)}
          onAdded={(supply) => {
            setAdded((list) => [supply, ...list]);
            setSupplyId(supply.id);
            setSupplyOpen(false);
            onSupplyAdded();
          }}
        />
      )}
    </section>
  );
}

function NewSupplyDialog({ onClose, onAdded }: {
  onClose: () => void;
  onAdded: (supply: { id: number; number: string }) => void;
}) {
  const [name, setName] = useState('');
  const [note, setNote] = useState('');
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const mounted = useMounted();

  async function submit(event: FormEvent): Promise<void> {
    event.preventDefault();
    if (name.trim() === '') return;
    setBusy(true);
    setError('');
    try {
      const supply = await addSupply(name.trim(), note.trim() === '' ? null : note.trim());
      if (mounted.current) onAdded(supply);
    } catch (cause) {
      if (mounted.current) setError(describe(cause, 'Поставка не добавлена'));
    } finally {
      if (mounted.current) setBusy(false);
    }
  }

  return (
    <div className="modal-backdrop" role="dialog" aria-label="Новая поставка">
      <form className="modal modal--short" onSubmit={(e) => void submit(e)}>
        <h3>Новая поставка</h3>
        <label className="field">
          Название
          <input value={name} onChange={(e) => setName(e.target.value)} autoFocus />
        </label>
        <label className="field">
          Описание
          <textarea value={note} onChange={(e) => setNote(e.target.value)} />
        </label>
        {error !== '' && <p className="note note--error">{error}</p>}
        <div className="row">
          <button type="button" className="button--ghost" onClick={onClose}>Закрыть</button>
          <button type="submit" disabled={busy || name.trim() === ''}>Добавить</button>
        </div>
      </form>
    </div>
  );
}

function IncomeDocument({ id, onBack, seesMoney }: { id: number; onBack: () => void; seesMoney: boolean }) {
  const [doc, setDoc] = useState<Income | null>(null);
  const [editorToken] = useState(newRequestId);
  const [editor, setEditor] = useState<IncomeEditor | null>(null);
  const [editorError, setEditorError] = useState('');
  const editorRequests = useRef<Promise<void>>(Promise.resolve());
  const [error, setError] = useState('');
  const [actionError, setActionError] = useState('');
  const [busy, setBusy] = useState(false);
  const [askCancel, setAskCancel] = useState(false);
  const [adding, setAdding] = useState(false);
  const [newGoods, setNewGoods] = useState(false);
  const [usedGoods, setUsedGoods] = useState(false);
  const mounted = useMounted();

  const reload = useCallback(() => {
    loadIncome(id)
      .then((found) => { if (mounted.current) { setDoc(found); setError(''); } })
      .catch((cause) => {
        if (mounted.current) setError(describe(cause, 'Поступление не загрузилось'));
      });
  }, [id, mounted]);

  useEffect(() => { reload(); }, [reload]);

  const draftOpen = doc?.status === 'DRAFT';
  useEffect(() => {
    if (!draftOpen) return;
    setEditor(null);
    setEditorError('');
    let alive = true;
    let timer: ReturnType<typeof setTimeout>;
    const enqueue = (work: () => Promise<void>): void => {
      editorRequests.current = editorRequests.current.then(work, work).catch(() => undefined);
    };
    async function pulse(): Promise<void> {
      if (!alive) return;
      try {
        const next = await pulseIncomeEditor(id, editorToken);
        if (!alive || !mounted.current) return;
        setEditor(next);
        setEditorError('');
        reload();
      } catch (cause) {
        if (!alive || !mounted.current) return;
        setEditor(null);
        setEditorError(describe(cause, 'Не удалось узнать, кто редактирует документ'));
      }
      if (alive) timer = setTimeout(() => { enqueue(pulse); }, 20_000);
    }
    enqueue(pulse);
    // StrictMode снимает и ставит эффект заново: release обязан идти после
    // своего захвата и перед следующим пульсом, даже при медленном ответе.
    const release = (): void => { enqueue(() => releaseIncomeEditor(id, editorToken)); };
    window.addEventListener('pagehide', release);
    return () => {
      alive = false;
      clearTimeout(timer);
      window.removeEventListener('pagehide', release);
      release();
    };
  }, [draftOpen, id, editorToken, mounted, reload]);

  async function act(action: (id: number, editorToken?: string) => Promise<Income>, failure: string): Promise<void> {
    setBusy(true);
    setActionError('');
    setAskCancel(false);
    try {
      const next = await action(id, editorToken);
      if (mounted.current) setDoc(next);
    } catch (cause) {
      if (mounted.current) setActionError(describe(cause, failure));
    } finally {
      if (mounted.current) setBusy(false);
    }
  }

  if (doc === null) {
    return (
      <section className="screen screen--wide">
        <div className="row">
          <button type="button" className="button--ghost" onClick={onBack}>К списку</button>
        </div>
        {error !== '' ? <p className="note note--error">{error}</p> : <p className="note">Загружаем…</p>}
      </section>
    );
  }

  const draft = doc.status === 'DRAFT';
  const done = doc.status === 'DONE' && !doc.deleted;
  const editable = editor?.editable === true;
  const editingBlocked = busy || !editable;

  return (
    <section className="screen screen--wide">
      <div className="row">
        <button type="button" className="button--ghost" onClick={onBack}>К списку</button>
      </div>
      {draft && !editable && (
        <div className="income-editor" role="status">
          {editor?.owner !== null && editor?.owner !== undefined && !editable && (
            <span>Документ в работе у пользователя {editor.owner}{' '}
              <span tabIndex={0} title={editor.device ?? 'Устройство не определено'}
                aria-label={`Устройство: ${editor.device ?? 'не определено'}`}>ⓘ</span>. </span>
          )}
          {!editable && <span>Редактирование недоступно. </span>}
          {editorError !== '' ? <span role="alert">{editorError}</span>
            : editor === null ? <span>Узнаём, кто редактирует документ…</span>
              : editable ? <span>Документ открыт для редактирования</span> : null}
        </div>
      )}
      <div className="screen-head">
        <div>
          <h2>Поступление № {doc.number}</h2>
          <p className="muted">{stateLine(doc)}</p>
        </div>
        <div className="row">
          {draft && (
            <>
              <button type="button" disabled={editingBlocked}
                onClick={() => void act(postIncome, 'Провести документ не удалось')}>
                Провести документ
              </button>
              <button type="button" className="button--ghost" disabled={editingBlocked}
                onClick={() => setAskCancel(true)}>
                Отменить поступление
              </button>
            </>
          )}
          {done && (
            <button type="button" className="button--ghost" disabled={busy}
              onClick={() => void act(unpostIncome, 'Проводка не отменена')}>
              Отменить проводку
            </button>
          )}
        </div>
      </div>

      {askCancel && (
        <p className="history__confirm">
          <span className="muted">
            Отменить поступление № {doc.number}? Документ уйдёт во вкладку «Отменённые».
          </span>
          <button type="button" disabled={editingBlocked}
            onClick={() => void act(cancelIncome, 'Поступление не отменено')}>
            Отменить поступление
          </button>
          <button type="button" className="button--ghost" onClick={() => setAskCancel(false)}>
            Не отменять
          </button>
        </p>
      )}
      {actionError !== '' && <p className="note note--error" role="alert">{actionError}</p>}

      <div className="income-layout">
        <div className="income-main">
          {seesMoney && (
            <div className="income-tiles">
              <div className="income-tile">
                <span className="muted">Сумма</span> {doc.amount === null ? '' : money(doc.amount)}
              </div>
              <div className="income-tile"><span className="muted">Наклад. расх.</span> {money(doc.overhead ?? 0)}</div>
            </div>
          )}
          <dl className="income-fields">
            <dt>Поставка</dt><dd>{doc.supply ?? '- Не выбрана -'}</dd>
            <dt>Склад оприходования</dt><dd>{doc.warehouse}</dd>
            <dt>Комментарий к поступлению</dt><dd>{doc.note ?? ''}</dd>
          </dl>

          {draft && !adding && (
            <button type="button" className="button--ghost" disabled={editingBlocked} onClick={() => setAdding(true)}>
              + Добавить
            </button>
          )}
          {draft && editable && adding && (
            <div className="row">
              <button type="button" className="button--ghost" onClick={() => setUsedGoods(true)}>Б/У товары</button>
              <button type="button" className="button--ghost" onClick={() => { setUsedGoods(false); setNewGoods(true); }}>Новые товары</button>
            </div>
          )}
          {draft && editable && newGoods && (
            <NewIncomeGoods editorToken={editorToken} incomeId={doc.id} existingIds={doc.lines.map((line) => line.partId)}
              seesMoney={seesMoney} onAdded={setDoc} onClose={() => { setNewGoods(false); setAdding(false); }} />
          )}
          {draft && editable && adding && usedGoods && !newGoods && (
            <AddItemForm
              incomeId={doc.id}
              editorToken={editorToken}
              seesMoney={seesMoney}
              onAdded={(next) => setDoc(next)}
              onClose={() => { setAdding(false); setUsedGoods(false); }}
            />
          )}

          {doc.lines.length === 0 ? (
            <p className="note">Товаров в документе нет</p>
          ) : (
            <div>
              {[...new Set(doc.lines.map((line) => line.condition))].map((condition) => (
                <div key={condition ?? 'unknown'}>
                  {condition !== null && <h4>{condition === 'NEW' ? 'Новые' : condition === 'CONTRACT' ? 'Контрактные' : condition === 'USED' ? 'Б/У товары' : CONDITION[condition]}</h4>}
                  <div className="table-scroll"><table className="report">
                    <thead>
                      <tr>
                        <th className="num">Номер</th>
                        <th>Наименование</th>
                        <th className="num">Кол-во</th>
                        {seesMoney && <th className="num">Закупочная цена</th>}
                        {seesMoney && <th className="num">Накладные расходы</th>}
                      </tr>
                    </thead>
                    <tbody>
                      {doc.lines.filter((line) => line.condition === condition).map((line) => (
                        <tr key={line.partId}>
                          <td className="num">{line.number}</td>
                          {/* Состояние в наименовании уже стоит пометкой («(б/у)»,
                              задача 0336) — второе слово рядом было бы повтором. */}
                          <td>{line.title}</td>
                          <td className="num">{line.qty}</td>
                          {seesMoney && <td className="num">{line.cost === null ? '' : money(line.cost)}</td>}
                          {seesMoney && <td className="num">{line.overhead == null ? '' : money(line.overhead)}</td>}
                        </tr>
                      ))}
                    </tbody>
                  </table></div>
                </div>
              ))}
            </div>
          )}
        </div>
        <aside className="income-side">
          <h3>История документа</h3>
          <History entries={doc.history} />
        </aside>
      </div>
    </section>
  );
}

function History({ entries }: { entries: IncomeHistoryEntry[] }) {
  if (entries.length === 0) return <p className="note">Нет истории</p>;
  return (
    <ul className="income-history">
      {entries.map((entry, i) => (
        <li key={i}>
          <div>{entry.text}{entry.partTitle !== null && <span className="muted"> · {entry.partTitle}</span>}</div>
          <div className="muted">{dayTime(entry.at)}{entry.author !== null && ` · ${entry.author}`}</div>
        </li>
      ))}
    </ul>
  );
}

/**
 * Позиция черновика: то, без чего строки в документе нет. Поля формы «Б/У
 * товары» целиком — задача 0362; здесь наименование, количество, цены, заметка.
 */
function AddItemForm({ incomeId, editorToken, onAdded, onClose, seesMoney }: {
  incomeId: number;
  editorToken: string;
  /** Без права закупочную цену не вводят: ввести и не увидеть потом — хуже, чем не ввести. */
  seesMoney: boolean;
  onAdded: (next: Income) => void;
  onClose: () => void;
}) {
  const [rawName, setRawName] = useState('');
  const [quantity, setQuantity] = useState('1');
  const [price, setPrice] = useState('');
  const [costPrice, setCostPrice] = useState('');
  const [note, setNote] = useState('');
  // Ключ позиции: новый на каждую добавленную, прежний при повторе после отказа.
  const [requestId, setRequestId] = useState(newRequestId);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const mounted = useMounted();

  const qty = Number(quantity);
  const obstacle = rawName.trim() === '' ? 'Впишите наименование'
    : !Number.isFinite(qty) || qty <= 0 ? 'Количество — число больше нуля'
      : null;

  async function submit(event: FormEvent): Promise<void> {
    event.preventDefault();
    if (obstacle !== null) return;
    setBusy(true);
    setError('');
    try {
      const next = await addIncomeItem(incomeId, {
        rawName: rawName.trim(),
        quantity: qty,
        price: price.trim() === '' ? null : Number(price),
        costPrice: costPrice.trim() === '' ? null : Number(costPrice),
        note: note.trim() === '' ? null : note.trim(),
        requestId,
      }, editorToken);
      if (!mounted.current) return;
      onAdded(next);
      setRawName('');
      setQuantity('1');
      setPrice('');
      setCostPrice('');
      setNote('');
      setRequestId(newRequestId());
    } catch (cause) {
      if (mounted.current) setError(describe(cause, 'Позиция не добавлена'));
    } finally {
      if (mounted.current) setBusy(false);
    }
  }

  return (
    <form className="card" onSubmit={(e) => void submit(e)} aria-label="Новая позиция">
      <div className="row">
        <label className="field">Наименование
          <input value={rawName} onChange={(e) => setRawName(e.target.value)} />
        </label>
        <label className="field">Кол-во
          <input inputMode="decimal" value={quantity} onChange={(e) => setQuantity(e.target.value)} />
        </label>
        <label className="field">Цена
          <input inputMode="decimal" value={price} onChange={(e) => setPrice(e.target.value)} />
        </label>
        {seesMoney && (
          <label className="field">Закупочная цена
            <input inputMode="decimal" value={costPrice} onChange={(e) => setCostPrice(e.target.value)} />
          </label>
        )}
        <label className="field">Заметка
          <input value={note} onChange={(e) => setNote(e.target.value)} />
        </label>
      </div>
      {error !== '' && <p className="note note--error">{error}</p>}
      <div className="row">
        <button type="submit" disabled={busy || obstacle !== null}>Добавить</button>
        <button type="button" className="button--ghost" onClick={onClose}>Закрыть</button>
      </div>
      {obstacle !== null && <p className="note">{obstacle}</p>}
    </form>
  );
}

/** «Черновик от 16 окт в 13:27», «Выполнен 16 окт в 13:27», «Отменён». */
function stateLine(doc: Income): string {
  if (doc.status === 'DRAFT') return `Черновик от ${dayTime(doc.createdAt)}`;
  if (doc.status === 'DONE') {
    const word = incomeStatusWord(doc.status, doc.deleted);
    return doc.completedAt === null ? word : `${word} ${dayTime(doc.completedAt)}`;
  }
  return incomeStatusWord(doc.status);
}

/** «16 окт в 13:27» — момент с часовым поясом, поэтому `new Date`. */
export function dayTime(iso: string): string {
  const at = new Date(iso);
  const hh = String(at.getHours()).padStart(2, '0');
  const mm = String(at.getMinutes()).padStart(2, '0');
  return `${at.getDate()} ${MONTHS[at.getMonth()]} в ${hh}:${mm}`;
}

function money(value: number): string {
  return count(Math.round(value * 100) / 100);
}

function describe(cause: unknown, fallback: string): string {
  return cause instanceof ApiError && cause.message ? cause.message : fallback;
}
