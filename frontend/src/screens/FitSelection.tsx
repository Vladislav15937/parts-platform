import { useState } from 'react';
import type { Applicability } from '../inventory/catalog';
import { addApplicability } from '../inventory/catalog';
import { ApiError } from '../api/client';
import { useMounted } from '../ui/useMounted';

/** Отметки читаются из ответа записи: после перезагрузки показывается тот же выбор. */
export function FitSelection({ partId, fit, engineMatters, editable, onSaved, onBusyChange }: {
  partId: number; fit: Applicability; engineMatters: boolean; editable: boolean;
  onSaved: (fits: Applicability[]) => void;
  onBusyChange?: (busy: boolean) => void;
}) {
  const mounted = useMounted();
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState('');
  const selection = fit.selection;
  if (!selection) return null;

  async function toggle(kind: 'bodyIds' | 'motorIds', id: number): Promise<void> {
    if (!selection || fit.brandId === undefined) return;
    const chosen = selection[kind];
    const next = chosen.includes(id) ? chosen.filter((value) => value !== id) : [...chosen, id];
    setSaving(true);
    onBusyChange?.(true);
    setError('');
    try {
      const saved = await addApplicability(partId, fit.brandId, fit.modelId ?? null,
        fit.generationId ?? null, kind === 'bodyIds' ? next : selection.bodyIds,
        kind === 'motorIds' ? next : selection.motorIds, fit.id);
      if (mounted.current) onSaved(saved);
    } catch (cause) {
      if (mounted.current) setError(cause instanceof ApiError ? cause.message : 'Выбор не сохранён');
    } finally {
      if (mounted.current) { setSaving(false); onBusyChange?.(false); }
    }
  }

  return <div className="fit-selection">
    <fieldset disabled={!editable || saving}>
      <legend>Кузова {selection.bodyIds.length === 0 && '— всё поколение'}</legend>
      {selection.choices.bodies.length === 0 && <span className="muted">Нет кузовов в справочнике поколения</span>}
      {selection.choices.bodies.map((option) => <label key={option.id} className="fit-selection__chip">
        <input type="checkbox" checked={selection.bodyIds.includes(option.id)}
               onChange={() => void toggle('bodyIds', option.id)} />{option.name}
      </label>)}
    </fieldset>
    <fieldset disabled={!editable || saving || !engineMatters}>
      <legend>Двигатели — {!engineMatters ? 'любой двигатель' : selection.motorIds.length === 0 ? 'не выбраны' : 'выбраны'}</legend>
      {engineMatters && selection.motorIds.length === 0 && <p className="muted">В выгрузке — всё поколение</p>}
      {selection.choices.motors.map((option) => <label key={option.id} className="fit-selection__chip">
        <input type="checkbox" checked={selection.motorIds.includes(option.id)}
               onChange={() => void toggle('motorIds', option.id)} />{option.name}
      </label>)}
    </fieldset>
    {saving && <p role="status">Сохраняем выбор…</p>}
    {error && <p role="alert" className="note note--error">{error}</p>}
  </div>;
}
