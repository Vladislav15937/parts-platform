import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { NewIncomeGoods } from './NewIncomeGoods';

let sent: Record<string, unknown>[];
let rejectPart: number | null;
let finish: (() => void) | null;
let pause: boolean;
const added = vi.fn();
const closed = vi.fn();

beforeEach(() => {
  sent = []; rejectPart = null; finish = null; pause = false;
  added.mockClear(); closed.mockClear();
  vi.stubGlobal('fetch', vi.fn(async (_input: RequestInfo | URL, init?: RequestInit) => {
    if (init?.method !== 'POST') return json({ total: 51, warehouses: [], rows: [
      { id: 11, number: 40123, title: 'Поддон двигателя', oem: '12345-67001', manufacturer: 'Hyundai', price: 6000 },
      { id: 12, number: 40124, title: 'Фара правая', oem: '92102', manufacturer: 'Hyundai', price: 5000 },
    ] });
    const body = JSON.parse(String(init.body)) as Record<string, unknown>;
    sent.push(body);
    if (pause) await new Promise<void>((resolve) => { finish = resolve; });
    if (body.partId === rejectPart) return json({ message: 'Документ уже выполнен' }, 409);
    return json({ id: 9, lines: [{ partId: body.partId }], amount: 3500, overhead: 100 });
  }));
});
afterEach(() => { cleanup(); vi.unstubAllGlobals(); });

async function open(seesMoney = true) {
  const rendered = render(<NewIncomeGoods incomeId={9} existingIds={[]} seesMoney={seesMoney} onAdded={added} onClose={closed} />);
  fireEvent.click(screen.getByRole('button', { name: '+ Добавить из справочника' }));
  await screen.findByText('Поддон двигателя');
  return rendered;
}
function choose() { fireEvent.click(screen.getAllByRole('button', { name: 'Выбрать' })[0]!); }

describe('закупка новых товаров из существующих карточек', () => {
  it('фильтрует новые включая нулевой остаток, сохраняет выбор между страницами и отправляет цену партии', async () => {
    await open(); choose();
    expect(screen.getByText('12345-67001')).toBeTruthy();
    expect((screen.getByLabelText('Количество: 40123') as HTMLInputElement).value).toBe('1');
    expect((screen.getByLabelText('Закупочная цена: 40123') as HTMLInputElement).value).toBe('0');
    expect((screen.getByLabelText('Накладные расходы: 40123') as HTMLInputElement).value).toBe('0');
    fireEvent.change(screen.getByLabelText('Количество: 40123'), { target: { value: '2' } });
    fireEvent.change(screen.getByLabelText('Закупочная цена: 40123'), { target: { value: '1750' } });
    fireEvent.change(screen.getByLabelText('Накладные расходы: 40123'), { target: { value: '100' } });
    fireEvent.click(screen.getByRole('button', { name: 'Дальше' }));
    await waitFor(() => expect(vi.mocked(fetch).mock.calls.some(([url]) => String(url).includes('page=1'))).toBe(true));
    await screen.findByRole('button', { name: 'Выбрано' });
    choose();
    fireEvent.click(screen.getByRole('button', { name: 'Добавить в документ' }));
    await waitFor(() => expect(closed).toHaveBeenCalledOnce());
    expect(sent).toEqual([
      expect.objectContaining({ partId: 11, quantity: 2, costPrice: 1750, overhead: 100 }),
      expect.objectContaining({ partId: 12, quantity: 1, costPrice: 0, overhead: 0 }),
    ]);
    expect(added).toHaveBeenCalledTimes(2);
    const query = new URL(String(vi.mocked(fetch).mock.calls[0]![0]), 'http://localhost').searchParams;
    expect(query.get('missing')).toBe('true');
    expect(query.get('filter')).toBe('condition:новая');
  });

  it('ищет по OEM/кроссу и производителю, запрещает отрицательные расходы и показывает отказ', async () => {
    await open();
    fireEvent.change(screen.getByLabelText('Поиск по номеру'), { target: { value: '12345-67001' } });
    fireEvent.change(screen.getByLabelText('Производитель'), { target: { value: 'Hyundai' } });
    fireEvent.click(screen.getByRole('button', { name: 'Найти' }));
    await waitFor(() => expect(vi.mocked(fetch).mock.calls.some(([url]) => String(url).includes('q=12345-67001'))).toBe(true));
    await waitFor(() => expect(screen.getAllByRole('button', { name: 'Выбрать' })).toHaveLength(2));
    choose();
    fireEvent.change(screen.getByLabelText('Накладные расходы: 40123'), { target: { value: '-1' } });
    expect((screen.getByRole('button', { name: 'Добавить в документ' }) as HTMLButtonElement).disabled).toBe(true);
    fireEvent.change(screen.getByLabelText('Накладные расходы: 40123'), { target: { value: '0' } });
    rejectPart = 11;
    fireEvent.click(screen.getByRole('button', { name: 'Добавить в документ' }));
    expect(await screen.findByRole('alert')).toHaveProperty('textContent', 'Документ уже выполнен');
    expect(closed).not.toHaveBeenCalled();
    expect(screen.getByLabelText('Количество: 40123')).toBeTruthy();
    expect(vi.mocked(fetch).mock.calls.some(([url]) => new URL(String(url), 'http://localhost').searchParams.get('find') === 'manufacturer:Hyundai')).toBe(true);
  });

  it('без денежного права не показывает поля денег, а после ухода не вызывает родителя', async () => {
    const view = await open(false); choose();
    expect(screen.queryByLabelText('Закупочная цена: 40123')).toBeNull();
    expect(screen.queryByText('Накладные расходы')).toBeNull();
    pause = true;
    fireEvent.click(screen.getByRole('button', { name: 'Добавить в документ' }));
    await waitFor(() => expect(finish).not.toBeNull());
    view.unmount();
    await act(async () => { finish!(); });
    expect(added).not.toHaveBeenCalled();
    expect(closed).not.toHaveBeenCalled();
  });
});
function json(value: unknown, status = 200) { return new Response(JSON.stringify(value), { status, headers: { 'Content-Type': 'application/json' } }); }
