import { afterEach, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, waitFor, screen } from '@testing-library/react';
import { SellerScreen } from './SellerScreen';
import { StockMovesScreen } from './StockMovesScreen';
import { FeatureAvailability } from '../features/availability';
import { rightsAs } from '../test/rights';

afterEach(() => {
  cleanup();
  vi.unstubAllGlobals();
  localStorage.clear();
});

function fixture(enabled: boolean) {
  const deal = {
    id: 19, number: 19, customerId: 1, customerName: 'Иванов Пётр', managerId: 7,
    status: 'RESERVED', reservedUntil: null, warehouseId: 3,
    totalAmount: '5200', paidAmount: '0', debt: '5200', createdAt: new Date().toISOString(),
    items: [{ id: 1, partId: 11, number: 347, title: 'Фара передняя левая',
      quantity: '1', price: '5200', discount: null, warehouseId: 2, status: 'RESERVED' }],
    services: [],
  };
  vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL) => {
    const url = String(input);
    if (url === '/api/features') return Response.json({ returns: true, stagedMoves: enabled });
    if (url.includes('/api/customers/1/account')) return Response.json({ customerId: 1, balance: 0, entries: [] });
    if (url.includes('/api/customers?')) return Response.json([{ id: 1, name: 'Иванов Пётр', phone: '+79990001122', email: null, customerType: 'PERSON' }]);
    if (url.includes('/api/deals?customerId')) return Response.json([deal]);
    if (url === '/api/deals/19/moves') return Response.json({ requested: false, assigned: false });
    if (url === '/api/deals/19') return Response.json(deal);
    if (url.includes('warehouses')) return Response.json([{ id: 2, name: 'Основной' }, { id: 3, name: 'Дальний' }]);
    return Response.json([]);
  }));
}

it.each([false, true])('запрос из сделки, признак %s', async enabled => {
  fixture(enabled);
  render(<FeatureAvailability><SellerScreen canSell rights={rightsAs('SELLER')} company="t_1" memberId={7} /></FeatureAvailability>);
  await openDeal();
  const action = { name: 'Запросить перемещение' };
  if (enabled) expect(await screen.findByRole('button', action)).toBeTruthy();
  else expect(screen.queryByRole('button', action)).toBeNull();
});

it('на новой форме «Отменить» не создаёт документ', async () => {
  fixture(true);
  render(<FeatureAvailability><StockMovesScreen rights={rightsAs('OWNER')} /></FeatureAvailability>);
  fireEvent.click(await screen.findByRole('button', { name: 'Новое перемещение' }));
  expect(await screen.findByText('Еще не создано')).toBeTruthy();
  expect(screen.getByText('Документ пуст')).toBeTruthy();
  expect(screen.getByText('Нет истории')).toBeTruthy();
  fireEvent.click(screen.getByRole('button', { name: 'Отменить' }));
  expect(screen.queryByText('Создать перемещение')).toBeNull();
  expect(vi.mocked(fetch).mock.calls.filter(([, init]) => init?.method === 'POST')).toHaveLength(0);
});
async function openDeal(): Promise<void> {
  fireEvent.click(findButtonBy((t) => t === 'Найти сделку клиента')!);

  const input = [...document.querySelectorAll('input')]
    .find((i) => i.placeholder === 'имя или телефон')!;
  setNative(input, 'Иванов');

  await waitFor(() => expect(findButtonBy((t) => t.includes('Иванов'))).toBeTruthy());
  fireEvent.click(findButtonBy((t) => t.includes('Иванов'))!);

  await waitFor(() => expect(findButtonBy((t) => t.includes('№19'))).toBeTruthy());
  fireEvent.click(findButtonBy((t) => t.includes('№19'))!);

  await waitFor(() => expect(
    [...document.querySelectorAll('.stock-info')].length).toBeGreaterThan(0));
}

function findButtonBy(match: (text: string) => boolean): HTMLButtonElement | undefined {
  return [...document.querySelectorAll('button')]
    .find((b) => match((b.textContent ?? '').trim())) as HTMLButtonElement | undefined;
}

function setNative(input: HTMLInputElement, value: string): void {
  const setter = Object.getOwnPropertyDescriptor(
    window.HTMLInputElement.prototype, 'value')!.set!;
  setter.call(input, value);
  input.dispatchEvent(new Event('input', { bubbles: true }));
}
