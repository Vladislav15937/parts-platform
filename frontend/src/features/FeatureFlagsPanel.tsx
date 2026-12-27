import { useEffect, useState } from 'react';
import type { TenantAccess } from '../admin/adminApi';
import { momentText } from '../organization/adminAccess';
import { useMounted } from '../ui/useMounted';
import { changeFeature, featureFlags, featureHistory, modeTitle,
  type FeatureFlag, type FeatureHistory, type FeatureMode } from './featureApi';

export function FeatureFlagsPanel({ tenants }: { tenants: TenantAccess[] }) {
  const [flags, setFlags] = useState<FeatureFlag[] | null>(null);
  const [error, setError] = useState('');
  const mounted = useMounted();
  useEffect(() => {
    void featureFlags().then((rows) => { if (mounted.current) setFlags(rows); })
      .catch(() => { if (mounted.current) setError('Список возможностей не загрузился — обновите страницу.'); });
  }, [mounted]);
  return <section className="card">
    <h3>Включение возможностей</h3>
    <p className="note">Переключение действует без выкладки. «Для своих» — только выбранные компании пилота.
      Срок — дата удаления развилки из кода; автоматически возможность не выключается.</p>
    {error && <p className="note note--error">{error}</p>}
    {flags === null && !error && <p>Загружаем возможности…</p>}
    {flags?.length === 0 && <p>Возможностей за признаком нет.</p>}
    {flags?.map((flag) => <FlagEditor key={flag.key} initial={flag} tenants={tenants} />)}
  </section>;
}

function FlagEditor({ initial, tenants }: { initial: FeatureFlag; tenants: TenantAccess[] }) {
  const [flag, setFlag] = useState(initial);
  const [saved, setSaved] = useState(initial);
  const [history, setHistory] = useState<FeatureHistory | null>(null);
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);
  const mounted = useMounted();
  const blocked = !flag.owner.trim() ? 'Укажите владельца признака.'
    : !flag.reviewOn ? 'Укажите срок удаления признака.'
    : flag.mode === 'PILOT' && flag.pilotCodes.length === 0 ? 'Выберите хотя бы одну компанию пилота.' : '';
  return <form noValidate className="card" onSubmit={(event) => { event.preventDefault(); void save(); }}>
    <h4>{initial.title}</h4>
    <p>Сейчас: {modeTitle(saved.mode)}. {saved.changedBy === null ? 'Начальное состояние'
      : `${saved.changedBy} · ${momentText(saved.changedAt)}`}</p>
    <label className="field">Режим
      <select value={flag.mode} onChange={(e) => setFlag({ ...flag, mode: e.target.value as FeatureMode })}>
        <option value="ENABLED">Включена</option><option value="DISABLED">Выключена</option>
        <option value="PILOT">Для своих</option>
      </select>
    </label>
    <label className="field">Владелец признака
      <input required maxLength={200} value={flag.owner} onChange={(e) => setFlag({ ...flag, owner: e.target.value })} />
    </label>
    <label className="field">Срок удаления признака
      <input required type="date" value={flag.reviewOn} onChange={(e) => setFlag({ ...flag, reviewOn: e.target.value })} />
    </label>
    {flag.reviewOn < localToday() && <p className="note note--error">Срок удаления признака прошёл — согласуйте удаление развилки.</p>}
    {flag.mode === 'PILOT' && <fieldset><legend>Компании пилота</legend>
      {tenants.length === 0 && <p>Компаний в ячейке нет.</p>}
      {tenants.map((tenant) => <label className="field" key={tenant.code}>
        <input type="checkbox" checked={flag.pilotCodes.includes(tenant.code)}
          onChange={(e) => setFlag({ ...flag, pilotCodes: e.target.checked
            ? [...flag.pilotCodes, tenant.code] : flag.pilotCodes.filter((code) => code !== tenant.code) })} />
        {tenant.companyName} ({tenant.code})
      </label>)}
    </fieldset>}
    {error && <p role="alert" className="note note--error">{error}</p>}
    <div className="row">
      <button disabled={busy || Boolean(blocked)}>Сохранить включение</button>
      <button type="button" className="button--ghost" disabled={busy} onClick={() => void loadHistory()}>Кто переключал</button>
    </div>
    {blocked && <p className="note">{blocked}</p>}
    {history && <div><p>Показано {history.items.length} из {history.total} переключений.</p>
      {history.items.length === 0 && <p>Переключений ещё не было.</p>}
      <ul>{history.items.map((entry, index) => <li key={`${entry.changedAt}-${index}`}>
        {momentText(entry.changedAt)} · {entry.changedBy} · {modeTitle(entry.mode)}
        {entry.pilotCodes && ` · Компании пилота: ${entry.pilotCodes}`} · Владелец: {entry.owner}
        {' · Срок: '}{dateText(entry.reviewOn)}
      </li>)}</ul>
    </div>}
  </form>;

  async function save() {
    if (busy || blocked) return;
    setBusy(true); setError('');
    try {
      await changeFeature(flag);
      const rows = await featureFlags();
      const next = rows.find((row) => row.key === flag.key);
      if (mounted.current && next) { setFlag(next); setSaved(next); setHistory(null); }
    } catch (cause) {
      if (mounted.current) setError(cause instanceof Error ? cause.message : 'Переключение не сохранено');
    } finally { if (mounted.current) setBusy(false); }
  }
  async function loadHistory() {
    setBusy(true); setError('');
    try { const rows = await featureHistory(flag.key); if (mounted.current) setHistory(rows); }
    catch { if (mounted.current) setError('Журнал переключений не загрузился'); }
    finally { if (mounted.current) setBusy(false); }
  }
}
function localToday() {
  const now = new Date();
  return `${now.getFullYear()}-${String(now.getMonth() + 1).padStart(2, '0')}-${String(now.getDate()).padStart(2, '0')}`;
}
function dateText(date: string) { return date.split('-').reverse().join('.'); }
