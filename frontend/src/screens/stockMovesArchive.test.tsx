import { afterEach, describe, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { rightsAs } from '../test/rights';
import type { CatalogRow } from '../inventory/catalog';
import { StockMovesScreen } from './StockMovesScreen';

// Документ остаётся после продажи до нуля и ручной архивации. Рабочие
// каталоги честно пусты: ссылка документа не должна зависеть от продажи.
describe('историческая ссылка перевозки', () => {
  afterEach(() => { cleanup(); vi.unstubAllGlobals(); });

  it.each(['PART', 'WHEEL'])('открывает архивный %s и его историю без редактирования', async line => {
    const queries = fixture(line, true);
    await openLine();
    expect(await screen.findByRole('heading', { name: row().title })).toBeTruthy();
    expect(screen.queryByText('Позиция не найдена — возможно, удалена')).toBeNull();
    expect(screen.getByRole('button', { name: 'Вернуть из архива' })).toBeTruthy();
    expect(screen.queryByRole('button', { name: 'Изменить' })).toBeNull();
    fireEvent.click(screen.getByRole('button', { name: 'История' }));
    await waitFor(() => expect(queries.some(q => q.endsWith('/42/history'))).toBe(true));
    const catalog = queries.filter(q => q.startsWith('/api/parts/catalog?'));
    expect(catalog).toHaveLength(2);
    const archive = new URL(catalog[1]!, 'http://local').searchParams;
    expect(archive.get('archived')).toBe('true');
    expect(archive.get('filter')).toBe('code:B-40219');
    expect(archive.get('missing')).toBe('true');
    expect(archive.get('size')).toBe('1');
    expect(new URL(catalog[0]!, 'http://local').searchParams.has('archived')).toBe(false);
  });

  it.each(['PART', 'WHEEL'])('сохраняет открытие рабочего %s без запроса архива', async line => {
    const queries = fixture(line, false);
    await openLine();
    expect(await screen.findByRole('heading', { name: row().title })).toBeTruthy();
    expect(screen.getByRole('button', { name: 'В архив' })).toBeTruthy();
    expect(queries.some(q => new URL(q, 'http://local').searchParams.has('archived'))).toBe(false);
  });

  it('показывает отказ чтения вместо обхода через другой каталог', async () => {
    const queries = fixture('PART', true, true);
    await openLine();
    expect(await screen.findByText('Нет права читать склад')).toBeTruthy();
    expect(queries.some(q => q.startsWith('/api/wheels?'))).toBe(false);
    expect(screen.queryByRole('button', { name: 'Вернуть из архива' })).toBeNull();
  });
});

async function openLine() {
  render(<StockMovesScreen rights={rightsAs('OWNER')} />);
  fireEvent.click(await screen.findByText('Дальний'));
  fireEvent.click(await screen.findByText(row().title));
}

function fixture(line: string, archived: boolean, forbidden = false): string[] {
  const queries: string[] = [];
  vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL) => {
    const url = String(input);
    queries.push(url);
    if (url === '/api/stock/moves') return json([{ id: 7, number: 7,
      createdAt: '2026-12-27T12:00:00Z', fromWarehouse: 'Основной',
      toWarehouse: 'Дальний', lines: 1, note: null, author: 'Владелец' }]);
    if (url.endsWith('/7/lines')) return json([{ partId: 42, number: 300042,
      publicCode: row().code, title: row().title, qty: 2 }]);
    if (url.startsWith('/api/parts/catalog?')) {
      if (forbidden) return json({ message: 'Нет права читать склад' }, 403);
      const archive = new URL(url, 'http://local').searchParams.get('archived') === 'true';
      const found = archive ? archived : !archived && line === 'PART';
      return json({ total: found ? 1 : 0, rows: found ? [row()] : [],
        warehouses: [{ id: 2, name: 'Основной' }], filterable: [] });
    }
    if (url.startsWith('/api/wheels?')) {
      const missing = new URL(url, 'http://local').searchParams.get('missing') === 'true';
      const found = missing && !archived && line === 'WHEEL';
      return json({ total: found ? 1 : 0, rows: found ? [{ wheel: {
        ...row(), publicCode: row().code, qty: 0 }, photoUrl: null }] : [],
        warehouses: [{ id: 2, name: 'Основной' }] });
    }
    if (url.endsWith('/history')) return json({ changes: [], movements: [], intake: null, supply: null });
    return json([]);
  }));
  return queries;
}

function json(value: unknown, status = 200) {
  return new Response(JSON.stringify(value), { status, headers: { 'Content-Type': 'application/json' } });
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
