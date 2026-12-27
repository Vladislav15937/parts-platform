import { useEffect, useState } from 'react';
import { ApiError, request } from '../api/client';
import type { Deal } from '../sales/sales';
import { listWarehouses, type Warehouse } from '../organization/warehouses';
import { useMounted } from '../ui/useMounted';

export function needsMove(deal: Deal) {
  return deal.items.some(i => i.status === 'IN_TRANSIT' ||
    (i.status === 'RESERVED' && deal.warehouseId != null && i.warehouseId !== deal.warehouseId));
}

interface State { requested: boolean; assigned: boolean }

export function DealPickup({ deal, canSell, onChanged }: {
  deal: Deal; canSell: boolean; onChanged: (deal: Deal) => void;
}) {
  const [warehouses, setWarehouses] = useState<Warehouse[] | null>(null);
  const [state, setState] = useState<State | null>(null);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const mounted = useMounted();
  useEffect(() => {
    let current = true;
    Promise.all([listWarehouses(), canSell ? request<State>(`/api/deals/${deal.id}/moves`) : null])
      .then(([found, status]) => {
        if (current) { setWarehouses(found); setState(status); }
      }).catch(() => { if (current) setError('Не удалось загрузить склад выдачи'); });
    return () => { current = false; };
  }, [deal.id, canSell]);

  async function act(warehouseId?: number) {
    setBusy(true);
    setError('');
    try {
      if (warehouseId != null) {
        const updated = await request<Deal>(`/api/deals/${deal.id}/pickup`,
          { method: 'POST', body: { warehouseId } });
        if (mounted.current) onChanged(updated);
      } else {
        const updated = state?.requested
          ? await request<State>(`/api/deals/${deal.id}/moves/cancel`, { method: 'POST' })
          : await request<State>(`/api/deals/${deal.id}/moves`, { method: 'POST' });
        if (mounted.current) setState(updated);
      }
    } catch (cause) {
      if (mounted.current) setError(cause instanceof ApiError ? cause.message : 'Не удалось изменить перемещение');
    } finally { if (mounted.current) setBusy(false); }
  }

  return <>
    {error && <p className="note note--error">{error}</p>}
    {warehouses === null ? !error && <p>Загружаем…</p> : (
      <div className="row">
        <label className="field">Склад выдачи
          <select value={deal.warehouseId ?? ''} disabled={!canSell || busy || state?.requested}
            onChange={event => void act(Number(event.target.value))}>
            <option value="" disabled>- Не выбран -</option>
            {warehouses.map(w => <option key={w.id} value={w.id}>{w.name}</option>)}
          </select>
        </label>
        {needsMove(deal) && <>
          <span>{state?.requested ? 'Ожидает перемещения' : 'Требует перемещения'}</span>
          <button type="button" disabled={!canSell || busy || state?.assigned} onClick={() => void act()}>
            {state?.requested ? 'Отменить перемещение' : 'Запросить перемещение'}
          </button>
          {!canSell && <span>Нет права «Продавать»</span>}
          {state?.assigned && <span>Товар уже в документе перемещения</span>}
        </>}
      </div>
    )}
  </>;
}
