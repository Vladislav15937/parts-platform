import { afterAll, afterEach, beforeAll, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen } from '@testing-library/react';
import { InventoryScreen } from './InventoryScreen';
import type { Reference } from '../reference/reference';
import { closeBrowser, measureLayout, measureOverflow, openBrowser } from '../test/narrowViewport';

beforeAll(async () => { await openBrowser(); }, 60_000);
afterAll(async () => { await closeBrowser(); });
afterEach(() => { cleanup(); vi.unstubAllGlobals(); });

it('три режима открытого окна на телефоне: поля читаемы, содержимое не вылезает вбок', async () => {
  vi.stubGlobal('fetch', vi.fn(async () => new Response('{"count":17}', {
    headers: { 'Content-Type': 'application/json' },
  })));
  const reference: Reference = {
    loadedAt: new Date().toISOString(), supplies: [], donors: [],
    warehouses: [{ id: 2, name: 'Основной склад на Ткацкой, бокс 3 (второй этаж)', cells: [] }],
    partNames: [{ id: 42, name: 'Насос гидроусилителя рулевого управления', matched: true, usageCount: 1 }],
  };
  render(<InventoryScreen reference={reference} onCount={vi.fn()} />);
  fireEvent.click(screen.getByRole('button', { name: 'Новая инвентаризация' }));
  fireEvent.change(screen.getByLabelText('Склад'), { target: { value: '2' } });
  for (const mode of ['Часть склада', 'Автозапчасти', 'Шины и диски']) {
    fireEvent.click(screen.getByRole('button', { name: mode }));
    if (mode === 'Автозапчасти') fireEvent.change(screen.getByLabelText('Наименование'), { target: { value: '42' } });
    await screen.findByText('Найдено товаров: 17');
    const html = document.body.innerHTML;
    const selectors = ['.modal', '.modal label', '.modal select', '.modal button'];
    const measured = await measureLayout(html, selectors);
    expect(measured.boxes['.modal'], mode).toHaveLength(1);
    expect(measured.scrollWidth, mode).toBe(measured.clientWidth);
    const controls = measured.boxes['.modal select'] ?? [];
    expect(controls.length, `нет полей: ${mode}`).toBeGreaterThanOrEqual(2);
    for (const box of controls) {
      expect(box.width, `поле сжато: ${mode}`).toBeGreaterThanOrEqual(220);
      expect(box.height, `поле сплющено: ${mode}`).toBeGreaterThanOrEqual(44);
    }
    const outside = selectors.flatMap((selector) => (measured.boxes[selector] ?? [])
      .filter((box) => box.left < 0 || box.right > measured.clientWidth));
    expect(outside, `за экраном: ${mode}`).toEqual([]);
    expect(await measureOverflow(html, '.modal label, .modal select, .modal button, .modal h3, .modal .note'), mode)
      .toEqual([]);
  }
}, 30_000);
