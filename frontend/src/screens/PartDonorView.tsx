import type { PartDonor } from '../inventory/catalog';
import { plural } from '../ui/plural';

/**
 * Машина, с которой снята позиция.
 *
 * <p>До этого карточка сообщала «Донор задан» — отметку о том, что данные
 * есть, вместо самих данных. А по телефону спрашивают именно их: подойдёт ли
 * деталь, решает не марка, а руль, коробка и привод машины, с которой её
 * сняли.
 *
 * <p>Пустые поля не показываются — по той же причине, что и в описании
 * позиции: двадцать строк, из которых заполнены шесть, это шесть строк,
 * потерянных среди прочерков.
 */
export function PartDonorView({ donor, onParts, archived }: {
  archived: boolean;
  donor: PartDonor | null;
  /** Показать остальные детали с этой машины; без обработчика — не предлагаем. */
  onParts: ((donorCode: string) => void) | undefined;
}) {
  if (donor === null) {
    return <p className="muted">Загружаем…</p>;
  }

  const rows = donorRows(donor);

  return (
    <div className="donor-view">
      {/* Число снятых деталей отвечает на вопрос, который задают первым:
          разобрана машина или с неё сняли одну эту деталь. */}
      <div className="donor-view__parts">
        <b>{donor.partsCount}</b>
        <span> {plural(donor.partsCount, 'деталь', 'детали', 'деталей')} с этой машины </span>
        {onParts !== undefined && donor.partsCount > (archived ? 0 : 1) && (
          <button type="button" className="mark__link" onClick={() => onParts(donor.code)}>
            Посмотреть
          </button>
        )}
      </div>

      <dl className="card-view__fields">
        {rows.map(([label, value]) => (
          <div key={label}>
            <dt>{label}</dt>
            <dd>{value}</dd>
          </div>
        ))}
      </dl>
    </div>
  );
}


/**
 * Строки машины словами, пустые пропущены. Одни на карточку позиции и на
 * карточку самой машины (задача 0364): одну машину два экрана обязаны
 * называть одинаково, а две копии списка разошлись бы на первом новом поле.
 */
export function donorRows(donor: PartDonor): Array<[string, string]> {
  const rows: Array<[string, string]> = [];
  const add = (label: string, value: string | number | null | undefined) => {
    if (value !== null && value !== undefined && String(value).trim() !== '') {
      rows.push([label, String(value)]);
    }
  };

  // Слова строк — с формы «Создание донора» ориентира (задача 0364).
  add('Номер донора', donor.code);
  add('Поставка', donor.supply);
  add('Статус', donor.statusName);
  // Стадия разбора — наша, у ориентира её нет: на ней держится справочник
  // приёмки (в разборе и разобранные), и статус клиента её не заменяет.
  add('Состояние', donor.status);
  add('Марка', donor.brand);
  add('Модель', donor.model);
  add('Поколение', donor.generation);
  add('Рестайлинг', donor.restyling);
  add('Кузов', donor.bodyCode);
  add('Двигатель', donor.engineCode);
  add('Год выпуска', donor.year);
  add('Расположение руля', donor.steering);
  add('КПП', donor.transmission);
  add('Привод', donor.driveType);
  add('Цвет', donor.color);
  add('Комплектация', donor.equipmentCode);
  // Пробег с разделителями разрядов: «158475» глазами не читается.
  add('Пробег, км', donor.mileageKm === null ? null : donor.mileageKm.toLocaleString('ru-RU'));
  add('VIN', donor.vin);
  add('Ссылка на видео', donor.videoUrl);
  add('Где стоит', donor.location);
  add('Описание (для клиента)', donor.clientDescription);
  add('Заметка (для вас)', donor.note);
  return rows;
}
