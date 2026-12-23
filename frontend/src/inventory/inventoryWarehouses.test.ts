import { beforeEach, expect, it, vi } from 'vitest';
import { enqueue, listOutbox, processOutbox } from '../outbox/outbox';
import { getAll, remove, STORE_OUTBOX } from '../storage/db';
import type { OutboxRecord } from '../outbox/outbox';
import { forgetSession, lineKey, loadLocal, rememberCount, rememberUnlistedLine, resolvePartScan, statusOf } from './inventory';
import type { InventoryLine, WarehouseCode } from './inventory';

const { request } = vi.hoisted(() => ({ request: vi.fn() }));
vi.mock('../api/client', async (original) => ({
  ...await original<typeof import('../api/client')>(), request,
}));

const line = (warehouseId: number): InventoryLine => ({
  partId: 42, warehouseId, warehouseName: warehouseId === 2 ? 'Склад А' : 'Склад Б',
  number: 347, title: 'Фара', cellId: null, cellCode: null,
  qtyExpected: warehouseId === 2 ? '5' : '7', qtyCounted: null,
});

beforeEach(async () => {
  await forgetSession();
  for (const record of await getAll<OutboxRecord>(STORE_OUTBOX)) await remove(STORE_OUTBOX, record.id);
  request.mockReset();
  request.mockResolvedValue(undefined);
});

it('два склада одной детали сохраняют независимые 4/9 после чтения телефона', async () => {
  await rememberUnlistedLine(line(2));
  await rememberUnlistedLine(line(3));
  await rememberCount(42, '4', 2);
  let local = await loadLocal();
  expect(local.lines).toHaveLength(2);
  expect(statusOf(line(2), local.counts)).toBe('scanned');
  expect(statusOf(line(3), local.counts)).toBe('unscanned');
  await rememberCount(42, '9', 3);
  local = await loadLocal();
  expect(local.counts[lineKey(line(2))]?.qty).toBe('4');
  expect(local.counts[lineKey(line(3))]?.qty).toBe('9');
});

it('два быстрых внесения не теряют соседний склад в IndexedDB', async () => {
  await Promise.all([rememberUnlistedLine(line(2)), rememberUnlistedLine(line(3))]);
  await Promise.all([rememberCount(42, '4', 2), rememberCount(42, '9', 3)]);
  const local = await loadLocal();
  expect(local.lines).toHaveLength(2);
  expect(local.counts[lineKey(line(2))]?.qty).toBe('4');
  expect(local.counts[lineKey(line(3))]?.qty).toBe('9');
});

it('очередь отправляет склад каждой строки, старая запись без склада остаётся прежней', async () => {
  for (const [warehouseId, qty] of [[2, '4'], [3, '9']] as const) {
    await enqueue('count', { sessionId: 7, partId: 42, warehouseId, qty, countedAt: Date.now() }, 'Фара');
  }
  await enqueue('count', { sessionId: 8, partId: 42, qty: '5', countedAt: Date.now() }, 'Старый лист');
  await processOutbox();
  const bodies = request.mock.calls.map((call) => (call[1] as { body: unknown }).body);
  expect(bodies[0]).toMatchObject({ partId: 42, warehouseId: 2, qty: '4' });
  expect(bodies[1]).toMatchObject({ partId: 42, warehouseId: 3, qty: '9' });
  expect(bodies[2]).not.toHaveProperty('warehouseId');
  expect(await listOutbox()).toEqual([]);
});

it('одинаковый код на двух складах не выбирает первый; явный склад выбирает его строку', () => {
  const codes: WarehouseCode[] = [2, 3].map((warehouseId) => ({
    ...line(warehouseId), publicCode: 'old-code', barcode: '4600123',
  }));
  expect(resolvePartScan(codes, [line(2), line(3)], '347')).toEqual({ kind: 'choose-warehouse' });
  expect(resolvePartScan(codes, [line(2), line(3)], '4600123', 3))
    .toEqual({ kind: 'listed', partId: 42, warehouseId: 3 });
  expect(resolvePartScan(codes, [line(2)], 'old-code', 3))
    .toEqual({ kind: 'unlisted', code: codes[1] });
});
