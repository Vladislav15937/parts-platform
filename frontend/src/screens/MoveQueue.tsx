import { PART_NUMBER_TITLE, partNumber } from '../inventory/partNumber';
import { titleWithCondition } from '../inventory/catalog';
import { OemWord } from '../inventory/OemWord';
import { count, goods, shown } from '../ui/plural';

const stages = ['COLLECTING', 'READY', 'IN_TRANSIT', 'DONE'] as const;
export type MoveStage = typeof stages[number] | 'NEW' | 'CANCELLED';
export const stageTitles: Record<MoveStage, string> = {
  NEW: 'Еще не создано',
  COLLECTING: 'Собирается',
  READY: 'Ждет отправки',
  IN_TRANSIT: 'Перемещается',
  DONE: 'Выполнен',
  CANCELLED: 'Отменено',
};

export function MoveProgress({ stage }: { stage: MoveStage }) {
  // Отмена не означает, что товар прошёл все ступени и прибыл.
  const current = stages.findIndex(value => value === stage);
  return (
    <div role="status">
      <strong>{stageTitles[stage]}</strong>{' '}
      <span aria-hidden="true">
        {stages.map((value, i) => (
          <span key={value} title={value === 'DONE' ? 'Товары перемещены' : stageTitles[value]}>
            {i > 0 && '─'}{i <= current ? '●' : '○'}
          </span>
        ))}
      </span>
    </div>
  );
}

export interface MoveRequest {
  id: number;
  fromWarehouseId: number;
  fromWarehouse: string;
  toWarehouseId: number;
  toWarehouse: string;
  qty: number;
  title: string;
  condition: string | null;
  primaryOem: string | null;
  number: number;
  dealNumber: number;
  partId: number;
}

export function MoveQueue({ rows, total, selected, onToggle }: {
  rows: readonly MoveRequest[];
  total: number;
  selected: ReadonlySet<number>;
  onToggle: (row: MoveRequest) => void;
}) {
  return (
    <>
      <p className="note">
        {rows.length === total ? goods(total) : shown(rows.length, total, 'товар', 'товара', 'товаров')}
      </p>
      {total === 0 ? <p className="note">Ничего не найдено</p> : (
        <div className="table-scroll">
          <table>
            <thead>
              <tr>
                <th scope="col" aria-label="Выбор" />
                <th scope="col">Склад отправления</th>
                <th scope="col">Склад приёмки</th>
                <th scope="col">Количество</th>
                <th scope="col">Наименование</th>
                <th scope="col">{PART_NUMBER_TITLE}</th>
                <th scope="col">Номер сделки</th>
              </tr>
            </thead>
            <tbody>
              {rows.map(row => (
                <tr key={row.id}>
                  <td>
                    <input type="checkbox"
                      aria-label={`Товар № ${partNumber(row.number)}, сделка № ${count(row.dealNumber)}`}
                      checked={selected.has(row.id)} onChange={() => onToggle(row)} />
                  </td>
                  <td>{row.fromWarehouse}</td>
                  <td>{row.toWarehouse}</td>
                  <td>{count(row.qty)}</td>
                  <td>{titleWithCondition(row.title, row.condition)}<OemWord number={row.primaryOem} /></td>
                  <td>{partNumber(row.number)}</td>
                  <td>{count(row.dealNumber)}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
    </>
  );
}
