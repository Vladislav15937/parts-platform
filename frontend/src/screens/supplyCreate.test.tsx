import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';

import { DonorScreen } from './DonorScreen';

/**
 * Поставку можно завести с экрана.
 *
 * <p><b>Зачем.</b> `POST /api/intake/supplies` написан с самого начала,
 * и звать его было некому: список поставок приезжал справочником, а новую
 * завести было нельзя ниоткуда. У переехавшего клиента их восемнадцать —
 * все из переноса, — и следующий пришедший контейнер записать было бы
 * не на что: приёмщик выбрал бы «не указана», и связь детали с партией
 * потерялась бы навсегда.
 *
 * <p>Рядом с выбором поставки, а не отдельным разделом: контейнер и машины
 * приходят вместе, и заводит их один человек за один заход.
 */
describe('заведение поставки', () => {
  let sent: unknown;
  let refreshed: number;
  let rejectSupply: boolean;

  beforeEach(() => {
    // jsdom реализует элемент dialog без нативного showModal браузера.
    Object.defineProperty(HTMLDialogElement.prototype, 'showModal', {
      configurable: true, value() { this.setAttribute('open', ''); },
    });
    sent = null;
    refreshed = 0;
    rejectSupply = false;
    vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      if (url.includes('/api/intake/supplies')) {
        sent = JSON.parse(String(init?.body ?? 'null'));
        if (rejectSupply) return json({ message: 'Не удалось сохранить поставку' }, 409);
        return json({ id: 19, number: '18', kind: 'CONTAINER', status: 'EXPECTED' });
      }
      if (url.includes('/api/catalog/vehicles')) {
        return json({ brands: [], models: [], generations: [] });
      }
      if (url.includes('/api/intake/donors')) {
        return json([]);
      }
      return json([]);
    }));
  });

  afterEach(() => {
    cleanup();
    Reflect.deleteProperty(HTMLDialogElement.prototype, 'showModal');
    vi.unstubAllGlobals();
  });

  it('уходит на сервер и обновляет справочник', async () => {
    render(<DonorScreen online reference={reference()} onChanged={() => { refreshed += 1; }} />);
    const year = await screen.findByLabelText('Год') as HTMLInputElement;
    fireEvent.change(year, { target: { value: '2012' } });
    const dialog = await openSupply();
    fireEvent.change(dialog.getByLabelText('Название'), { target: { value: ' 18 ' } });
    fireEvent.click(dialog.getByText('Вид и поставщик'));
    fireEvent.change(dialog.getByLabelText('Поставщик'), { target: { value: 'Иокогама' } });
    fireEvent.click(dialog.getByRole('button', { name: 'Добавить' }));

    await waitFor(() => expect(sent, 'поставка не ушла на сервер').not.toBeNull());
    // Пробелы срезаны, вид по умолчанию — контейнер: основной поток
    // у клиентов с японским товаром.
    expect(sent).toEqual({ number: '18', kind: 'CONTAINER', supplierName: 'Иокогама' });

    // Справочник обязан перечитаться: иначе заведённая поставка не появится
    // в списке ни здесь, ни у приёмщика на телефоне.
    await waitFor(() => expect(refreshed, 'справочник не перечитан').toBe(1));
    expect((screen.getByLabelText('Поставка') as HTMLSelectElement).value).toBe('19');
    expect(screen.getByRole('option', { name: 'Контейнер №18' })).toBeTruthy();
    expect(year.value).toBe('2012');
  });

  it('находит имеющуюся по поставщику и сохраняет выбор при отказе и отмене новой', async () => {
    render(<DonorScreen online reference={reference()} onChanged={() => { refreshed += 1; }} />);
    fireEvent.click(await screen.findByRole('button', { name: 'Изменить: Поставка' }));
    const search = screen.getByLabelText('Поиск поставки');
    fireEvent.change(search, { target: { value: '  юГ  ' } });
    expect(screen.getByRole('option', { name: /Закупка №17/ })).toBeTruthy();
    expect(screen.queryByRole('option', { name: /Контейнер №12/ })).toBeNull();
    const select = screen.getByLabelText('Поставка') as HTMLSelectElement;
    fireEvent.change(select, { target: { value: '17' } });
    fireEvent.click(screen.getByRole('button', { name: '+ Новая поставка' }));
    const dialog = within(screen.getByRole('dialog', { name: 'Новая поставка' }));
    rejectSupply = true;
    fireEvent.change(dialog.getByLabelText('Название'), { target: { value: '18' } });
    fireEvent.click(dialog.getByRole('button', { name: 'Добавить' }));
    expect((await dialog.findByRole('alert')).textContent).toBe('Не удалось сохранить поставку');
    expect((dialog.getByLabelText('Название') as HTMLInputElement).value).toBe('18');
    fireEvent.click(dialog.getByRole('button', { name: 'Закрыть' }));
    expect(select.value).toBe('17');
    expect(refreshed).toBe(0);
  });

  it('без номера не отправляется', async () => {
    render(<DonorScreen online reference={reference()} onChanged={() => {}} />);
    const dialog = await openSupply();
    const button = dialog.getByRole('button', { name: 'Добавить' });
    fireEvent.click(dialog.getByRole('button', { name: 'Закрыть' }));
    expect(sent).toBeNull();

    expect((button as HTMLButtonElement).disabled,
      'пустой номер уехал бы на сервер').toBe(true);
  });
});

async function openSupply() {
  fireEvent.click(await screen.findByRole('button', { name: 'Изменить: Поставка' }));
  fireEvent.click(screen.getByRole('button', { name: '+ Новая поставка' }));
  return within(screen.getByRole('dialog', { name: 'Новая поставка' }));
}

function reference(): never {
  return { warehouses: [], supplies: [
    { id: 17, number: '17', kind: 'PURCHASE', supplierName: 'Юг', arrivedOn: null, status: 'EXPECTED' },
    { id: 12, number: '12', kind: 'CONTAINER', supplierName: 'Север', arrivedOn: null, status: 'EXPECTED' },
  ], donors: [], cells: [], partNames: [] } as never;
}

function json(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'Content-Type': 'application/json' },
  });
}
