import type { CatalogRow } from './catalog';

/**
 * Сколько на складе, которое можно продать, и сколько отложено под клиента
 * (задача 0367): «0 (1)» — свободно ноль, в скобках один в резерве.
 *
 * <p>Без резерва — одно число, как раньше; нет записи об остатке — прочерк:
 * «на этом складе её нет» и «есть ноль штук» читаются по-разному. Скобки —
 * отдельный элемент своего цвета, а не часть строки: тем же цветом
 * подсвечена строка (`row--held`), это один знак «отложено».
 */
export function StockCount({ stock, reserved, warehouseId, inTransit }: {
  stock: Record<string, number>;
  reserved?: Record<string, number> | undefined;
  warehouseId: number;
  inTransit?: Record<string, number> | undefined;
}) {
  const key = String(warehouseId);
  const total = stock[key];
  const held = Number(reserved?.[key] ?? 0);
  const moving = Number(inTransit?.[key] ?? 0);
  const available = total === undefined ? <>—</> : held <= 0 ? <>{total}</> : <>
    {Number(total) - held}
    <span className="stock-held" title="Отложено под клиента"> ({held})</span>
  </>;
  // Даже при выключении возможности в рейсе товар ещё не поступил.
  if (!moving) return available;
  return <span style={{ display: 'inline-grid', gridTemplateColumns: 'auto auto', gap: '0.6em' }}>
    <span>{available}</span>
    <span>В пути {moving.toLocaleString('ru-RU')}</span>
  </span>;
}

/** Есть ли у позиции хоть где-то отложенное: по этому подсвечивается строка. */
export function hasHeld(row: CatalogRow): boolean {
  return Object.values(row.reserved ?? {}).some((value) => Number(value) > 0);
}
