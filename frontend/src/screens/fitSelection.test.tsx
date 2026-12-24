import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { FitSelection } from './FitSelection';
import type { Applicability } from '../inventory/catalog';
import { addApplicability } from '../inventory/catalog';

vi.mock('../inventory/catalog', () => ({ addApplicability: vi.fn() }));

const fit: Applicability = {
  id: 21, verified: true, brandId: 1, modelId: 2, generationId: 3,
  brand: 'Toyota', model: 'Camry', generation: '2001–2006', yearFrom: 2001, yearTo: 2006,
  selection: { bodyIds: [11], motorIds: [31], choices: {
    bodies: [{ id: 11, name: 'ACV30' }, { id: 12, name: 'MCV30' }],
    motors: [{ id: 31, name: '2AZ-FE' }, { id: 32, name: '1MZ-FE' }],
  } },
};
beforeEach(() => vi.clearAllMocks());
afterEach(cleanup);

it('показывает сохранённый выбор после открытия и отправляет оба массива с поколением', async () => {
  const saved = { ...fit, selection: { ...fit.selection!, bodyIds: [11, 12] } };
  vi.mocked(addApplicability).mockResolvedValue([saved]);
  const onSaved = vi.fn();
  const onBusyChange = vi.fn();
  const { rerender } = render(<FitSelection partId={5} fit={fit} engineMatters editable onSaved={onSaved} onBusyChange={onBusyChange} />);
  expect((screen.getByLabelText('ACV30') as HTMLInputElement).checked).toBe(true);
  expect((screen.getByLabelText('MCV30') as HTMLInputElement).checked).toBe(false);
  expect((screen.getByLabelText('2AZ-FE') as HTMLInputElement).checked).toBe(true);
  fireEvent.click(screen.getByLabelText('MCV30'));
  await waitFor(() => expect(onSaved).toHaveBeenCalledWith([saved]));
  expect(addApplicability).toHaveBeenCalledWith(5, 1, 2, 3, [11, 12], [31], 21);
  expect(onBusyChange.mock.calls).toEqual([[true], [false]]);
  rerender(<FitSelection partId={5} fit={saved} engineMatters editable onSaved={onSaved} />);
  expect((screen.getByLabelText('MCV30') as HTMLInputElement).checked).toBe(true);
});

it('различает «любой» и «не выбраны» и запрещает скрытый выбор двигателя', () => {
  const empty = { ...fit, selection: { ...fit.selection!, motorIds: [] } };
  const { rerender } = render(<FitSelection partId={5} fit={empty} engineMatters={false} editable onSaved={vi.fn()} />);
  expect(screen.getByText('Двигатели — любой двигатель')).not.toBeNull();
  expect(screen.getByLabelText('2AZ-FE').closest('fieldset')?.disabled).toBe(true);
  rerender(<FitSelection partId={5} fit={empty} engineMatters editable onSaved={vi.fn()} />);
  expect(screen.getByText('Двигатели — не выбраны')).not.toBeNull();
  expect(screen.getByLabelText('2AZ-FE').closest('fieldset')?.disabled).toBe(false);
});
