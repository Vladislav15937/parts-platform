import { afterEach, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, waitFor, screen } from '@testing-library/react';
import { SellerScreen } from './SellerScreen';
import { StockMovesScreen } from './StockMovesScreen';
import { FeatureAvailability } from '../features/availability';
import { rightsAs, rightsWith } from '../test/rights';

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

it('вкладки подробностей разделяют запчасти и колёса, накладная содержит обе группы', async () => {
  const { StagedMoves } = await import('./StagedMoves');
  const header = { id: 4, number: 18, stage: 'DONE', createdAt: new Date().toISOString(),
    fromWarehouse: 'Основной', toWarehouse: 'Дальний' };
  const lines = [
    { partId: 31, number: 347, title: 'Дверь задняя', primaryOem: 'A47', qty: 1 },
    { partId: 42, number: 400, title: 'Шина зимняя', wheel: true, qty: 2 },
  ];
  vi.stubGlobal('fetch', vi.fn(async () => Response.json({ header, lines, requests: [
    { partId: 31, dealNumber: 16 }, { partId: 42, dealNumber: 17 }, { partId: 31, dealNumber: 18 },
  ], history: [] })));
  const print = vi.spyOn(window, 'print').mockImplementation(() => {});
  try {
    const props = { opened: 4, open: () => {}, onChanged: () => {} };
    const { container, rerender } = render(<StagedMoves {...props} rights={rightsWith('stock.move')} />);
    const details = await screen.findByText('Товары подробно');
    expect(container.querySelectorAll('input[type="checkbox"]:disabled')).toHaveLength(2);
    fireEvent.click(details);
    expect(container.textContent).toContain('Кол-во в документе');
    expect(container.textContent).toContain('A47');
    expect(container.textContent).toContain('16, 18');
    const download = screen.getByRole('button', { name: 'Скачать таблицу' });
    expect(download.hasAttribute('disabled')).toBe(true);
    expect(download.getAttribute('title')).toBeTruthy();
    expect(container.querySelector('a[download]')).toBeNull();
    expect(container.textContent).not.toContain('Шина зимняя');
    fireEvent.click(screen.getByText('Шины и диски'));
    expect(container.textContent).not.toContain('Дверь задняя');
    expect(container.textContent).toContain('Шина зимняя');
    fireEvent.click(screen.getByText('Печать накладной'));
    expect(print).toHaveBeenCalledOnce();
    const sheet = document.querySelector('body > .move-invoice');
    expect(sheet?.textContent).toContain('Накладная на перемещение №18');
    expect(sheet?.textContent).toContain('Дверь задняя');
    expect(sheet?.textContent).toContain('16, 18');
    expect(sheet?.textContent).toContain('Шина зимняя');
    expect(sheet?.textContent).not.toContain('История документа');
    expect(sheet?.querySelector('button')).toBeNull();
    rerender(<StagedMoves {...props} rights={rightsWith('stock.move', 'export.table')} />);
    const link = () => screen.getByRole('link', { name: 'Скачать таблицу' }).getAttribute('href');
    expect(link()).toBe('/api/stock/transfers/4/export?wheels=true');
    fireEvent.click(screen.getByText('Автозапчасти'));
    expect(link()).toBe('/api/stock/transfers/4/export?wheels=false');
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

it.each(['склады', 'настройка', 'возможности'])('нельзя пропустить склад выдачи, пока загружаются %s', async delayed => {
  let resume!: () => void;
  const gate = new Promise<void>(resolve => { resume = resolve; });
  const sent = renderRetail(async source => { if (source === delayed) await gate; });
  await screen.findByText(/Клиент: Частное лицо/);
  const submit = screen.getByRole('button', { name: 'Оформить и отложить' }) as HTMLButtonElement;
  expect(submit.disabled).toBe(true);
  fireEvent.click(submit);
  expect(sent).toHaveLength(0);
  resume();
  await waitFor(() => expect(submit.disabled).toBe(false));
  fireEvent.click(submit);
  await waitFor(() => expect(sent).toEqual([expect.objectContaining({ pickupWarehouseId: 3 })]));
});

it.each(['склады', 'настройка', 'возможности'])('сбой загрузки не выдаёт товар с другого склада — %s', async failed => {
  const sent = renderRetail(async source => { if (source === failed) throw new Error('Сеть недоступна'); });
  await screen.findByText(/Клиент: Частное лицо/);
  const submit = screen.getByRole('button', { name: 'Оформить и отложить' }) as HTMLButtonElement;
  expect(submit.disabled).toBe(true);
  fireEvent.click(submit);
  expect(sent).toHaveLength(0);
});

it('после ошибки справочника повтор загрузки возвращает настроенный склад', async () => {
  let failed = false;
  const sent = renderRetail(async source => {
    if (source === 'склады' && !failed) { failed = true; throw new Error('Сеть недоступна'); }
  });
  const retry = await screen.findByRole('button', { name: 'Повторить загрузку' });
  fireEvent.click(retry);
  const submit = screen.getByRole('button', { name: 'Оформить и отложить' }) as HTMLButtonElement;
  await waitFor(() => expect(submit.disabled).toBe(false));
  fireEvent.click(submit);
  await waitFor(() => expect(sent).toEqual([expect.objectContaining({ pickupWarehouseId: 3 })]));
});

it('закрытый склад требует явного выбора доступного', async () => {
  const sent = renderRetail(async () => {}, 8);
  await screen.findByText(/Склад выдачи недоступен/);
  const submit = screen.getByRole('button', { name: 'Оформить и отложить' }) as HTMLButtonElement;
  expect(submit.disabled).toBe(true);
  fireEvent.change(screen.getByLabelText('Склад выдачи по умолчанию'), { target: { value: '3' } });
  await waitFor(() => expect(submit.disabled).toBe(false));
  fireEvent.click(submit);
  await waitFor(() => expect(sent).toEqual([expect.objectContaining({ pickupWarehouseId: 3 })]));
});

it('без сохранённого умолчания остаётся доступна обычная продажа', async () => {
  const sent = renderRetail(async () => {}, null);
  const submit = await screen.findByRole('button', { name: 'Оформить и отложить' }) as HTMLButtonElement;
  await waitFor(() => expect(submit.disabled).toBe(false));
  fireEvent.click(submit);
  await waitFor(() => expect(sent).toHaveLength(1));
  expect(sent[0]).not.toHaveProperty('pickupWarehouseId');
});

it('при выключенном признаке продажа не требует справочника перемещений', async () => {
  const sent = renderRetail(async source => {
    if (source === 'склады') throw new Error('Сеть недоступна');
  }, 3, false);
  const submit = await screen.findByRole('button', { name: 'Оформить и отложить' }) as HTMLButtonElement;
  await waitFor(() => expect(submit.disabled).toBe(false));
  fireEvent.click(submit);
  await waitFor(() => expect(sent).toHaveLength(1));
  expect(sent[0]).not.toHaveProperty('pickupWarehouseId');
});

it('заказ площадки не ждёт розничное умолчание', async () => {
  const sent = renderRetail(async source => {
    if (source === 'настройка') throw new Error('Сеть недоступна');
  });
  await screen.findByText(/Клиент: Частное лицо/);
  fireEvent.change(screen.getByLabelText('Заказ с площадки'), { target: { value: 'DROM' } });
  fireEvent.change(screen.getByLabelText('Номер заказа у площадки'), { target: { value: '345' } });
  fireEvent.click(screen.getByRole('button', { name: 'Принять заказ' }));
  await waitFor(() => expect(sent).toHaveLength(1));
  expect(sent[0]).not.toHaveProperty('pickupWarehouseId');
  expect(vi.mocked(fetch).mock.calls.some(([url]) => url === '/api/deals/orders')).toBe(true);
});

function renderRetail(before: (source: string) => Promise<void>, warehouseId: number | null = 3, enabled = true) {
  const sent: unknown[] = [];
  const row = { partId: 7, number: 31, publicCode: 'A-1', title: 'Бампер', price: '10000',
    status: 'IN_STOCK', warehouseId: 2, warehouseName: 'Основной', cellCode: null,
    qty: '1', qtyReserved: '0', qtyAvailable: '1', expected: false, expectedOn: null, condition: null };
  vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
    const url = String(input);
    if (url === '/api/features') {
      await before('возможности');
      return Response.json({ stagedMoves: enabled });
    }
    if (url === '/api/me/settings/deal-pickup') {
      await before('настройка');
      return Response.json({ value: warehouseId == null ? null : { warehouseId } });
    }
    if (url.includes('warehouses')) {
      await before('склады');
      return Response.json([{ id: 2, name: 'Основной' }, { id: 3, name: 'Дальний' }]);
    }
    if (url.includes('/api/customers/retail')) return Response.json({ id: 42, name: 'Частное лицо' });
    if ((url === '/api/deals' || url === '/api/deals/orders') && init?.method === 'POST') {
      sent.push(JSON.parse(String(init.body)));
      return Response.json({ message: 'Отказ после отправки' }, { status: 409 });
    }
    return Response.json([]);
  }));
  render(<FeatureAvailability><SellerScreen canSell rights={rightsAs('SELLER')} company="shop" memberId={7}
    basketLines={[{ row, quantity: 1, price: '10000' }]} /></FeatureAvailability>);
  return sent;
}

it('удаление из журнала обновляет реестр перемещений и сохраняет фильтр', async () => {
  let removed = false;
  const doc = { id: 7, number: 7, createdAt: new Date().toISOString(), fromWarehouse: 'Основной',
    toWarehouse: 'Дальний', lines: 1, stage: 'DONE' };
  vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
    const url = String(input);
    if (url === '/api/features') return Response.json({ stagedMoves: true });
    if (url === '/api/stock/moves') return Response.json([
      { ...doc, deletedAt: removed ? doc.createdAt : null, deletable: !removed },
    ]);
    if (url === '/api/stock/transfers') return Response.json([{ ...doc, deleted: removed }]);
    if (url === '/api/stock/documents/7' && init?.method === 'DELETE') {
      removed = true;
      return Response.json({ number: 7, docType: 'MOVE', notTaken: [] });
    }
    return Response.json([]);
  }));
  render(<FeatureAvailability><StockMovesScreen rights={rightsAs('OWNER')} /></FeatureAvailability>);
  fireEvent.click(await screen.findByText('Выполненные'));
  expect(await screen.findByText('Выполнен')).toBeTruthy();
  fireEvent.click(await screen.findByLabelText('Удалить: перемещение №7'));
  fireEvent.click(await screen.findByText('Удалить документ'));
  expect(await screen.findByText('Перемещение №7 удалено.')).toBeTruthy();
  expect(await screen.findByText('Удалён')).toBeTruthy();
  expect(await screen.findByText('Выполнен (Удалён)')).toBeTruthy();
  expect(screen.getByText('Выполненные').getAttribute('aria-pressed')).toBe('true');
});

it('при сбое проверки сохраняются форма и ключ повтора, при выключении доступ закрывается', async () => {
  let available: boolean | null = true;
  const sent: unknown[] = [];
  vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
    const url = String(input);
    if (url === '/api/features') return available === null
      ? new Response('', { status: 503 }) : Response.json({ stagedMoves: available });
    if (url.includes('warehouses')) return Response.json([{ id: 2, name: 'Север' }, { id: 3, name: 'Юг' }]);
    if (url.endsWith('/queue')) return Response.json([{ id: 21, fromWarehouseId: 2, toWarehouseId: 3,
      fromWarehouse: 'Север', toWarehouse: 'Юг', qty: 1, title: 'Руль', number: 5, dealNumber: 128, partId: 4 }]);
    if (url.includes('/api/parts/catalog')) return Response.json({
      total: 1, rows: [{ id: 7, number: 8, title: 'Дверь', stock: { 2: 3 } }],
    });
    if (url === '/api/stock/transfers' && init?.method === 'POST') {
      sent.push(JSON.parse(String(init.body)));
      throw new Error('Обрыв');
    }
    return Response.json([]);
  }));
  render(<FeatureAvailability><StockMovesScreen rights={rightsAs('OWNER')} /></FeatureAvailability>);
  fireEvent.click(await screen.findByRole('checkbox'));
  fireEvent.click(screen.getByText('Новое перемещение'));
  await screen.findAllByRole('option', { name: 'Север' });
  fireEvent.change(screen.getByLabelText('Откуда'), { target: { value: '2' } });
  fireEvent.change(screen.getByLabelText('Куда'), { target: { value: '3' } });
  fireEvent.change(screen.getByRole('textbox'), { target: { value: 'Рейс в пятницу' } });
  fireEvent.click(screen.getByText('+ Добавить'));
  fireEvent.click(screen.getByText('Автозапчасти'));
  fireEvent.click(await screen.findByRole('checkbox'));
  fireEvent.click(screen.getByText('Закрыть'));
  fireEvent.change(screen.getByRole('spinbutton'), { target: { value: '2' } });
  const create = () => screen.getByRole('button', { name: 'Создать перемещение' }) as HTMLButtonElement;
  fireEvent.click(create());
  await screen.findByText('Нет связи с сервером');
  expect(sent[0]).toMatchObject({ requests: [21], items: [{ partId: 7, quantity: 2 }],
    fromWarehouseId: 2, toWarehouseId: 3, note: 'Рейс в пятницу', requestId: expect.any(String) });
  available = null;
  fireEvent.focus(window);
  await screen.findByText(/Не удалось узнать доступность/);
  expect(create().disabled).toBe(true);
  fireEvent.click(create());
  expect(sent).toHaveLength(1);
  available = true;
  fireEvent.focus(window);
  await waitFor(() => expect(create().disabled).toBe(false));
  expect((screen.getByRole('checkbox') as HTMLInputElement).checked).toBe(true);
  expect(screen.getByDisplayValue('Рейс в пятницу')).toBeTruthy();
  fireEvent.click(create());
  await waitFor(() => expect(sent).toHaveLength(2));
  expect(sent[1]).toEqual(sent[0]);
  available = false;
  fireEvent.focus(window);
  await waitFor(() => expect(screen.queryByText('Создать перемещение')).toBeNull());
  expect(screen.queryByText('Новое перемещение')).toBeNull();
  available = true;
  fireEvent.focus(window);
  await screen.findByRole('button', { name: 'Новое перемещение' });
  expect(screen.queryByText('Создать перемещение')).toBeNull();
});
