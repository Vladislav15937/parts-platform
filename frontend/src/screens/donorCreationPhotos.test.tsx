import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { DonorScreen } from './DonorScreen';

vi.mock('../photos/resize', () => ({ resizePhoto: async (file: File) => ({
  blob: file, contentType: 'image/jpeg', width: 100, height: 100,
}) }));
vi.mock('../photos/imageFile', () => ({ looksLikeImage: async () => true,
  imageFormatsWording: () => 'JPEG' }));

let creates: number;
let requests: Array<{ key: string; photo: number }>;
let failed: boolean;
let confirmed: Set<number>;
let holdFirstConfirm: boolean;
let finishFirstConfirm: (() => void) | undefined;

beforeEach(() => {
  creates = 0;
  holdFirstConfirm = false;
  finishFirstConfirm = undefined;
  requests = [];
  failed = false;
  confirmed = new Set();
  const keys = new Map<string, number>();
  vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
    const url = String(input);
    if (url.includes('/api/catalog/vehicles')) return json({
      loadedAt: new Date().toISOString(), brands: [{ id: 1, slug: 'toyota', name: 'Toyota', nameRu: null }],
      models: [], generations: [],
    });
    if (url.endsWith('/donors/next-number')) return json({ number: 512 });
    if (url.endsWith('/donors') && init?.method === 'POST') {
      creates += 1;
      return json({ id: 9, number: 512 }, 201);
    }
    if (url.endsWith('/donors')) {
      return json(creates ? [{ id: 9, code: '512', brand: 'Toyota', model: null, year: null, vin: null,
        location: null, note: null, status: 'PURCHASED',
        previewUrl: confirmed.size ? '/photo/1' : null }] : []);
    }
    if (url.endsWith('/donors/9/photos')) {
      return json([...confirmed].map(id => ({ photoId: id, main: id === 1, url: '/photo/' + id })));
    }
    if (url.endsWith('/photos/upload-url')) {
      const body = JSON.parse(String(init?.body)) as { requestId: string };
      const photo = keys.get(body.requestId) ?? keys.size + 1;
      keys.set(body.requestId, photo);
      requests.push({ key: body.requestId, photo });
      return json({ photoId: photo, key: `donor/${photo}`, uploadUrl: `https://storage.example/${photo}` });
    }
    if (url.startsWith('https://storage.example/')) return new Response(null, { status: 200 });
    if (url.endsWith('/confirm')) {
      const photo = Number(url.split('/').at(-2));
      confirmed.add(photo);
      if (photo === 1 && holdFirstConfirm) {
        await new Promise<void>((resolve) => { finishFirstConfirm = resolve; });
      }
      if (photo === 2 && !failed) {
        failed = true;
        return json({ message: 'Сервер не отвечает' }, 503);
      }
      return new Response(null, { status: 204 });
    }
    return json([]);
  }));
});
afterEach(() => { cleanup(); vi.unstubAllGlobals(); });

const reference = { loadedAt: new Date().toISOString(), warehouses: [], supplies: [], donors: [], partNames: [] };
async function choose(): Promise<void> {
  fireEvent.change(await screen.findByPlaceholderText('тойота, toyota'), { target: { value: 'toy' } });
  fireEvent.click(await screen.findByRole('button', { name: /Toyota/ }));
}

it('три снимка одной формой: отказ виден, повтор использует прежний ключ и не заводит машину снова', async () => {
  render(<DonorScreen canManagePhotos online reference={reference} onChanged={() => {}} />);
  await choose();
  const files = ['один.jpg', 'два.jpg', 'три.jpg'].map((name) => new File(['image'], name, { type: 'image/jpeg' }));
  fireEvent.change(screen.getByLabelText('Добавить фотографии'), { target: { files } });
  expect(requests).toHaveLength(0);
  fireEvent.click(screen.getByRole('button', { name: 'Завести машину' }));
  await screen.findByText(/два.jpg — не загружена/);
  expect(screen.getByText(/Машина №512 уже заведена/)).toBeTruthy();
  expect(screen.getByText('Сервер не отвечает')).toBeTruthy();
  await expectPreview();
  expect(requests.map((request) => request.photo)).toEqual([1, 2, 3]);
  fireEvent.click(screen.getByRole('button', { name: 'Повторить: два.jpg' }));
  await screen.findByText('Машина заведена: №512. Фотографии загружены: 3');
  expect(requests.at(-1)).toEqual(requests[1]);
  expect(confirmed.size).toBe(3);
  expect(creates).toBe(1);
});

async function expectPreview(): Promise<void> {
  const row = (await screen.findByRole('cell', { name: '512 · Toyota' })).closest('tr')!;
  await waitFor(() => expect(row.querySelector('img')?.getAttribute('src')).toBe('/photo/1'));
}

it('показывает первое подтверждённое фото при заведении', async () => {
  render(<DonorScreen canManagePhotos online reference={reference} onChanged={() => {}} />);
  await choose();
  fireEvent.change(screen.getByLabelText('Добавить фотографии'), { target: { files:
    [new File(['image'], 'один.jpg', {type: 'image/jpeg'})] } });
  fireEvent.click(screen.getByRole('button', {name:'Завести машину'}));
  await screen.findByText('Машина заведена: №512. Фотографии загружены: 1');
  await waitFor(() => expect(document.querySelector('figure img')?.getAttribute('src')).toBe('/photo/1'));
  await expectPreview();
});

it('отмена формы убирает снимки и ничего не отправляет', async () => {
  render(<DonorScreen canManagePhotos online reference={reference} onChanged={() => {}} />);
  await choose();
  fireEvent.change(screen.getByLabelText('Добавить фотографии'), {
    target: { files: [new File(['image'], 'отмена.jpg', { type: 'image/jpeg' })] },
  });
  fireEvent.click(screen.getByRole('button', { name: 'Отменить создание' }));
  await waitFor(() => expect(screen.queryByText(/отмена.jpg/)).toBeNull());
  expect(requests).toHaveLength(0);
  expect(creates).toBe(0);
});
it('повторный отказ сохраняет файл и ключ для следующего повтора без сброса', async () => {
  render(<DonorScreen canManagePhotos online reference={reference} onChanged={() => {}} />);
  await choose();
  fireEvent.change(screen.getByLabelText('Добавить фотографии'), { target: { files: [
    new File(['image'], 'один.jpg', { type: 'image/jpeg' }),
    new File(['image'], 'два.jpg', { type: 'image/jpeg' }),
  ] } });
  fireEvent.click(screen.getByRole('button', { name: 'Завести машину' }));
  await screen.findByText(/два.jpg — не загружена/);
  failed = false;
  fireEvent.click(screen.getByRole('button', { name: 'Повторить: два.jpg' }));
  await waitFor(() => expect(requests).toHaveLength(3));
  await waitFor(() => expect((screen.getByRole('button', { name: 'Повторить: два.jpg' }) as HTMLButtonElement).disabled).toBe(false));
  const forbidden = screen.queryByRole('button', { name: 'Закончить без незагруженных фотографий' });
  if (forbidden) fireEvent.click(forbidden);
  expect(screen.getByText(/два.jpg — не загружена/)).toBeTruthy();
  fireEvent.click(screen.getByRole('button', { name: 'Повторить: два.jpg' }));
  await screen.findByText('Машина заведена: №512. Фотографии загружены: 2');
  expect(requests.map((request) => request.key)).toEqual([requests[0]?.key, requests[1]?.key, requests[1]?.key, requests[1]?.key]);
  expect(creates).toBe(1);
});

it('уход посреди фото останавливает следующие загрузки ушедшей формы', async () => {
  holdFirstConfirm = true;
  render(<DonorScreen canManagePhotos online reference={reference} onChanged={() => {}} />);
  await choose();
  fireEvent.change(screen.getByLabelText('Добавить фотографии'), { target: { files: [
    new File(['image'], 'один.jpg', { type: 'image/jpeg' }),
    new File(['image'], 'два.jpg', { type: 'image/jpeg' }),
  ] } });
  fireEvent.click(screen.getByRole('button', { name: 'Завести машину' }));
  await waitFor(() => expect(finishFirstConfirm).toBeTypeOf('function'));
  cleanup();
  await act(async () => { finishFirstConfirm?.(); });
  expect(requests).toHaveLength(1);
});

function json(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json' } });
}
