import { afterEach, expect, it, vi } from 'vitest';
import { act, cleanup, fireEvent, render, screen, within } from '@testing-library/react';
import * as cameraOverlay from '../scan/ScanOverlay';
import { ShelfBinding } from './ShelfBinding';

const shelf = '01-01-03-01-02';
const first = { id: 41, number: 731, title: 'Фара', revision: 'r1' };
const second = { id: 42, number: 732, title: 'Зеркало', revision: 'r2' };

afterEach(() => {
  cleanup();
  vi.unstubAllGlobals();
  vi.restoreAllMocks();
});

function read(label: string, value: string) {
  const input = screen.getByRole('textbox', { name: label });
  fireEvent.change(input, { target: { value } });
  fireEvent.submit(input.closest('form')!);
}

it('сохраняет набор при ошибках, принимает ручной номер и подтверждает только ответом сервера', async () => {
  const attempts: unknown[] = [];
  const refreshed = vi.fn();
  const response = (data: unknown, status = 200) =>
    new Response(JSON.stringify(data), { status, headers: { 'Content-Type': 'application/json' } });
  vi.stubGlobal('fetch', vi.fn(async (path: string, options: RequestInit) => {
    const url = new URL(path, 'http://localhost');
    if (url.pathname.endsWith('/label')) return new Response('[]');
    if (options.method === 'PUT') {
      attempts.push(JSON.parse(String(options.body)));
      return attempts.length === 1 ? response({ message: 'Нет ответа' }, 503) : response({ section: shelf });
    }
    if (!url.pathname.endsWith('/item')) {
      return response({ items: [{ number: 730, title: 'Капот', revision: 'r0' }], total: 1 });
    }
    const code = url.searchParams.get('code');
    if (code === 'old-code') return response(first);
    if (code === '732' && url.searchParams.get('manual') === 'true') return response(second);
    return response({ message: 'Товар не найден' }, 400);
  }));
  render(<ShelfBinding onChanged={refreshed} />);
  fireEvent.click(screen.getByText('Сканировать полку'));
  read('Этикетка полки', shelf);
  await screen.findByText('№ 730 · Капот');
  fireEvent.click(screen.getByText('Привязать товары'));
  const scanner = 'Этикетка товара или той же полки';
  read(scanner, 'old-code');
  await screen.findByText(/Добавлен товар № 731/);
  read(scanner, 'old-code');
  await screen.findByText(/уже в наборе/);
  read(scanner, 'unknown');
  await screen.findByText('Товар не найден');
  fireEvent.click(screen.getByText('Вручную'));
  read('Номер товара', '732');
  await screen.findByText(/Добавлен товар № 732/);
  expect(within(screen.getAllByRole('list')[1]!).getAllByRole('listitem')).toHaveLength(2);
  read(scanner, '01-01-03-01-03');
  await screen.findByText(/Для завершения отсканируйте ту же полку\.$/, { selector: '[role="alert"]' });
  expect(attempts).toEqual([]);
  read(scanner, shelf);
  await screen.findByRole('alert');
  expect(refreshed).not.toHaveBeenCalled();
  read(scanner, shelf);
  await screen.findByText(/Привязано к полке/);
  expect(refreshed).toHaveBeenCalledTimes(1);
  expect(attempts).toEqual(Array(2).fill([
    { number: 731, revision: 'r1' }, { number: 732, revision: 'r2' },
  ]));
});

it.each(['сканером', 'камерой'])('быстрые сканы %s доходят до подтверждения в исходном порядке', async mode => {
  let frame: ((text: string) => void) | undefined;
  vi.spyOn(cameraOverlay, 'ScanOverlay').mockImplementation(props => { frame = props.onScan; return <div />; });
  let allowFirst!: () => void;
  const gate = new Promise<void>(resolve => { allowFirst = resolve; });
  let confirmed: unknown;
  const json = (body: unknown) => new Response(JSON.stringify(body));
  vi.stubGlobal('fetch', vi.fn(async (path: string, options: RequestInit) => {
    const url = new URL(path, 'http://localhost');
    if (url.pathname.endsWith('/label')) return new Response('[]');
    if (options.method === 'PUT') {
      confirmed = JSON.parse(String(options.body));
      return json({ section: shelf });
    }
    if (!url.pathname.endsWith('/item')) return json({ total: 0, items: [] });
    if (url.searchParams.get('code') === '731') {
      await gate;
      return json(first);
    }
    return json(second);
  }));
  render(<ShelfBinding onChanged={() => {}} />);
  fireEvent.click(screen.getByText('Сканировать полку'));
  read('Этикетка полки', shelf);
  fireEvent.click(await screen.findByText('Привязать товары'));
  const scanner = 'Этикетка товара или той же полки';
  if (mode === 'камерой') fireEvent.click(screen.getByText('Сканировать'));
  const emit = mode === 'камерой' ? (text: string) => act(() => { frame!(text); })
    : (text: string) => read(scanner, text);
  emit('731');
  emit('732');
  emit(shelf);
  expect(confirmed).toBeUndefined();
  allowFirst();
  await screen.findByText(/Привязано к полке/);
  expect(confirmed).toEqual([
    { number: 731, revision: 'r1' }, { number: 732, revision: 'r2' },
  ]);
});

it('при совпадении штрихкода с полкой ждёт явного выбора товара и завершения', async () => {
  const put = vi.fn();
  vi.stubGlobal('fetch', vi.fn(async (path: string, options: RequestInit) => {
    const url = new URL(path, 'http://localhost');
    if (options.method === 'PUT') { put(JSON.parse(String(options.body))); return new Response('{}'); }
    const data = url.pathname.endsWith('/label') ? [second] : url.pathname.endsWith('/item')
      ? first : { items: [], total: 0 };
    return new Response(JSON.stringify(data));
  }));
  render(<ShelfBinding onChanged={() => {}} />);
  fireEvent.click(screen.getByText('Сканировать полку'));
  read('Этикетка полки', shelf);
  fireEvent.click(await screen.findByText('Привязать товары'));
  const scanner = 'Этикетка товара или той же полки';
  read(scanner, '731');
  await screen.findByText(/Добавлен товар № 731/);
  read(scanner, shelf);
  fireEvent.click(await screen.findByRole('button', { name: /Добавить товар № 732/ }));
  expect(put).not.toHaveBeenCalled();
  read(scanner, shelf);
  fireEvent.click(await screen.findByRole('button', { name: /Завершить набор на полке/ }));
  await screen.findByText(/Привязано к полке/);
  expect(put.mock.calls[0]?.[0]).toHaveLength(2);
});

it('при переполнении очереди останавливает набор до записи', async () => {
  let release!: () => void;
  const gate = new Promise<void>(resolve => { release = resolve; });
  const put = vi.fn();
  vi.stubGlobal('fetch', vi.fn(async (path: string, options: RequestInit) => {
    if (options.method === 'PUT') put();
    if (path.includes('/item?')) { await gate; return new Response(JSON.stringify(first)); }
    return new Response(JSON.stringify({ items: [], total: 0 }));
  }));
  render(<ShelfBinding onChanged={() => {}} />);
  fireEvent.click(screen.getByText('Сканировать полку'));
  read('Этикетка полки', shelf);
  fireEvent.click(await screen.findByText('Привязать товары'));
  for (let i = 0; i < 65; i++) read('Этикетка товара или той же полки', String(i + 100));
  await screen.findByText(/Сканер опередил ответы склада/);
  await act(async () => { release(); await gate; });
  expect(screen.queryByText(/Добавлен товар № 731/)).toBeNull();
  expect(screen.queryByRole('textbox')).toBeNull();
  expect(put).not.toHaveBeenCalled();
});

it('отложенный ответ переполненного набора не подтверждает его после открытия следующего', async () => {
  let releaseLabel!: () => void;
  let releaseWrite!: () => void;
  const label = new Promise<void>(resolve => { releaseLabel = resolve; });
  const write = new Promise<void>(resolve => { releaseWrite = resolve; });
  const put = vi.fn();
  let firstLabel = true;
  vi.stubGlobal('fetch', vi.fn(async (path: string, options: RequestInit) => {
    if (path.includes('/label?')) {
      if (firstLabel) { firstLabel = false; await label; }
      return new Response('[]');
    }
    if (path.includes('/item?')) return new Response(JSON.stringify(path.includes('732') ? second : first));
    if (options.method === 'PUT') {
      put(JSON.parse(String(options.body)));
      await write;
      return new Response('{}');
    }
    return new Response(JSON.stringify({ items: [], total: 0 }));
  }));
  render(<ShelfBinding onChanged={() => {}} />);
  const scanner = 'Этикетка товара или той же полки';
  async function start(number: string) {
    fireEvent.click(screen.getByText('Сканировать полку'));
    read('Этикетка полки', shelf);
    fireEvent.click(await screen.findByText('Привязать товары'));
    read(scanner, number);
    await screen.findByText(new RegExp('Добавлен товар № ' + number));
  }
  await start('731');
  read(scanner, shelf);
  for (let i = 0; i < 64; i++) read(scanner, '732');
  await screen.findByText(/Сканер опередил ответы склада/);
  fireEvent.click(screen.getByText('Отмена'));
  await start('732');
  await act(async () => { releaseLabel(); await label; });
  expect(put).not.toHaveBeenCalled();
  read(scanner, shelf);
  await screen.findByText('Сохраняем набор на складе…');
  expect((screen.getByRole('button', { name: 'Отмена' }) as HTMLButtonElement).disabled).toBe(true);
  expect(screen.queryByRole('textbox')).toBeNull();
  expect(put.mock.calls).toEqual([[[{number: 732, revision: 'r2'}]]]);
  await act(async () => { releaseWrite(); await write; });
  await screen.findByText(/Привязано к полке/);
});

it('показывает снимки выбранного товара и сохраняет набор до повторного скана полки', async () => {
  const put = vi.fn();
  const requests: string[] = [];
  const items = [first, { ...second, title: first.title }, { id: 43, number: 733, title: 'Капот', revision: 'r3' }];
  const json = (body: unknown) => new Response(JSON.stringify(body));
  let deny = true;
  vi.stubGlobal('fetch', vi.fn(async (path: string, options: RequestInit) => {
    const url = new URL(path, 'http://localhost');
    if (options.method === 'PUT') {
      put(JSON.parse(String(options.body)));
      return json({ section: shelf });
    }
    if (url.pathname.endsWith('/item')) return json(items.find(i => String(i.number) === url.searchParams.get('code')));
    if (url.pathname.endsWith('/label')) return json([]);
    if (url.pathname.endsWith('/photos')) {
      requests.push(path);
      if (path === '/api/parts/41/photos') return json([
        { photoId: 51, url: '/front.png' }, { photoId: 52, url: '/side.png' },
      ]);
      if (path === '/api/parts/42/photos') {
        if (deny) { deny = false; return new Response(null, { status: 503 }); }
        return json([{ photoId: 53, url: '/other.png' }]);
      }
      if (path === '/api/parts/43/photos') return json([]);
      throw new Error('Неизвестный товар');
    }
    return json({ items: [], total: 0 });
  }));
  render(<ShelfBinding onChanged={() => {}} />);
  fireEvent.click(screen.getByText('Сканировать полку'));
  read('Этикетка полки', shelf);
  fireEvent.click(await screen.findByText('Привязать товары'));
  const scanner = 'Этикетка товара или той же полки';
  async function add(number: number) {
    read(scanner, String(number));
    await screen.findByText(new RegExp('Добавлен товар № ' + number));
  }
  function toggle(number: number, label = 'Фото') {
    const row = screen.getAllByRole('listitem').find(li => li.textContent?.includes('№ ' + number))!;
    fireEvent.click(within(row).getByRole('button', { name: label }));
  }
  await add(731);
  await add(732);
  expect(requests).toEqual([]);
  toggle(731);
  expect((await screen.findByRole('img', { name: 'Снимок 1 товара № 731' })).getAttribute('src')).toBe('/front.png');
  const side = screen.getByRole('img', { name: 'Снимок 2 товара № 731' });
  expect(side.getAttribute('src')).toBe('/side.png');
  fireEvent.error(side);
  await screen.findByText('Снимок 2 недоступен.');
  toggle(732);
  await screen.findByText('Не удалось загрузить фотографии.');
  expect(screen.queryByRole('img')).toBeNull();
  toggle(732, 'К сканированию');
  toggle(732);
  expect((await screen.findByRole('img', { name: 'Снимок 1 товара № 732' })).getAttribute('src')).toBe('/other.png');
  toggle(732, 'К сканированию');
  expect(document.activeElement).toBe(screen.getByRole('textbox', { name: scanner }));
  await add(733);
  toggle(733);
  await screen.findByText('Снимков нет.');
  expect(requests).toEqual(['/api/parts/41/photos', '/api/parts/42/photos', '/api/parts/42/photos', '/api/parts/43/photos']);
  expect(put).not.toHaveBeenCalled();
  toggle(733, 'К сканированию');
  read(scanner, shelf);
  await screen.findByText(/Привязано к полке/);
  expect(put.mock.calls).toEqual([[items.map(({ number, revision }) => ({ number, revision }))]]);
});
