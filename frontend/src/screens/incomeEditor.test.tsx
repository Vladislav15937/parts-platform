import { StrictMode } from 'react';
import { act, cleanup, fireEvent, render, screen } from '@testing-library/react';
import { afterEach, expect, it, vi } from 'vitest';
import { IncomesScreen } from './IncomesScreen';
import type { Reference } from '../reference/reference';

const reference: Reference = { loadedAt: new Date().toISOString(), warehouses: [], supplies: [], donors: [], partNames: [] };
const doc = { id: 41, number: 9001, status: 'DRAFT', deleted: false, createdAt: new Date().toISOString(), completedAt: null,
  supplyId: null, supply: null, warehouseId: 3, warehouse: 'Основной склад', note: null, amount: 0,
  lines: [{ partId: 1, number: 321, publicCode: 'old', title: 'Фара для проверки чтения', condition: 'USED', qty: 1, cost: 0 }],
  history: [{ at: new Date().toISOString(), author: 'Сотрудник А (first, ID 17)', text: 'Создано поступление', partId: null, partTitle: null }] };
function json(body: unknown): Response {
  return new Response(JSON.stringify(body), { status: 200, headers: { 'Content-Type': 'application/json' } });
}
function ordinary(url: string): Response {
  return json(url.includes('/incomes?') ? { rows: [{ ...doc, lines: 1 }], counts: { drafts: 1, done: 0, cancelled: 0, all: 1 }, more: false } : doc);
}
async function open(): Promise<void> {
  await act(async () => { render(<StrictMode><IncomesScreen reference={reference} onSupplyAdded={() => {}} seesMoney /></StrictMode>); });
  await act(async () => { fireEvent.click(screen.getByText('№ 9001')); });
}
afterEach(() => { cleanup(); vi.useRealTimers(); vi.unstubAllGlobals(); });

it('чужой замок сохраняет чтение, гасит все правки и пульсом даёт править после освобождения', async () => {
  vi.useFakeTimers();
  let released = false;
  const writes: string[] = [];
  vi.stubGlobal('fetch', vi.fn(async (input: unknown, init?: RequestInit) => {
    const url = String(input);
    if (url.endsWith('/editor/release')) return json(null);
    if (url.endsWith('/editor')) return json({ editable: released, owner: released ? 'Сотрудник Б (second, ID 23)' : 'Сотрудник А (first, ID 17)', device: 'Chrome · Linux' });
    if (init?.method === 'POST') writes.push(url);
    return ordinary(url);
  }));
  await open();
  expect(screen.getByText('Документ в работе у пользователя Сотрудник А (first, ID 17)', { exact: false })).toBeTruthy();
  expect(screen.getByText('Редактирование недоступно.', { exact: false })).toBeTruthy();
  expect(screen.getByLabelText('Устройство: Chrome · Linux').title).toBe('Chrome · Linux');
  expect(screen.getByText('Фара для проверки чтения')).toBeTruthy();
  expect(screen.getByText('Создано поступление')).toBeTruthy();
  for (const name of ['+ Добавить', 'Провести документ', 'Отменить поступление']) {
    const button = screen.getByRole('button', { name }) as HTMLButtonElement;
    expect(button.disabled, name).toBe(true);
    fireEvent.click(button);
  }
  expect(writes).toEqual([]);
  expect(screen.queryByRole('button', { name: 'Подождать' })).toBeNull();
  released = true;
  await act(async () => { await vi.advanceTimersByTimeAsync(20_000); });
  expect((screen.getByRole('button', { name: '+ Добавить' }) as HTMLButtonElement).disabled).toBe(false);
  await act(async () => { fireEvent.click(screen.getByRole('button', { name: 'Провести документ' })); });
  expect(writes[0]).toMatch(/\/post\?editorToken=.+/);
});

it('потеря пульса закрывает правку и показывает причину', async () => {
  vi.useFakeTimers();
  let fail = false;
  vi.stubGlobal('fetch', vi.fn(async (input: unknown) => {
    const url = String(input);
    if (url.endsWith('/editor/release')) return json(null);
    if (url.endsWith('/editor')) {
      if (fail) throw new Error('offline');
      return json({ editable: true, owner: 'Сотрудник А (first, ID 17)', device: 'Chrome · Linux' });
    }
    return ordinary(url);
  }));
  await open();
  fail = true;
  await act(async () => { await vi.advanceTimersByTimeAsync(20_000); });
  expect(screen.getByRole('alert').textContent).toContain('Нет связи с сервером');
  expect((screen.getByRole('button', { name: '+ Добавить' }) as HTMLButtonElement).disabled).toBe(true);
});

it('уход посреди захвата ждёт ответа и снимает свой замок без новых запросов документа', async () => {
  vi.useFakeTimers();
  let finish: ((response: Response) => void) | undefined;
  const calls: string[] = [];
  vi.stubGlobal('fetch', vi.fn(async (input: unknown) => {
    const url = String(input);
    calls.push(url);
    if (url.endsWith('/editor/release')) return json(null);
    if (url.endsWith('/editor')) return new Promise<Response>((resolve) => { finish = resolve; });
    return ordinary(url);
  }));
  await open();
  expect(finish).toBeDefined();
  cleanup();
  const before = calls.length;
  await act(async () => { finish!(json({ editable: true, owner: 'Сотрудник А (first, ID 17)', device: 'Chrome · Linux' })); });
  expect(calls.slice(before)).toEqual(['/api/intake/incomes/41/editor/release']);
});
