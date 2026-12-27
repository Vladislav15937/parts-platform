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
  let pickup: unknown = null;
  const deal = {
    id: 19, number: 19, customerId: 1, customerName: 'Иванов Пётр', managerId: 7,
    status: 'RESERVED', reservedUntil: null, warehouseId: 3,
    totalAmount: '5200', paidAmount: '0', debt: '5200', createdAt: new Date().toISOString(),
    items: [{ id: 1, partId: 11, number: 347, title: 'Фара передняя левая',
      quantity: '1', price: '5200', discount: null, warehouseId: 2, status: 'RESERVED' }],
    services: [],
  };
  vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
    const url = String(input);
    if (url === '/api/me/settings/deal-pickup') {
      if (init?.method === 'PUT') pickup = JSON.parse(String(init.body));
      return Response.json({ value: pickup });
    }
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

it('настройка склада сохраняется за сотрудником на сервере', async () => {
  fixture(true);
  const seller = (memberId: number) => <FeatureAvailability><SellerScreen canSell
    rights={rightsAs('SELLER')} company="shop" memberId={memberId} /></FeatureAvailability>;
  const first = render(seller(7));
  const field = 'Склад выдачи по умолчанию';
  const selector = await screen.findByLabelText(field);
  await waitFor(() => expect(selector.hasAttribute('disabled')).toBe(false));
  fireEvent.change(selector, { target: { value: '3' } });
  await waitFor(() => expect((selector as HTMLSelectElement).value).toBe('3'));
  expect(vi.mocked(fetch).mock.calls.some(([url, init]) =>
    url === '/api/me/settings/deal-pickup' && init?.method === 'PUT'
    && init.body === '{"warehouseId":3}')).toBe(true);
  first.unmount();
  localStorage.clear();
  render(seller(7));
  await waitFor(() => expect((screen.getByLabelText(field) as HTMLSelectElement).value).toBe('3'));
});

it('выгрузка сохраняет кавычки и разделитель и не выполняет формулы', async () => {
  const { csvCell } = await import('./StagedMoves');
  expect(csvCell('Фара; "правая"')).toBe('"Фара; ""правая"""');
  for (const prefix of ['=', '+', '-', '@', '\t=', '\r\n@', '\u200b＠', '  +']) {
    const result = csvCell(prefix + '1');
    expect(result.startsWith('"\'')).toBe(true);
    expect(result).not.toMatch(/[\r\n\t]/);
  }
});

it('вкладки подробностей разделяют запчасти и колёса, накладная содержит обе группы', async () => {
  const { StagedMoves } = await import('./StagedMoves');
  const header = { id: 4, number: 18, stage: 'DONE', createdAt: new Date().toISOString(),
    fromWarehouse: 'Основной', toWarehouse: 'Дальний' };
  const lines = [
    { partId: 31, number: 347, title: 'Дверь задняя', primaryOem: 'A47', qty: 1 },
    { partId: 42, number: 400, title: 'Шина зимняя', wheel: true, qty: 2 },
  ];
  vi.stubGlobal('fetch', vi.fn(async () => Response.json({ header, lines, requests: [], history: [] })));
  const print = vi.spyOn(window, 'print').mockImplementation(() => {});
  try {
    const { container } = render(<StagedMoves opened={4} open={() => {}} onChanged={() => {}} />);
    fireEvent.click(await screen.findByText('Товары подробно'));
    expect(container.textContent).toContain('Кол-во в документе');
    expect(container.textContent).toContain('A47');
    expect(container.textContent).not.toContain('Шина зимняя');
    fireEvent.click(screen.getByText('Шины и диски'));
    expect(container.textContent).not.toContain('Дверь задняя');
    expect(container.textContent).toContain('Шина зимняя');
    fireEvent.click(screen.getByText('Печать накладной'));
    expect(print).toHaveBeenCalledOnce();
    const sheet = document.querySelector('body > .move-invoice');
    expect(sheet?.textContent).toContain('Накладная на перемещение №18');
    expect(sheet?.textContent).toContain('Дверь задняя');
    expect(sheet?.textContent).toContain('Шина зимняя');
    expect(sheet?.textContent).not.toContain('История документа');
    expect(sheet?.querySelector('button')).toBeNull();
  } finally { print.mockRestore(); }
});

it('реестр и «По товарам» показывают склад выдачи, статусы сделки и товара различимы', async () => {
  const { DealsScreen } = await import('./DealsScreen');
  const row = { id: 30, number: 155, createdAt: new Date().toISOString(), status: 'RESERVED',
    totalAmount: '100', paidAmount: '0', foundBy: [], pickupName: 'Дальний', reservedUntil: null };
  vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL) =>
    String(input) === '/api/features' ? Response.json({ stagedMoves: true }) :
      Response.json({ items: [row], total: 1, products: String(input).includes('products=true')
        ? [{ dealId: 30, number: 340, title: 'Дверь', status: 'RESERVED' }] : [] })));
  render(<FeatureAvailability><DealsScreen onOpenDeal={() => {}} /></FeatureAvailability>);
  expect(await screen.findByText('Дальний')).toBeTruthy();
  fireEvent.click(await screen.findByText('По товарам'));
  expect(await screen.findByText('Зарезервирован')).toBeTruthy();
  expect(screen.getByText('Дальний')).toBeTruthy();
  expect(screen.getByText('Статус сделки')).toBeTruthy();
  expect(screen.getByText('Статус товара')).toBeTruthy();
});

it('складская пометка не повторяется в документе и не скрывает состояние контрактной детали', async () => {
  const { moveTitle } = await import('../inventory/catalog');
  expect(moveTitle('Руль (б/у) 7428', 'USED')).toBe('Руль (б/у) 7428');
  expect(moveTitle('Руль (б/у)', 'CONTRACT')).toContain('контрактная');
  expect(moveTitle('Руль', 'USED')).toBe('Руль · б/у');
});
