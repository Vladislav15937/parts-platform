import { useEffect, useRef, useState } from 'react';
import { ApiError } from '../api/client';
import { registerSupply } from '../intake/donors';
import type { SupplyRef } from '../reference/reference';
import { useMounted } from '../ui/useMounted';
import { DonorSelect } from './DonorCard';
import { supplyLabel, supplyOptionName } from './SupplyList';

export function DonorSupplyPicker({ supplies, value, online, disabled, onChange, onAdded }: {
  supplies: SupplyRef[];
  value: number | null;
  online: boolean;
  disabled: boolean;
  onChange: (id: number | null) => void;
  onAdded: () => void;
}) {
  const [open, setOpen] = useState(false);
  const [added, setAdded] = useState<{ id: number; name: string }[]>([]);
  // Ответ на создание приходит раньше справочника. Даже при отказе обновления
  // приёмщик видит и может выбрать все поставки, заведённые за этот заход.
  const options = [
    ...added.filter((a) => !supplies.some((s) => s.id === a.id)),
    ...supplies.map((s) => ({ id: s.id, name: supplyOptionName(s) })),
  ];
  return <>
    <DonorSelect label="Поставка" value={value} empty="не указана" search="Поиск поставки"
                 options={options} currentTitle={null} disabled={disabled} onChange={onChange}>
      <button type="button" className="button--ghost" disabled={!online} onClick={() => setOpen(true)}>
        + Новая поставка
      </button>
    </DonorSelect>
    {open && <NewSupplyDialog online={online} onClose={() => setOpen(false)} onAdded={(supply) => {
      setAdded((list) => [supply, ...list.filter((item) => item.id !== supply.id)]);
      onChange(supply.id);
      setOpen(false);
      onAdded();
    }} />}
  </>;
}

function NewSupplyDialog({ online, onClose, onAdded }: {
  online: boolean;
  onClose: () => void;
  onAdded: (supply: { id: number; name: string }) => void;
}) {
  const dialog = useRef<HTMLDialogElement>(null);
  const mounted = useMounted();
  const [number, setNumber] = useState('');
  const [kind, setKind] = useState('CONTAINER');
  const [supplier, setSupplier] = useState('');
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  useEffect(() => { dialog.current?.showModal(); }, []);

  async function submit(event: React.FormEvent) {
    event.preventDefault();
    if (busy || !online || !number.trim()) return;
    setBusy(true);
    setError('');
    const supplierName = supplier.trim() || null;
    try {
      const created = await registerSupply(number.trim(), kind, supplierName);
      // Повтор номера возвращает существующую поставку. Имя поставщика
      // приходит только в справочнике и может отличаться от введённого.
      if (mounted.current) onAdded({ id: created.id, name: supplyLabel({ number: created.number, kind }) });
    } catch (cause) {
      if (mounted.current) setError(cause instanceof ApiError ? cause.message : 'Поставку завести не удалось');
    } finally {
      if (mounted.current) setBusy(false);
    }
  }

  return <dialog ref={dialog} className="modal modal--short" aria-label="Новая поставка"
                 onCancel={(event) => { event.preventDefault(); if (!busy) onClose(); }}>
    <form onSubmit={(event) => void submit(event)}>
      <h3>Новая поставка</h3>
      <label>Название<input autoFocus disabled={busy} value={number} onChange={(e) => setNumber(e.target.value)} /></label>
      <details>
        <summary>Вид и поставщик</summary>
        <label>Вид
          <select value={kind} disabled={busy} onChange={(e) => setKind(e.target.value)}>
            <option value="CONTAINER">Контейнер</option>
            <option value="PURCHASE">Закупка</option>
            <option value="OTHER">Поставка</option>
          </select>
        </label>
        <label>Поставщик<input value={supplier} disabled={busy} onChange={(e) => setSupplier(e.target.value)} /></label>
      </details>
      {error && <p role="alert" className="note note--error">{error}</p>}
      <div className="row">
        <button type="button" className="button--ghost" disabled={busy} onClick={onClose}>Закрыть</button>
        <button type="submit" disabled={!online || busy || !number.trim()}>Добавить</button>
      </div>
    </form>
  </dialog>;
}
