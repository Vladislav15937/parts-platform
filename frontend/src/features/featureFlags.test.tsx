import { rightsAs } from '../test/rights';
import { SellerScreen } from '../screens/SellerScreen';
import { ReturnsAvailability } from './availability';
import { afterEach, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen } from '@testing-library/react';
import { FeatureAvailability, useReturnsEnabled } from './availability';
import { FeatureFlagsPanel } from './FeatureFlagsPanel';

afterEach(() => { cleanup(); vi.unstubAllGlobals(); });
const reviewOn = new Date(Date.now() + 30 * 86400000).toISOString().slice(0, 10);
const flag = { key: 'sales_returns', title: 'Возвраты', mode: 'ENABLED',
  owner: 'Ответственный', reviewOn, changedAt: new Date().toISOString(), changedBy: null, pilotCodes: [] };
const json = (body: unknown) => new Response(JSON.stringify(body), { headers: { 'Content-Type': 'application/json' } });
function Probe() { const enabled = useReturnsEnabled(); return <div>{enabled ? 'Возвраты доступны' : 'Возвраты выключены'}</div>; }

it('переключение без выкладки меняет работающий экран после запроса актуального состояния', async () => {
  let enabled = false;
  vi.stubGlobal('fetch', vi.fn(async () => json({ returns: enabled })));
  render(<FeatureAvailability><Probe /></FeatureAvailability>);
  await screen.findByText('Возвраты выключены');
  enabled = true;
  fireEvent.focus(window);
  await screen.findByText('Возвраты доступны');
  enabled = false;
  fireEvent.focus(window);
  await screen.findByText('Возвраты выключены');
});

it('отказ доступности закрывает возможность и называется, не выдаётся за выключение оператором', async () => {
  vi.stubGlobal('fetch', vi.fn(async () => { throw new Error('network'); }));
  render(<FeatureAvailability><Probe /></FeatureAvailability>);
  await screen.findByText('Не удалось узнать доступность возможностей. Проверьте связь.');
  expect(screen.getByText('Возвраты выключены')).toBeTruthy();
});

it('администратор меняет режим, владельца и пилот, затем читает автора из журнала', async () => {
  let current = flag;
  let recorded: unknown;
  vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
    const path = String(input);
    if (path === '/api/admin/features/sales_returns' && init?.method === 'PUT') {
      recorded = JSON.parse(String(init.body)) as unknown;
      current = { ...flag, mode: 'PILOT', changedBy: null };
      return new Response(null, { status: 204 });
    }
    if (path.endsWith('/history')) return json({ items: [{ ...flag, mode: 'PILOT',
      pilotCodes: 'pilot', changedBy: 'Оператор' }], total: 1 });
    return json([current]);
  }));
  render(<FeatureFlagsPanel tenants={[{ code: 'pilot', companyName: 'Наша разборка', grant: null, requestedAt: null }]} />);
  await screen.findByText('Сейчас: Включена. Начальное состояние');
  fireEvent.change(screen.getByLabelText('Режим'), { target: { value: 'PILOT' } });
  fireEvent.click(screen.getByLabelText('Наша разборка (pilot)'));
  fireEvent.change(screen.getByLabelText('Владелец признака'), { target: { value: 'Владислав' } });
  fireEvent.click(screen.getByRole('button', { name: 'Сохранить включение' }));
  await screen.findByText('Сейчас: Для своих. Начальное состояние');
  expect(recorded).toEqual({ mode: 'PILOT', owner: 'Владислав', reviewOn, pilotCodes: ['pilot'] });
  fireEvent.click(screen.getByRole('button', { name: 'Кто переключал' }));
  await screen.findByText(/Оператор · Для своих/);
  expect(screen.getByText('Показано 1 из 1 переключений.')).toBeTruthy();
});

it('ответ API с отказом не выдаётся администратору за сохранённое включение', async () => {
  vi.stubGlobal('fetch', vi.fn(async (_input: RequestInfo | URL, init?: RequestInit) => {
    if (init?.method === 'PUT') return new Response(JSON.stringify({ message: 'Компания пилота не найдена' }),
      { status: 400, headers: { 'Content-Type': 'application/json' } });
    return json([flag]);
  }));
  render(<FeatureFlagsPanel tenants={[]} />);
  await screen.findByLabelText('Режим');
  fireEvent.change(screen.getByLabelText('Режим'), { target: { value: 'DISABLED' } });
  fireEvent.click(screen.getByRole('button', { name: 'Сохранить включение' }));
  await screen.findByRole('alert');
  expect(screen.getByText('Сейчас: Включена. Начальное состояние')).toBeTruthy();
});

it.each([true, false])('выданная сделка при returns=%s показывает оформление только при включённом признаке', async (enabled) => {
  vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL) => {
    const path = String(input);
    if (path === '/api/deals/77') return json({
      id: 77, number: 77, customerId: null, managerId: 1, status: 'ISSUED',
      reservedUntil: null, totalAmount: '4000', paidAmount: '0', debt: '4000',
      createdAt: new Date().toISOString(), issuedAt: new Date().toISOString(),
      warehouseId: null, marketplace: null, externalOrderNo: null,
      replyDeadline: null, orderAcceptedAt: null, deliveryNote: null,
      items: [{ id: 1, partId: 1, title: 'Фара', quantity: '1', price: '4000',
        discount: '0', warehouseId: 1, status: 'ISSUED' }], services: [],
    });
    return json([]);
  }));
  render(<ReturnsAvailability value={enabled}>
    <SellerScreen canSell rights={rightsAs('SELLER')} company="test" memberId={1}
      openDealId={77} onDealOpened={() => {}} />
  </ReturnsAvailability>);
  await screen.findByText(/Сделка №77/);
  expect(screen.queryByRole('heading', { name: 'Возврат' }) !== null).toBe(enabled);
  const calls = vi.mocked(fetch).mock.calls.map(([url]) => String(url));
  expect(calls.includes('/api/deals/77/returns')).toBe(enabled);
});
