import { rightsAs } from '../test/rights';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';

import { PartCard } from './PartCard';
import { CatalogScreen } from './CatalogScreen';
import type { CatalogRow, Warehouse } from '../inventory/catalog';

describe('архив позиции', () => {
  let writes: unknown[];
  let fits: unknown[];
  let catalogQueries: URLSearchParams[];
  let archiveReply: () => Response;
  beforeEach(() => {
    writes = [];
    fits = [];
    catalogQueries = [];
    archiveReply = () => new Response(null, { status: 204 });
    vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      if (String(input).startsWith('/api/parts/catalog?')) {
        catalogQueries.push(new URLSearchParams(String(input).split('?')[1]));
        return json({ total: 0, rows: [], warehouses: [], filterable: [] });
      }
      if (String(input).endsWith('/archive')) {
        writes.push(JSON.parse(String(init?.body)));
        return archiveReply();
      }
      return json(String(input).endsWith('/applicability') ? fits : []);
    }));
  });
  afterEach(() => { cleanup(); vi.unstubAllGlobals(); });
  it('владелец архивирует нулевой остаток и перечитывает склад', async () => {
    const changed = vi.fn();
    render(<PartCard {...props(row())} rights={rightsAs('OWNER')} onChanged={changed} />);
    fireEvent.click(await screen.findByRole('button', { name: 'В архив' }));
    await waitFor(() => expect(changed).toHaveBeenCalledOnce());
    expect(writes).toEqual([{ archived: true, confirmed: false }]);
  });
  it('показывает отказ сервера при остатке и не сообщает об успешном архиве', async () => {
    const message = 'На складах есть остатки товара. Продайте или спишите его, чтобы переместить в архив.';
    archiveReply = () => json({ message }, 409);
    const changed = vi.fn();
    render(<PartCard {...props(row(2))} rights={rightsAs('OWNER')} onChanged={changed} />);
    fireEvent.click(await screen.findByRole('button', { name: 'В архив' }));
    expect(await screen.findByText(message)).toBeTruthy();
    expect(changed).not.toHaveBeenCalled();
    expect(writes).toEqual([{ archived: true, confirmed: false }]);
    expect(screen.getByRole('button', { name: 'В архив' })).toBeTruthy();
  });
  it('возврат требует подтверждения и сохраняет историю доступной', async () => {
    const confirm = vi.fn().mockReturnValue(false);
    vi.stubGlobal('confirm', confirm);
    // Legacy positive-archive состояние из прежних данных: это возврат,
    // а не успешная установка архива при положительном остатке.
    render(<PartCard {...props(row(1))} rights={rightsAs('OWNER')} archived />);
    fireEvent.click(await screen.findByRole('button', { name: 'Вернуть из архива' }));
    expect(writes).toEqual([]);
    confirm.mockReturnValue(true);
    fireEvent.click(screen.getByRole('button', { name: 'Вернуть из архива' }));
    await waitFor(() => expect(writes).toEqual([{ archived: false, confirmed: true }]));
    expect(screen.getByRole('button', { name: 'История' })).toBeTruthy();
    expect(screen.queryByRole('button', { name: 'Изменить' })).toBeNull();
    expect(screen.queryByText(/попросите владельца/)).toBeNull();
  });
  it('архивная применимость доступна для чтения без удаления', async () => {
    fits = [{ id: 8, brand: 'Toyota', model: 'Camry', generation: null,
      yearFrom: null, yearTo: null, verified: true }];
    // Defensive read существующей архивной позиции, запросов архива нет.
    render(<PartCard {...props(row(1))} rights={rightsAs('OWNER')} archived />);
    fireEvent.click(await screen.findByRole('button', { name: 'Применимость' }));
    const remove = await screen.findByRole('button', { name: 'убрать' });
    expect((remove as HTMLButtonElement).disabled).toBe(true);
    expect(writes).toEqual([]);
  });
  it('архив включает отсутствующие без неработающего переключателя', async () => {
    render(<CatalogScreen rights={rightsAs('OWNER')} />);
    expect(screen.getByLabelText('отсутствующие')).toBeTruthy();
    fireEvent.click(screen.getByRole('button', { name: 'Архив' }));
    await waitFor(() => expect(catalogQueries.some(q => q.get('archived') === 'true'
      && q.get('missing') === 'true')).toBe(true));
    expect(screen.queryByLabelText('отсутствующие')).toBeNull();
  });
  it('сотрудник видит причину и не распоряжается архивом', async () => {
    render(<PartCard {...props(row())} />);
    expect((await screen.findByRole('button', { name: 'В архив' }) as HTMLButtonElement).disabled).toBe(true);
    expect(screen.getByText('Архивом распоряжается владелец разборки')).toBeTruthy();
    expect(writes).toEqual([]);
  });
});
const WAREHOUSES: Warehouse[] = [{ id: 2, name: 'Ткацкая' }];

function props(row: CatalogRow) {
  return {
    row,
    warehouses: WAREHOUSES,
    rights: rightsAs('STOREKEEPER'),
    onClose: () => {},
    onChanged: () => {},
  };
}

function row(qty = 0): CatalogRow {
  return {
    id: 42,
    number: 300042,
    code: 'B-40219',
    title: 'Фара левая Toyota Camry',
    qualityGrade: null,
    condition: null,
    brand: 'Toyota',
    model: 'Camry',
    generation: null,
    yearFrom: null,
    yearTo: null,
    body: null,
    engine: null,
    year: null,
    donorCode: null,
    price: 12500,
    installationPrice: null,
    color: null,
    description: null,
    note: null,
    manufacturer: null,
    marking: null,
    section: null,
    cellCode: null,
    sideLr: null,
    sideFr: null,
    qty,
    oem: null,
    crosses: null,
    photoUrl: null,
    supply: null,
    equipment: null,
    partName: null,
    published: null,
    barcode: null,
    legacyCode: null, dromAdNumber: null,
    videoUrl: null,
    textBlock: null,
    weightKg: null,
    dimensions: null,
    packageDimensions: null,
    packageWeightKg: null,
    createdAt: null,
    updatedAt: null,
    updatedByName: null,
    priceChangedAt: null,
    priceChangedByName: null,
    photoCount: 0,
    stock: { '2': qty },
  };
}

function json(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'Content-Type': 'application/json' },
  });
}
