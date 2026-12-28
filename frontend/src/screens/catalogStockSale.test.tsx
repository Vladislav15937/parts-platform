import { closeBrowser, measureLayout, openBrowser } from '../test/narrowViewport';
import { useState } from 'react';
import { afterAll, afterEach, beforeEach, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen, within } from '@testing-library/react';
import { HomeScreen } from './HomeScreen';
import { SessionProvider } from '../auth/SessionProvider';
import { CatalogScreen } from './CatalogScreen';
import { SellerScreen } from './SellerScreen';
import { rightsAs } from '../test/rights';
import type { BasketLine } from '../sales/sales';

afterAll(closeBrowser);
let asked: string[] = [];
let created: unknown;
let stored: Record<string, unknown> | null = null;
beforeEach(() => {
  asked = []; created = null; stored = null;
  vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
    const url = String(input); asked.push(url);
    if (url.endsWith('/api/auth/csrf')) return new Response(null, {status:204});
    if (url.endsWith('/api/auth/me')) return json({memberId:1, login:'seller', role:'SELLER', companySchema:'t_0394', permissions:['deal.sell'], owner:false});
    if (url.includes('/api/me/settings/catalog')) return json({ value: stored });
    if (url.includes('/api/parts/catalog?')) return json({ total: 1, filterable: [],
      warehouses: [{ id: 2, name: 'Первый' }, { id: 7, name: 'Дальний' }],
      rows: [{ ...catalogRow(), price: 1500, stock: { '2': 1, '7': 3 }, reserved: { '2': 1, '7': 1 } }],
    });
    if (url.includes('/api/customers/retail')) return json({ id: 9, name: 'Частное лицо', customerType: 'PERSON' });
    if (url.includes('/api/parts/stock')) return json({total:1, rows:[{
      partId:1, number:1, publicCode:'A1', title:'Фара', price:'1500', condition:'USED',
      status:'IN_STOCK', warehouseId:7, warehouseName:'Дальний', cellCode:null,
      qty:'3', qtyReserved:'1', qtyAvailable:'2', expected:false, expectedOn:null,
    }]});
    if (url === '/api/deals' && init?.method === 'POST') {
      created = JSON.parse(String(init.body));
      return new Response(JSON.stringify({message: 'Отказ теста после получения состава'}), { status: 400, headers: { 'Content-Type': 'application/json' } });
    }
    return json([]);
  }));
});
afterEach(() => { cleanup(); vi.unstubAllGlobals(); localStorage.clear(); });
function Harness() {
  const [lines, setLines] = useState<BasketLine[]>([]);
  const [selling, setSelling] = useState(false);
  return selling
    ? <SellerScreen canSell rights={rightsAs('OWNER')} company="test" memberId={1}
        basketLines={lines} onBasketChange={setLines} />
    : <CatalogScreen rights={rightsAs('OWNER')} basketLines={lines} onBasketChange={setLines}
        onOpenBasket={() => setSelling(true)} />;
}
it('открывает найденную позицию по Enter на строке, сохраняя действия кнопок продажи', async () => {
  render(<Harness />);
  const row = (await screen.findByText('Фара')).closest('tr')!;
  expect(row.tabIndex).toBe(0);
  fireEvent.click(screen.getByRole('button', {name: 'Продажа'}));
  fireEvent.keyDown(screen.getByRole('button', {name: 'Добавить: 1 · Дальний'}), {key: 'Enter'});
  expect(document.querySelector('.card-view')).toBeNull();
  row.focus();
  expect(document.activeElement).toBe(row);
  fireEvent.keyDown(row, {key: 'Enter'});
  expect(document.querySelector('.card-view__head h2')?.textContent).toBe('Фара');
});

it('выбирает нужный склад, ограничивает свободным и передаёт в оформление без поиска', async () => {
  render(<Harness />);
  await screen.findByText('Фара');
  expect((screen.getByRole('button', { name: 'Список пуст' }) as HTMLButtonElement).disabled).toBe(true);
  const before = asked.filter((url) => url.includes('/api/parts/catalog?')).length;
  fireEvent.click(screen.getByRole('button', { name: 'Продажа' }));
  expect(asked.filter((url) => url.includes('/api/parts/catalog?'))).toHaveLength(before);
  const plus = screen.getByRole('button', { name: 'Добавить: 1 · Дальний' });
  expect((screen.getByRole('button', { name: 'Добавить: 1 · Первый' }) as HTMLButtonElement).disabled).toBe(true);
  const minus = screen.getByRole('button', { name: 'Уменьшить: 1 · Дальний' });
  expect((minus as HTMLButtonElement).disabled).toBe(true);
  fireEvent.click(plus); fireEvent.click(plus);
  expect((plus as HTMLButtonElement).disabled).toBe(true);
  expect(within(plus.parentElement!).getByLabelText('Выбрано').textContent).toBe('2');
  fireEvent.click(minus); fireEvent.click(minus);
  expect((minus as HTMLButtonElement).disabled).toBe(true);
  fireEvent.click(plus);
  fireEvent.click(screen.getByRole('button', { name: 'Редактирование' }));
  expect(screen.getByRole('button', { name: 'Правка списком' })).toBeTruthy();
  fireEvent.click(screen.getByRole('button', { name: 'Продажа' }));
  expect(within(screen.getByRole('button', { name: 'Добавить: 1 · Дальний' }).parentElement!)
    .getByLabelText('Выбрано').textContent).toBe('1');
  fireEvent.click(screen.getByRole('button', { name: /В сделку: 1/ }));
  await screen.findByText(/Клиент: Частное лицо/);
  expect(document.querySelector('.basket')?.textContent ?? document.body.textContent).toContain('Дальний');
  fireEvent.click(screen.getByRole('button', { name: 'Оформить и отложить' }));
  await screen.findByText('Отказ теста после получения состава');
  expect(created).toMatchObject({ items: [{ partId: 1, warehouseId: 7, quantity: 1, price: '1500' }] });
  expect(asked.filter((url) => url.includes('/api/parts/stock'))).toEqual([]);
});
it('смена режима сохраняет набранное, отбор и сортировку той же строки', async () => {
  stored = {layout:366, visible:['number','title'], sort:'price', desc:false,
    q:'Фара', reserved:true, missing:false, warehouses:[7], columns:{condition:'б/у'}, words:{},
    vehicle:{brandId:null, brandName:'', modelId:null, modelName:'', body:'', engine:''}};
  render(<Harness />);
  const row = (await screen.findByText('Фара')).closest('tr');
  const before = asked.filter((url) => url.includes('/api/parts/catalog?'));
  expect(before[0]).toContain('sort=price');
  expect(before[0]).toContain('desc=false');
  fireEvent.change(screen.getByPlaceholderText('Номер товара, наименование или номер детали'), {target:{value:'Фара левая'}});
  fireEvent.click(screen.getByRole('button', {name:'Продажа'}));
  fireEvent.click(screen.getByRole('button', {name:'Редактирование'}));
  expect(screen.getByDisplayValue('Фара левая')).toBeTruthy();
  expect(screen.getByText('Фара').closest('tr')).toBe(row);
  expect(asked.filter((url) => url.includes('/api/parts/catalog?'))).toEqual(before);
});
it('без права продажа погашена и объясняется', async () => {
  render(<CatalogScreen rights={rightsAs('VIEWER')} />);
  await screen.findByText('Фара');
  fireEvent.click(screen.getByRole('button', { name: 'Продажа' }));
  expect((screen.getByRole('button', { name: 'Добавить: 1 · Дальний' }) as HTMLButtonElement).disabled).toBe(true);
  expect(screen.getAllByText(/Нет права/)[0]).toBeTruthy();
});
it('оболочка сохраняет общий подбор между складом и продажей', async () => {
  render(<SessionProvider><HomeScreen /></SessionProvider>);
  fireEvent.click(await screen.findByRole('button', { name: 'Склад' }));
  await screen.findByText('Фара');
  const catalog = document.querySelector('.screen--wide')!;
  fireEvent.click(within(catalog as HTMLElement).getByRole('button', { name: 'Продажа' }));
  fireEvent.click(screen.getByRole('button', { name: 'Добавить: 1 · Дальний' }));
  fireEvent.click(screen.getByRole('button', { name: /В сделку: 1/ }));
  await screen.findByText(/Клиент: Частное лицо/);
  expect(document.querySelector('.stock-row')?.textContent).toContain('Дальний');
  fireEvent.click(screen.getByRole('button', { name: 'Склад' }));
  await screen.findByText('Фара');
  fireEvent.click(within(document.querySelector('.screen--wide') as HTMLElement)
    .getByRole('button', { name: 'Продажа' }));
  const plus = screen.getByRole('button', { name: 'Добавить: 1 · Дальний' });
  expect(within(plus.parentElement!).getByLabelText('Выбрано').textContent).toBe('1');
  fireEvent.click(plus);
  expect(screen.getByRole('button', { name: /В сделку: 1/ }).textContent).toContain('3 000');
  fireEvent.click(screen.getByRole('button', { name: /В сделку: 1/ }));
  await screen.findByText(/Клиент: Частное лицо/);
  expect(document.querySelectorAll('.stock-row')).toHaveLength(1);
  expect(document.querySelector('.stock-row')?.textContent).toContain('2 шт');
});
it('второй вход увеличивает строку того же склада без дубля', async () => {
  render(<Harness />);
  await screen.findByText('Фара');
  fireEvent.click(screen.getByRole('button', { name: 'Продажа' }));
  fireEvent.click(screen.getByRole('button', { name: 'Добавить: 1 · Дальний' }));
  fireEvent.click(screen.getByRole('button', { name: /В сделку: 1/ }));
  await screen.findByText(/Клиент: Частное лицо/);
  fireEvent.change(screen.getByPlaceholderText('фара камри, № 347, бампер приора'), {target:{value:'Фара'}});
  fireEvent.click(screen.getByRole('button', {name:'Найти'}));
  fireEvent.click(await screen.findByRole('button', {name:'в сделку'}));
  expect(screen.getByRole('button', {name:/В сделку: 1/}).textContent).toContain('3 000');
  expect(document.querySelectorAll('h3 + ul .stock-row')).toHaveLength(1);
  fireEvent.click(screen.getByRole('button', {name:'Оформить и отложить'}));
  await screen.findByText('Отказ теста после получения состава');
  expect(created).toMatchObject({items:[{partId:1, warehouseId:7, quantity:2}]});
});
it.each([390, 1280])('%i px: выбор и открытие корзины доступны внутри экрана', async (width) => {
  await openBrowser();
  const {container} = render(<Harness />);
  await screen.findByText('Фара');
  fireEvent.click(screen.getByRole('button', { name: 'Продажа' }));
  fireEvent.click(screen.getByRole('button', { name: 'Добавить: 1 · Дальний' }));
  const catalog = await measureLayout(container.innerHTML, ['.seller-head', '.seller-head > button', '.table-scroll'], width);
  expect(catalog.scrollWidth).toBeLessThanOrEqual(catalog.clientWidth);
  for (const box of catalog.boxes['.seller-head > button'] ?? []) {
    expect(box.left).toBeGreaterThanOrEqual(0);
    expect(box.right).toBeLessThanOrEqual(width);
    expect(box.height).toBeGreaterThanOrEqual(44);
  }
  fireEvent.click(screen.getByRole('button', { name: /В сделку: 1/ }));
  await screen.findByText(/Клиент: Частное лицо/);
  const checkout = await measureLayout(container.innerHTML, ['.stock-action', '.seller-head > button'], width);
  expect(checkout.scrollWidth).toBeLessThanOrEqual(checkout.clientWidth);
});
function json(body: unknown): Response {
  return new Response(JSON.stringify(body), { headers: { 'Content-Type': 'application/json' } });
}
function catalogRow() {
  return {
    id: 1, number: 1, code: 'A1', title: 'Фара', qualityGrade: null, condition: 'USED',
    brand: null, model: null, generation: null, yearFrom: null, yearTo: null,
    body: null, engine: null, year: null, donorCode: null,
    price: null, installationPrice: null, color: null, description: null, note: null,
    manufacturer: null, marking: null, section: null, cellCode: null,
    sideLr: null, sideFr: null,
    qty: 1, oem: null, crosses: null, photoUrl: null, supply: null, equipment: null,
    partName: null, published: null, barcode: null, legacyCode: null,
    videoUrl: null, textBlock: null, weightKg: null, dimensions: null,
    packageDimensions: null, packageWeightKg: null,
    createdAt: null, updatedAt: null, updatedByName: null,
    priceChangedAt: null, priceChangedByName: null, photoCount: 0, stock: {},
  };
}

