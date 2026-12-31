import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';

import { DonorScreen } from './DonorScreen';
import { PartDonorView } from './PartDonorView';
import { donorView } from './CatalogScreen';
import { put as cache, STORE_REFERENCE } from '../storage/db';
import { defaultQuery } from '../inventory/catalog';

const vehicleCatalog = {
  brands: [
    { id: 1, slug: 'toyota', name: 'Toyota', nameRu: 'Тойота' },
    { id: 2, slug: 'nissan', name: 'Nissan', nameRu: 'Ниссан' },
  ],
  models: [{ id: 10, brandId: 1, name: 'Camry' }, { id: 20, brandId: 2, name: 'Note' }],
  generations: [
    { id: 100, modelId: 10, name: 'XV30', yearFrom: 2001, yearTo: 2006 },
    { id: 101, modelId: 10, name: 'XV40', yearFrom: 2006, yearTo: 2011 },
    { id: 200, modelId: 20, name: 'E11', yearFrom: 2000, yearTo: 2009 },
    { id: 201, modelId: 20, name: 'E12', yearFrom: 2010, yearTo: 2020 },
  ],
};

/**
 * Машина целиком одной формой и правка после заведения (задача 0364).
 *
 * <p>До неё на форме не было руля, КПП, привода, цвета, комплектации
 * и пробега, хотя сервер их принимал, — и «Комплектация» каждой снятой
 * детали оставалась пустой. Исправить машину после заведения было нечем
 * вовсе: ошибся годом — и все детали с неё наследуют неверный год.
 */
describe('карточка машины', () => {
  let posted: Record<string, unknown> | null;
  let put: Record<string, unknown> | null;
  let puts: number;
  let vocabularyFails: boolean;
  let renamed: number | undefined;

  let release: (() => void) | undefined;
  let catalogGate: Promise<void> | null;
  let delayPut = false;
  beforeEach(() => {
    catalogGate = null;
    delayPut = false;
    renamed = 0;
    posted = null;
    put = null;
    puts = 0;
    vocabularyFails = false;
    let photoIds = [1, 2, 3];
    vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      const method = init?.method ?? 'GET';
      if (url.includes('/api/catalog/vehicles')) {
        if (catalogGate) await catalogGate;
        return json(vehicleCatalog);
      }
      if (url.endsWith('/api/intake/donor-vocabulary')) {
        if (vocabularyFails) return json({ message: 'сломалось' }, 500);
        return json({
          steering: [{ code: 'LEFT', title: 'Левый руль' }, { code: 'RIGHT', title: 'Правый руль' }],
          transmission: [{ code: 'MT', title: 'МКПП' }, { code: 'AT', title: 'АКПП' }],
          drive: [{ code: 'FWD', title: 'Передний' }, { code: 'AWD', title: 'Полный' }],
        });
      }
      if (url.endsWith('/api/intake/supplies/5/donors')) {
        return json([{
          id: 7, code: '350', brand: put?.brandId === 2 ? 'Nissan' : 'Toyota',
          model: null, year: null, location: null, note: null, status: 'DISMANTLING',
        }]);
      }
      if (url.endsWith('/api/intake/supplies/5/summary')) {
        const zero = { count: 0, amount: 0 };
        return json({
          receipts: { drafts: zero, done: zero, cancelled: zero, total: zero },
          goods: { remaining: 0, sold: 0, writtenOff: 0, total: 0 },
          donors: { count: put === null || put.supplyId === 5 ? 1 : 0, cost: 0 },
        });
      }
      if (url.endsWith('/api/intake/donors/7') && method === 'PUT') {
        puts += 1;
        put = JSON.parse(String(init?.body)) as Record<string, unknown>;
        if (delayPut) await new Promise<void>(resolve => { release = resolve; });
        const saved = details({ year: put.year as number });
        return json({ ...saved, form: { ...saved.form, ...put }, renamed });
      }
      if (url.endsWith('/api/intake/donors/7/photos/2/main') && method === 'POST') {
        photoIds = [2, 1, 3];
        return new Response(null, { status: 204 });
      }
      if (url.endsWith('/api/intake/donors/7/photos/2') && method === 'DELETE') {
        photoIds = [1, 3];
        return new Response(null, { status: 204 });
      }
      if (url.endsWith('/api/intake/donors/7/photos')) {
        return json(photoIds.map(photoId => ({ photoId, main: photoId === photoIds[0], url: '/photo/' + photoId })));
      }
      if (url.endsWith('/api/intake/donors/7')) {
        return json(details({ year: 2003 }));
      }
      if (url.endsWith('/api/intake/donors') && method === 'POST') {
        posted = JSON.parse(String(init?.body)) as Record<string, unknown>;
        return json({ id: 9, publicCode: 'A1B2C3' }, 201);
      }
      if (url.endsWith('/api/intake/donors')) {
        return json([{
          id: 7, code: '350', brand: 'Toyota', model: 'Camry', year: 2003,
          previewUrl: '/photo/' + photoIds[0], vin: null, status: 'DISMANTLING', note: null, location: null,
        }]);
      }
      return json([]);
    }));
  });

  afterEach(() => {
    cleanup();
    vi.unstubAllGlobals();
  });

  it('заводит машину со всеми полями: руль, КПП и привод — кодами из словаря сервера', async () => {
    render(<DonorScreen online reference={reference()} onChanged={() => {}} />);
    fireEvent.change(await screen.findByPlaceholderText('тойота, toyota'), { target: { value: 'toy' } });
    fireEvent.click(await screen.findByRole('button', { name: /Toyota/ }));

    await waitFor(() => expect(screen.getByRole('option', { name: 'Правый руль' })).toBeTruthy());
    fireEvent.change(screen.getByLabelText('Расположение руля'), { target: { value: 'RIGHT' } });
    fireEvent.change(screen.getByLabelText('Тип КПП'), { target: { value: 'AT' } });
    fireEvent.change(screen.getByLabelText('Привод'), { target: { value: 'FWD' } });
    fireEvent.change(screen.getByLabelText('Модель КПП'), { target: { value: 'u340e' } });
    fireEvent.change(screen.getByLabelText('Цвет'), { target: { value: 'Черный' } });
    fireEvent.change(screen.getByLabelText('Комплектация'), { target: { value: '500000' } });
    fireEvent.change(screen.getByLabelText('Пробег, км'), { target: { value: '158000' } });
    fireEvent.click(screen.getByRole('button', { name: 'Завести машину' }));

    await waitFor(() => expect(posted, 'машина не ушла на сервер').not.toBeNull());
    expect(posted).toMatchObject({
      brandId: 1, steering: 'RIGHT', transmissionType: 'AT', driveType: 'FWD',
      transmissionModel: 'U340E', color: 'Черный', equipmentCode: '500000', mileageKm: 158000,
    });
    // После заведения поля пустеют: следующая машина партии — другая.
    await waitFor(() => expect((screen.getByLabelText('Комплектация') as HTMLInputElement).value).toBe(''));
  });

  it('пробег с буквами не отправляется — сказано почему', async () => {
    render(<DonorScreen online reference={reference()} onChanged={() => {}} />);
    fireEvent.change(await screen.findByPlaceholderText('тойота, toyota'), { target: { value: 'toy' } });
    fireEvent.click(await screen.findByRole('button', { name: /Toyota/ }));
    fireEvent.change(screen.getByLabelText('Пробег, км'), { target: { value: '158 тыс' } });

    expect(screen.getByText(/Пробег — целое число километров/)).toBeTruthy();
    expect((screen.getByRole('button', { name: 'Завести машину' }) as HTMLButtonElement).disabled).toBe(true);
  });

  it('словарь не загрузился — сказано, а не пустой выбор', async () => {
    vocabularyFails = true;
    render(<DonorScreen online reference={reference()} onChanged={() => {}} />);
    await waitFor(() => expect(screen.getByText(/Руль, КПП и привод не загрузились/)).toBeTruthy());
  });

  it('карточка показывает машину словами и «N запчастей — Посмотреть» ведёт на склад', async () => {
    const opened: string[] = [];
    render(<DonorScreen online reference={reference()} onChanged={() => {}}
                        onDonorParts={(code) => opened.push(code)} />);
    fireEvent.click(await screen.findByRole('button', { name: 'Карточка' }));

    await waitFor(() => expect(screen.getByText('Правый руль')).toBeTruthy());
    expect(screen.getByText('АКПП, U340E')).toBeTruthy();
    expect(screen.getByText(/12/).closest('.donor-view__parts')?.textContent)
      .toContain('12 запчастей');

    fireEvent.click(screen.getByRole('button', { name: 'Посмотреть' }));
    expect(opened).toEqual(['350']);
  });

  it.each(['Карточка', 'Фото'])('обновляет превью после смены главного и удаления через «%s»', async (action) => {
    render(<DonorScreen online reference={reference()} onChanged={() => {}} canManagePhotos />);
    const row = within(await screen.findByRole('row', { name: /350.*Camry/ }));
    fireEvent.click(row.getByRole('button', { name: action }));
    const gallery = within((await screen.findByText(/Фотографии машины:/)).parentElement!);
    fireEvent.click((await gallery.findAllByRole('button', { name: 'Сделать главным' }))[0]!);
    await waitFor(() => expect(row.getByRole('img').getAttribute('src')).toBe('/photo/2'));
    fireEvent.click(gallery.getAllByRole('button', { name: 'Удалить' })[0]!);
    await waitFor(() => expect(row.getByRole('img').getAttribute('src')).toBe('/photo/1'));
  });

  it.each(['Карточка', 'Фото'])('сворачивание во время смены главного через %s', async (action) => {
    const original = fetch;
    let resume!: () => void;
    const pending = new Promise<void>(r => { resume = r; });
    let accepted = false;
    let refreshed = false;
    vi.stubGlobal('fetch', vi.fn(async (...args: Parameters<typeof fetch>) => {
      const result = await original(...args);
      const url = String(args[0]);
      if (url.endsWith('/main')) {
        accepted = result.status === 204;
        await pending;
      } else if (accepted && url.endsWith('/photos')) {
        refreshed = (await result.clone().json())[0].url === '/photo/2';
      }
      return result;
    }));
    render(<DonorScreen online reference={reference()} onChanged={() => {}} canManagePhotos />);
    const row = within(await screen.findByRole('row', {name: /350.*Camry/}));
    fireEvent.click(row.getByRole('button', {name: action}));
    fireEvent.click((await screen.findAllByRole('button', {name: 'Сделать главным'}))[0]!);
    await waitFor(() => expect(accepted).toBe(true));
    fireEvent.click(row.getByRole('button', {name: 'Свернуть'}));
    resume();
    await waitFor(() => expect(refreshed).toBe(true));
    await waitFor(() => expect(row.getByRole('img').getAttribute('src')).toBe('/photo/2'));
  });

  it('поздний ответ списка после смены главного не возвращает удалённый снимок', async () => {
    const original = fetch;
    let resume!: () => void;
    const pending = new Promise<void>(resolve => { resume = resolve; });
    let changing = false;
    let delayed = false;
    vi.stubGlobal('fetch', vi.fn(async (...args: Parameters<typeof fetch>) => {
      const result = await original(...args);
      const url = String(args[0]);
      if (url.endsWith('/main')) changing = true;
      if (changing && !delayed && url.endsWith('/api/intake/donors')) {
        delayed = true;
        await pending;
      }
      return result;
    }));
    render(<DonorScreen online reference={reference()} onChanged={() => {}} canManagePhotos />);
    const row = within(await screen.findByRole('row', { name: /350.*Camry/ }));
    fireEvent.click(row.getByRole('button', { name: 'Фото' }));
    fireEvent.click((await screen.findAllByRole('button', { name: 'Сделать главным' }))[0]!);
    await waitFor(() => expect(delayed).toBe(true));
    const gallery = within(screen.getByText(/Фотографии машины:/).parentElement!);
    await waitFor(() => expect(gallery.getAllByRole('img')[0]?.getAttribute('src')).toBe('/photo/2'));
    fireEvent.click(gallery.getAllByRole('button', { name: 'Удалить' })[0]!);
    await waitFor(() => expect(gallery.getAllByRole('img')[0]?.getAttribute('src')).toBe('/photo/1'));
    await act(async () => { resume(); await pending; });
    expect(row.getByRole('img').getAttribute('src')).toBe('/photo/1');
  });

  it('показывает в открытой со склада карточке все три снимка этой машины', async () => {
    render(<DonorScreen online reference={reference()} onChanged={() => {}} openDonorId={7} canManagePhotos={false} />);
    expect(await screen.findAllByAltText('Снимок машины')).toHaveLength(3);
    const photos = within(screen.getByText(/Фотографии машины: №350/).parentElement!);
    expect((photos.getByLabelText('Добавить фото машины') as HTMLInputElement).disabled).toBe(true);
    for (const action of photos.getAllByRole('button')) expect((action as HTMLButtonElement).disabled).toBe(true);
    expect(photos.getByText(/Нет права/)).toBeTruthy();
    expect(screen.getByText('АКПП, U340E')).toBeTruthy();
  });

  it('с архивной позиции можно посмотреть одну оставшуюся активную деталь машины', () => {
    const open = vi.fn();
    render(<PartDonorView archived donor={{ ...details({ year: 2003 }).card, partsCount: 1 }} onParts={open} />);
    fireEvent.click(screen.getByRole('button', { name: 'Посмотреть' }));
    expect(open).toHaveBeenCalledWith('350');
  });

  it('«карандаш» исправляет год, а нетронутое уезжает тем, что лежало', async () => {
    render(<DonorScreen online reference={reference()} onChanged={() => {}} />);
    fireEvent.click(await screen.findByRole('button', { name: 'Карточка' }));
    fireEvent.click(await screen.findByRole('button', { name: '✎ Изменить' }));

    const card = screen.getByRole('button', { name: 'Сохранить' }).closest('.donor-view') as HTMLElement;
    expect((within(card).getByLabelText('Год') as HTMLInputElement).value).toBe('2003');
    expect((within(card).getByLabelText('Расположение руля') as HTMLSelectElement).value).toBe('RIGHT');
    fireEvent.change(within(card).getByLabelText('Год'), { target: { value: '2004' } });
    fireEvent.click(within(card).getByRole('button', { name: 'Сохранить' }));

    await waitFor(() => expect(put, 'правка не ушла на сервер').not.toBeNull());
    expect(put).toMatchObject({
      year: 2004, brandId: 1, generationId: 100, supplyId: 5, steering: 'RIGHT', transmissionModel: 'U340E',
      mileageKm: 158000, equipmentCode: '500000',
    });
    await waitFor(() => expect(screen.getByText('Машина исправлена.')).toBeTruthy());
    expect(screen.getByText('2004')).toBeTruthy();
  });

  it('исправляет машину и поставку у донора с позициями', async () => {
    render(<DonorScreen online reference={reference()} onChanged={() => {}} />);
    fireEvent.click(await screen.findByRole('button', { name: 'Карточка' }));
    fireEvent.click(await screen.findByRole('button', { name: '✎ Изменить' }));
    const card = within(screen.getByText('Сохранить').closest('.donor-view') as HTMLElement);
    for (const field of ['Марка', 'Модель', 'Поколение', 'Поставка']) {
      fireEvent.click(card.getByRole('button', { name: `Изменить: ${field}` }));
    }
    const select = (name: string) => card.getByLabelText<HTMLSelectElement>(name);
    expect(select('Марка').selectedOptions[0]?.textContent).toBe('Toyota');
    expect(select('Модель').value).toBe('10');
    expect(select('Поколение').value).toBe('100');
    expect(select('Поставка').value).toBe('5');
    fireEvent.change(card.getByLabelText('Поиск марки'), { target: { value: 'нисс' } });
    expect(card.getByRole('option', { name: 'Nissan' })).toBeTruthy();
    fireEvent.change(select('Марка'), { target: { value: '2' } });
    expect(select('Модель').value).toBe('');
    expect(card.queryByLabelText('Поколение')).toBeNull();
    expect(card.queryByRole('option', { name: 'Camry' })).toBeNull();
    fireEvent.change(select('Модель'), { target: { value: '20' } });
    fireEvent.change(select('Поколение'), { target: { value: '200' } });
    fireEvent.change(card.getByLabelText('Год'), { target: { value: '2015' } });
    fireEvent.change(card.getByLabelText('Поиск поставки'), { target: { value: '17' } });
    fireEvent.change(select('Поставка'), { target: { value: '6' } });
    fireEvent.click(card.getByRole('button', { name: 'Сохранить' }));
    await waitFor(() => expect(put).toMatchObject({
      brandId: 2, modelId: 20, generationId: 200, supplyId: 6, color: 'Черный',
    }));
  });

  it('свёрнутая во время сохранения карточка обновляет итоги партии', async () => {
    delayPut = true;
    render(<DonorScreen online reference={reference()} onChanged={() => {}} />);
    const row = (await screen.findByText('Контейнер №16')).closest('tr') as HTMLElement;
    fireEvent.click(within(row).getByRole('button', { name: 'Итоги' }));
    expect(await screen.findByText('Всего — 1 шт. (себестоимость 0 руб.)')).toBeTruthy();
    fireEvent.click(await screen.findByRole('button', { name: 'Карточка' }));
    fireEvent.click(await screen.findByRole('button', { name: '✎ Изменить' }));
    const card = within(screen.getByText('Сохранить').closest('.donor-view') as HTMLElement);
    fireEvent.click(card.getByRole('button', { name: 'Изменить: Поставка' }));
    fireEvent.change(card.getByLabelText('Поставка'), { target: { value: '' } });
    fireEvent.click(card.getByRole('button', { name: 'Сохранить' }));
    await waitFor(() => expect(put).toMatchObject({ brandId: 1, modelId: 10, generationId: 100, supplyId: null }));
    fireEvent.click(screen.getByRole('button', { name: 'Свернуть' }));
    release!();
    expect(await screen.findByText('Всего — 0 шт. (себестоимость 0 руб.)')).toBeTruthy();
  });

  it('открытый список машин видит новую марку при прежней поставке', async () => {
    render(<DonorScreen online reference={reference()} onChanged={() => {}} />);
    const row = (await screen.findByText('Контейнер №16')).closest('tr') as HTMLElement;
    fireEvent.click(within(row).getByRole('button', { name: 'Машины' }));
    expect(await screen.findByText(/350 · Toyota ·/)).toBeTruthy();
    fireEvent.click(await screen.findByRole('button', { name: 'Карточка' }));
    fireEvent.click(await screen.findByRole('button', { name: '✎ Изменить' }));
    const card = within(screen.getByText('Сохранить').closest('.donor-view') as HTMLElement);
    fireEvent.click(card.getByRole('button', { name: 'Изменить: Марка' }));
    fireEvent.change(card.getByLabelText('Марка'), { target: { value: '2' } });
    fireEvent.click(card.getByRole('button', { name: 'Сохранить' }));
    await waitFor(() => expect(put).toMatchObject({ brandId: 2, supplyId: 5 }));
    expect(await screen.findByText(/350 · Nissan ·/)).toBeTruthy();
  });

  it('у одноимённых поставок вид различается, пустой номер не выводится', async () => {
    render(<DonorScreen online reference={reference()} onChanged={() => {}} />);
    fireEvent.click(await screen.findByRole('button', { name: 'Изменить: Поставка' }));
    const creation = screen.getByLabelText('Поставка');
    expect(within(creation).getByRole('option', { name: 'Поставка · без поставщика' })).toBeTruthy();
    fireEvent.click(await screen.findByRole('button', { name: 'Карточка' }));
    fireEvent.click(await screen.findByRole('button', { name: '✎ Изменить' }));
    const card = within(screen.getByText('Сохранить').closest('.donor-view') as HTMLElement);
    fireEvent.click(card.getByRole('button', { name: 'Изменить: Поставка' }));
    const names = Array.from(card.getByLabelText<HTMLSelectElement>('Поставка').options).map((option) => option.textContent);
    expect(names).toContain('Контейнер №16 · без поставщика');
    expect(names).toContain('Поставка №16 · без поставщика');
    expect(names).toContain('Поставка · без поставщика');
    fireEvent.change(card.getByLabelText('Поиск поставки'), { target: { value: 'поставка' } });
    expect(card.getByRole('option', { name: 'Поставка №16 · без поставщика' })).toBeTruthy();
  });
  it('автоматическое поколение следует за исправленным годом', async () => {
    render(<DonorScreen online reference={reference()} onChanged={() => {}} />);
    fireEvent.click(await screen.findByRole('button', { name: 'Карточка' }));
    fireEvent.click(await screen.findByRole('button', { name: '✎ Изменить' }));
    const card = within(screen.getByText('Сохранить').closest('.donor-view') as HTMLElement);
    fireEvent.click(card.getByRole('button', { name: 'Изменить: Марка' }));
    fireEvent.change(card.getByLabelText('Марка'), { target: { value: '2' } });
    fireEvent.click(card.getByRole('button', { name: 'Изменить: Модель' }));
    fireEvent.change(card.getByLabelText('Модель'), { target: { value: '20' } });
    fireEvent.change(card.getByLabelText('Рестайлинг'), { target: { value: 'первый' } });
    fireEvent.change(card.getByLabelText('Год'), { target: { value: '2015' } });
    fireEvent.click(card.getByRole('button', { name: 'Сохранить' }));
    await waitFor(() => expect(put?.year).toEqual(2015));
    expect(put).toMatchObject({ generationId: null, restyling: null });
  });
  it.each(['2006', '1999', ''])('учитывает настоящее поколение при подборе по году «%s»', async (year) => {
    render(<DonorScreen online reference={reference()} onChanged={() => {}} />);
    fireEvent.click(await screen.findByRole('button', { name: 'Карточка' }));
    fireEvent.click(await screen.findByRole('button', { name: '✎ Изменить' }));
    const card = within(screen.getByText('Сохранить').closest('.donor-view') as HTMLElement);
    const restyling = card.getByLabelText<HTMLInputElement>('Рестайлинг');
    const yearField = card.getByLabelText('Год');
    fireEvent.click(card.getByRole('button', { name: 'Изменить: Поколение' }));
    fireEvent.change(card.getByLabelText('Поколение'), { target: { value: '' } });
    expect(restyling.value).toBe('1 рест.');
    for (const value of ['', '2', '20', '200', '2004']) {
      fireEvent.change(yearField, { target: { value } });
    }
    expect(restyling.value).toBe('1 рест.');
    fireEvent.change(yearField, { target: { value: year } });
    fireEvent.blur(yearField);
    expect(restyling.value).toBe('');
    if (year === '2006') fireEvent.change(restyling, { target: { value: '2 рест.' } });
    fireEvent.click(card.getByRole('button', { name: 'Сохранить' }));
    await waitFor(() => expect(put).toMatchObject({
      generationId: null, restyling: year === '2006' ? '2 рест.' : null,
    }));
  });

  it.each([
    ['создание', 'ожидается'], ['правка', 'ожидается'],
    ['создание', 'получен'], ['правка', 'получен'],
    ['создание', 'недоступен'], ['правка', 'недоступен'],
  ])('%s при сохранении слова, когда свежий справочник %s', async (mode, refreshState) => {
    await cache(STORE_REFERENCE, {
      ...vehicleCatalog, loadedAt: new Date(Date.now() - 8 * 24 * 60 * 60 * 1000).toISOString(),
      generations: [{ ...vehicleCatalog.generations[0], yearTo: null }],
    }, 'vehicles');
    let refresh!: () => void;
    let fail!: () => void;
    catalogGate = new Promise<void>((resolve, reject) => {
      refresh = resolve;
      fail = () => reject(new Error('нет связи'));
    });
    render(<DonorScreen online reference={reference()} onChanged={() => {}} />);
    let fields = within(document.body);
    if (mode === 'правка') {
      fireEvent.click(await screen.findByRole('button', { name: 'Карточка' }));
      fireEvent.click(await screen.findByRole('button', { name: '✎ Изменить' }));
      fields = within(screen.getByText('Сохранить').closest('.donor-view') as HTMLElement);
      fireEvent.click(fields.getByRole('button', { name: 'Изменить: Поколение' }));
      fireEvent.change(fields.getByLabelText('Поколение'), { target: { value: '' } });
    } else {
      fireEvent.change(await fields.findByPlaceholderText('тойота, toyota'), { target: { value: 'toy' } });
      fireEvent.click(await fields.findByRole('button', { name: /Toyota/ }));
      fireEvent.change(fields.getByLabelText('Модель'), { target: { value: '10' } });
    }
    fireEvent.change(fields.getByLabelText('Год'), { target: { value: '2008' } });
    const restyling = fields.getByLabelText<HTMLInputElement>('Рестайлинг');
    fireEvent.change(restyling, { target: { value: 'из старого справочника' } });
    if (refreshState === 'получен') {
      refresh();
      await fields.findByRole('option', { name: 'XV40' });
      expect(restyling.value).toBe('');
      // Тот же текст разрешено заново вписать уже для другого поколения.
      fireEvent.change(restyling, { target: { value: 'из старого справочника' } });
    } else if (refreshState === 'недоступен') {
      fail();
    }
    fireEvent.click(fields.getByRole('button', { name: mode === 'правка' ? 'Сохранить' : 'Завести машину' }));
    await waitFor(() => expect(mode === 'правка' ? put : posted).toMatchObject({
      generationId: null, restyling: 'из старого справочника',
      restylingContext: { generationId: refreshState === 'получен' ? 101 : 100 },
    }));
    if (refreshState === 'ожидается') refresh();
  });

  // Задача 0383: правка года тянет за собой названия деталей машины, и экран
  // называет, сколько их; ноль про позиции не говорит ничего.
  it('правка, переименовавшая позиции, называет их число', async () => {
    renamed = 65;
    render(<DonorScreen online reference={reference()} onChanged={() => {}} />);
    fireEvent.click(await screen.findByRole('button', { name: 'Карточка' }));
    fireEvent.click(await screen.findByRole('button', { name: '✎ Изменить' }));
    const card = screen.getByRole('button', { name: 'Сохранить' }).closest('.donor-view') as HTMLElement;
    fireEvent.change(within(card).getByLabelText('Год'), { target: { value: '2004' } });
    fireEvent.click(within(card).getByRole('button', { name: 'Сохранить' }));

    await waitFor(() => expect(
      screen.getByText('Машина исправлена; переименовано позиций: 65')).toBeTruthy());
  });

  it('ответ без числа переименованных (прежняя сборка) — без слов про позиции', async () => {
    renamed = undefined;
    render(<DonorScreen online reference={reference()} onChanged={() => {}} />);
    fireEvent.click(await screen.findByRole('button', { name: 'Карточка' }));
    fireEvent.click(await screen.findByRole('button', { name: '✎ Изменить' }));
    const card = screen.getByRole('button', { name: 'Сохранить' }).closest('.donor-view') as HTMLElement;
    fireEvent.click(within(card).getByRole('button', { name: 'Сохранить' }));

    await waitFor(() => expect(screen.getByText('Машина исправлена.')).toBeTruthy());
    expect(screen.queryByText(/переименовано/)).toBeNull();
  });

  it('«Отменить» закрывает форму и ничего не отправляет', async () => {
    render(<DonorScreen online reference={reference()} onChanged={() => {}} />);
    fireEvent.click(await screen.findByRole('button', { name: 'Карточка' }));
    fireEvent.click(await screen.findByRole('button', { name: '✎ Изменить' }));
    const card = screen.getByRole('button', { name: 'Отменить' }).closest('.donor-view') as HTMLElement;
    fireEvent.change(within(card).getByLabelText('Год'), { target: { value: '1999' } });
    fireEvent.click(within(card).getByRole('button', { name: 'Отменить' }));

    expect(screen.getByText('2003')).toBeTruthy();
    expect(screen.queryByText('1999')).toBeNull();
    expect(puts).toBe(0);
  });
});

describe('склад с карточки машины', () => {
  it('снимает прочие отборы, показывает отсутствующие и включает колонку номера донора', () => {
    const base = defaultQuery(50);
    const view = donorView(
      { query: { ...base, q: 'фара', missing: false, columns: { brand: 'Ford' } }, visible: ['title'] },
      '350');

    expect(view.query.columns).toEqual({ linkedDonor: '350' });
    expect(view.query.q).toBe(base.q);
    // Плитка считает и проданное — без отсутствующих число разошлось бы со строками.
    expect(view.query.missing).toBe(true);
    expect(view.visible).toContain('donor');
  });
});

function details({ year }: { year: number }) {
  return {
    card: {
      id: 7, code: '350', status: 'В разборе', supply: 'Контейнер №16', brand: 'Toyota',
      model: 'Camry', generation: null, bodyCode: 'ACV30', engineCode: null, year,
      steering: 'Правый руль', transmission: 'АКПП, U340E', driveType: 'Передний',
      color: 'Черный', equipmentCode: '500000', mileageKm: 158000, vin: null,
      location: 'ряд 2', note: null, partsCount: 12,
    },
    form: {
      brandId: 1, modelId: 10, generationId: 100, year, bodyCode: 'ACV30', restyling: '1 рест.',
      engineCode: null, steering: 'RIGHT', transmissionType: 'AT', transmissionModel: 'U340E',
      driveType: 'FWD', color: 'Черный', equipmentCode: '500000', vin: null,
      mileageKm: 158000, supplyId: 5, note: null,
    },
  };
}

function reference(): never {
  return { warehouses: [], supplies: [
    { id: 5, number: '16', kind: 'CONTAINER' },
    { id: 6, number: '17', kind: 'CONTAINER' },
    { id: 7, number: '16', kind: 'OTHER' },
    { id: 8, number: '', kind: 'OTHER' },
  ].map(supply => ({
    ...supply, status: 'ARRIVED', supplierName: null, arrivedOn: '2026-01-02',
  })), donors: [], cells: [], partNames: [] } as never;
}

function json(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'Content-Type': 'application/json' },
  });
}
