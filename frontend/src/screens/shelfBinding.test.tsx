import { afterEach, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen, within } from '@testing-library/react';
import { ShelfBinding } from './ShelfBinding';

const shelf = '01-01-03-01-02';
const first = { number: 731, title: 'Фара', revision: 'r1' };
const second = { number: 732, title: 'Зеркало', revision: 'r2' };

afterEach(() => {
  cleanup();
  vi.unstubAllGlobals();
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

it('быстрые сканы клавиатурным сканером доходят до подтверждения в исходном порядке', async () => {
  let allowFirst!: () => void;
  const gate = new Promise<void>(resolve => { allowFirst = resolve; });
  let confirmed: unknown;
  const json = (body: unknown) => new Response(JSON.stringify(body));
  vi.stubGlobal('fetch', vi.fn(async (path: string, options: RequestInit) => {
    const url = new URL(path, 'http://localhost');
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
  read(scanner, '731');
  read(scanner, '732');
  read(scanner, shelf);
  expect(confirmed).toBeUndefined();
  allowFirst();
  await screen.findByText(/Привязано к полке/);
  expect(confirmed).toEqual([
    { number: 731, revision: 'r1' }, { number: 732, revision: 'r2' },
  ]);
});
