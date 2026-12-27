import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { InventoryScreen } from './InventoryScreen';
import type { Reference } from '../reference/reference';
import { forgetSession, openSession } from '../inventory/inventory';
import type { InventoryLine } from '../inventory/inventory';

const reference: Reference = {
  loadedAt: new Date().toISOString(), supplies: [], donors: [],
  warehouses: [{ id: 2, name: 'Склад А', cells: [] }, { id: 3, name: 'Склад Б', cells: [] }],
  partNames: [{ id: 42, name: 'Бампер', matched: true, usageCount: 1 }],
};
let requests: { url: string; body: string }[];
let lines: InventoryLine[];

beforeEach(async () => {
  await forgetSession();
  lines = [];
  requests = [];
  vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
    const url = String(input);
    requests.push({ url, body: String(init?.body ?? '') });
    if (url.startsWith('/api/inventory/count')) return json({ count: 1 });
    if (url === '/api/inventory/sessions') {
      const body = JSON.parse(String(init?.body)) as { warehouseId: number | null };
      return json({ id: 17, warehouseId: body.warehouseId, status: 'OPEN', lines: lines.length, counted: 0 });
    }
    if (url.startsWith('/api/inventory/sessions/open')) return json({ id: 17, warehouseId: 2, status: 'OPEN', lines: lines.length, counted: 0 });
    if (url.endsWith('/lines')) return json(lines);
    return json([]);
  }));
});

it('дочерние части адреса открываются по порядку и сбрасываются с родителем', async () => {
  render(<InventoryScreen reference={reference} onCount={vi.fn()} />);
    fireEvent.click(screen.getByRole('button', { name: 'Новая инвентаризация' }));
  const zone = await screen.findByLabelText('Зона');
  const row = screen.getByLabelText('Ряд') as HTMLSelectElement;
  expect((zone as HTMLSelectElement).disabled).toBe(true);
  fireEvent.change(screen.getByLabelText('Склад'), { target: { value: '2' } });
  expect((zone as HTMLSelectElement).disabled).toBe(false);
  expect(row.disabled).toBe(true);
  fireEvent.change(zone, { target: { value: '1' } });
  expect(row.disabled).toBe(false);
  fireEvent.change(row, { target: { value: '3' } });
  expect((screen.getByLabelText('Секция') as HTMLSelectElement).disabled).toBe(false);
  fireEvent.change(zone, { target: { value: '' } });
  expect(row.value).toBe('');
  expect(row.disabled).toBe(true);
  expect((screen.getByLabelText('Секция') as HTMLSelectElement).disabled).toBe(true);
});

it('«Любой» создаёт один документ всех складов без скрытой подстановки первого', async () => {
  render(<InventoryScreen reference={reference} onCount={vi.fn()} />);
    fireEvent.click(screen.getByRole('button', { name: 'Новая инвентаризация' }));
  await screen.findByText('Найдено товаров: 1');
  expect((screen.getByLabelText('Склад') as HTMLSelectElement).value).toBe('');
  fireEvent.click(screen.getByRole('button', { name: 'Показать товары' }));
  await waitFor(() => {
    const opens = requests.filter((request) => request.url === '/api/inventory/sessions');
    expect(opens).toHaveLength(1);
    expect(JSON.parse(opens[0]!.body)).toMatchObject({ warehouseId: null, selection: { mode: 'LOCATION' } });
  });
});

it('две строки одной детали принимают независимый факт, а скан требует явный склад', async () => {
  lines = [2, 3].map((warehouseId) => ({
    partId: 42, warehouseId, warehouseName: warehouseId === 2 ? 'Склад А' : 'Склад Б',
    number: 347, title: 'Фара', cellId: null, cellCode: null,
    qtyExpected: warehouseId === 2 ? '5' : '7', qtyCounted: null,
  }));
  await openSession(null, undefined, { mode: 'LOCATION' });
  const onCount = vi.fn();
  render(<InventoryScreen reference={reference} onCount={onCount} />);
  await screen.findByText('Сессия 17 · посчитано 0 из 2');
  expect((screen.getByRole('button', { name: 'Сканировать деталь' }) as HTMLButtonElement).disabled).toBe(true);
  const rows = screen.getAllByRole('listitem');
  for (const [name, qty] of [['Склад А', '4'], ['Склад Б', '9']] as const) {
    const row = rows.find((element) => element.textContent?.includes(name))!;
    fireEvent.change(within(row).getByPlaceholderText('факт'), { target: { value: qty } });
    fireEvent.click(within(row).getByRole('button', { name: 'Внести' }));
    await waitFor(() => expect(onCount.mock.calls.some((call) => call[2] === qty)).toBe(true));
  }
  expect(onCount.mock.calls.map((call) => [(call[1] as InventoryLine).warehouseId, call[2]]))
    .toEqual([[2, '4'], [3, '9']]);
  fireEvent.change(screen.getByLabelText('Склад подсчёта'), { target: { value: '3' } });
  expect((screen.getByRole('button', { name: 'Сканировать деталь' }) as HTMLButtonElement).disabled).toBe(false);
});

afterEach(() => { cleanup(); vi.unstubAllGlobals(); });

it('три способа выбора: показанное число и документ используют наименование и стороны', async () => {
  render(<InventoryScreen reference={reference} onCount={vi.fn()} />);
    fireEvent.click(screen.getByRole('button', { name: 'Новая инвентаризация' }));
  fireEvent.click(await screen.findByRole('button', { name: 'Автозапчасти' }));
  expect(screen.getByRole('button', { name: 'Часть склада' })).toBeTruthy();
  expect(screen.getByRole('button', { name: 'Шины и диски' })).toBeTruthy();
  fireEvent.change(screen.getByLabelText('Склад'), { target: { value: '2' } });
  fireEvent.change(screen.getByLabelText('Наименование'), { target: { value: '42' } });
  expect(screen.getByRole('option', { name: 'Передний' })).toBeTruthy();
  expect(screen.getByRole('option', { name: 'Левый' })).toBeTruthy();
  fireEvent.change(screen.getByLabelText('Передний / задний'), { target: { value: 'FRONT' } });
  fireEvent.change(screen.getByLabelText('Левый / правый'), { target: { value: 'LEFT' } });
  await screen.findByText('Найдено товаров: 1');
  fireEvent.click(screen.getByRole('button', { name: 'Показать товары' }));
  await waitFor(() => {
    const opened = requests.find((request) => request.url === '/api/inventory/sessions');
    expect(opened).toBeTruthy();
    expect(JSON.parse(opened!.body)).toMatchObject({
      warehouseId: 2, selection: { mode: 'PARTS', partNameId: 42, sideFr: 'FRONT', sideLr: 'LEFT' },
    });
  });
  const preview = requests.filter((request) => request.url.startsWith('/api/inventory/count')).at(-1);
  const query = new URL(preview!.url, 'http://localhost').searchParams;
  expect(Object.fromEntries(query)).toMatchObject({
    warehouseId: '2', mode: 'PARTS', partNameId: '42', sideFr: 'FRONT', sideLr: 'LEFT',
  });
});

function json(body: unknown): Response {
  return new Response(JSON.stringify(body), { headers: { 'Content-Type': 'application/json' } });
}


it.each(['Показать товары', 'Продолжить начатую'])('%s: после удаления локального листа окно выбора не возвращается само', async (action) => {
  render(<InventoryScreen reference={reference} onCount={vi.fn()} />);
  fireEvent.click(screen.getByRole('button', { name: 'Новая инвентаризация' }));
  fireEvent.click(screen.getByRole('button', { name: 'Шины и диски' }));
  fireEvent.change(screen.getByLabelText('Склад'), { target: { value: '2' } });
  fireEvent.change(screen.getByLabelText('Тип колеса'), { target: { value: 'TYRE' } });
  await screen.findByText('Найдено товаров: 1');
  fireEvent.click(screen.getByRole('button', { name: action }));
  fireEvent.click(await screen.findByRole('button', { name: 'Убрать лист с телефона' }));
  await screen.findByRole('button', { name: 'Новая инвентаризация' });
  expect(screen.queryByRole('heading', { name: 'Выберите тип инвентаризации' })).toBeNull();
  expect(requests.filter((request) => request.url === '/api/inventory/sessions')).toHaveLength(action === 'Показать товары' ? 1 : 0);
  fireEvent.click(screen.getByRole('button', { name: 'Новая инвентаризация' }));
  expect(screen.getByRole('heading', { name: 'Выберите тип инвентаризации' })).toBeTruthy();
});


it.each(['нет документа', 'ошибка сервера'])('%s: окно выбора остаётся открытым', async (reason) => {
  vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL) => {
    const url = String(input);
    if (url.startsWith('/api/inventory/count')) return json({ count: 1 });
    if (url.startsWith('/api/inventory/sessions/open')) {
      if (reason === 'нет документа') return new Response(null, { status: 204 });
      return new Response(JSON.stringify({ message: 'Связь с сервером потеряна' }), { status: 500 });
    }
    return json([]);
  }));
  render(<InventoryScreen reference={reference} onCount={vi.fn()} />);
  fireEvent.click(screen.getByRole('button', { name: 'Новая инвентаризация' }));
  await screen.findByText('Найдено товаров: 1');
  fireEvent.click(screen.getByRole('button', { name: 'Продолжить начатую' }));
  await screen.findByText(reason === 'нет документа' ? 'На этом складе инвентаризация не открыта' : 'Связь с сервером потеряна');
  expect(screen.getByRole('heading', { name: 'Выберите тип инвентаризации' })).toBeTruthy();
});

it('обозначает реально загруженную архивную строку, сохраняя ввод факта', async () => {
  lines = [true, false].map((archived, at) => ({
    partId: 42 + at, number: 347 + at, title: archived ? 'Архивная фара' : 'Рабочая фара',
    archived, warehouseId: 2, warehouseName: 'Склад А', cellId: null, cellCode: null,
    qtyExpected: '2', qtyCounted: null,
  }));
  await openSession(2, undefined, { mode: 'LOCATION' });
  const onCount = vi.fn();
  render(<InventoryScreen reference={reference} onCount={onCount} />);
  await screen.findByText('Сессия 17 · посчитано 0 из 2');
  const archived = screen.getByText('Архивная фара', { exact: false }).closest('li')!;
  const active = screen.getByText('Рабочая фара', { exact: false }).closest('li')!;
  expect(within(archived).getByText('В архиве')).toBeTruthy();
  expect(within(active).queryByText('В архиве')).toBeNull();
  fireEvent.change(within(archived).getByPlaceholderText('факт'), { target: { value: '2' } });
  fireEvent.click(within(archived).getByRole('button', { name: 'Внести' }));
  await waitFor(() => expect(onCount).toHaveBeenCalled());
  expect(onCount.mock.calls[0]?.[2]).toBe('2');
});
