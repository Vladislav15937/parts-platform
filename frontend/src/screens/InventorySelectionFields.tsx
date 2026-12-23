import type { Reference } from '../reference/reference';
import type { InventorySelection } from '../inventory/inventory';
import { SIDE_FR_FILTER, SIDE_LR_FILTER } from '../inventory/catalog';
import { WHEEL_KINDS } from '../inventory/wheels';

const MODES = [
  ['LOCATION', 'Часть склада'], ['PARTS', 'Автозапчасти'], ['WHEELS', 'Шины и диски'],
] as const;
const ADDRESS = [['zone', 'Зона'], ['row', 'Ряд'], ['section', 'Секция'], ['shelf', 'Полка']] as const;

export function InventorySelectionFields({ reference, warehouseId, onWarehouse, selection, onSelection, cell, onCell }: {
  reference: Reference;
  warehouseId: string;
  onWarehouse(value: string): void;
  selection: InventorySelection;
  onSelection(value: InventorySelection): void;
  cell: string;
  onCell(value: string): void;
}) {
  function address(index: number, value: string): void {
    const changed: InventorySelection = { mode: 'LOCATION' };
    ADDRESS.forEach(([key], at) => {
      const current = at === index ? (value === '' ? undefined : Number(value)) : selection[key];
      if (at <= index && current !== undefined) changed[key] = current;
    });
    onCell('');
    onSelection(changed);
  }
  const cells = reference.warehouses.find((w) => w.id === Number(warehouseId))?.cells ?? [];
  return <>
    <div className="tabs">
      {MODES.map(([mode, label]) => <button key={mode} type="button"
        className={selection.mode === mode ? 'tab tab--active' : 'tab'}
        onClick={() => { onSelection({ mode }); onCell(''); }}>{label}</button>)}
    </div>
    <label>Склад
      <select value={warehouseId} onChange={(e) => {
        onWarehouse(e.target.value);
        if (selection.mode === 'LOCATION') onSelection({ mode: 'LOCATION' });
      }}>
        <option value="">{selection.mode === 'LOCATION' ? 'Любой' : '— выберите склад —'}</option>
        {reference.warehouses.map((w) => <option key={w.id} value={w.id}>{w.name}</option>)}
      </select>
    </label>
    {selection.mode === 'LOCATION' && <>
      {ADDRESS.map(([key, title], index) => <label key={key}>{title}
        <select value={selection[key] ?? ''}
          disabled={warehouseId === '' || (index > 0 && selection[ADDRESS[index - 1]![0]] === undefined)}
          onChange={(e) => address(index, e.target.value)}>
          <option value="">Любой</option>
          {Array.from({ length: 100 }, (_, n) => <option key={n} value={n}>{n}</option>)}
        </select>
      </label>)}
      <label>Ячейка
        <select value={cell} disabled={warehouseId === ''}
          onChange={(e) => { onSelection({ mode: 'LOCATION' }); onCell(e.target.value); }}>
          <option value="">Любая</option>
          {cells.map((c) => <option key={c.id} value={c.id}>{c.code}</option>)}
          <option value="none">Без адреса</option>
        </select>
      </label>
    </>}
    {selection.mode === 'PARTS' && <>
      <label>Наименование
        <select value={selection.partNameId ?? ''} onChange={(e) => {
          const { partNameId: ignored, ...rest } = selection;
          onSelection(e.target.value === '' ? rest : { ...rest, partNameId: Number(e.target.value) });
        }}>
          <option value="">Любое</option>
          {reference.partNames.map((name) => <option key={name.id} value={name.id}>{name.name}</option>)}
        </select>
      </label>
      <fieldset><legend>Расположение</legend>
        {([['sideFr', 'Передний / задний', SIDE_FR_FILTER], ['sideLr', 'Левый / правый', SIDE_LR_FILTER]] as const).map(([key, title, words]) =>
          <label key={key}>{title}<select value={selection[key] ?? ''} onChange={(e) => {
            const changed = { ...selection };
            if (e.target.value === '') delete changed[key]; else changed[key] = e.target.value;
            onSelection(changed);
          }}><option value="">Любой</option>
            {Object.entries(words).filter(([code]) => code !== 'BOTH').map(([code, word]) => <option key={code} value={code}>{word}</option>)}
          </select></label>)}
      </fieldset>
    </>}
    {selection.mode === 'WHEELS' && <label>Тип колеса
      <select value={selection.wheelKind ?? ''} onChange={(e) => {
        const changed = { ...selection };
        if (e.target.value === '') delete changed.wheelKind; else changed.wheelKind = e.target.value;
        onSelection(changed);
      }}><option value="">Любой</option>
        {WHEEL_KINDS.map(({ code, name: word }) => <option key={code} value={code}>{word}</option>)}
      </select>
    </label>}
  </>;
}
