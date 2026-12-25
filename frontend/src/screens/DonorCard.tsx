import { useEffect, useState } from 'react';
import { ApiError } from '../api/client';
import {
  donorCard,
  updateDonor,
  donorSavedMessage,
  type DonorDetails,
  type DonorFields,
  type DonorOption,
  type DonorVocabulary,
} from '../intake/donors';
import { plural } from '../ui/plural';
import { useMounted } from '../ui/useMounted';
import { donorRows } from './PartDonorView';

/** Словарь руля, КПП и привода: пока грузится, не загрузился, есть. */
export type VocabularyState = DonorVocabulary | 'loading' | 'failed';

/**
 * Поля машины, которых до задачи 0364 на форме не было вовсе, хотя сервер
 * их принимал: руль, КПП, привод, цвет, комплектация, пробег. Одни на
 * заведение и на правку — две формы одной машины разошлись бы на первом
 * новом поле.
 */
export interface DonorSpec {
  steering: string;
  transmissionType: string;
  transmissionModel: string;
  driveType: string;
  color: string;
  equipmentCode: string;
  /** Строкой, как в поле: пустое — «не заполнено». */
  mileage: string;
}

export const EMPTY_SPEC: DonorSpec = {
  steering: '',
  transmissionType: '',
  transmissionModel: '',
  driveType: '',
  color: '',
  equipmentCode: '',
  mileage: '',
};

/** Пробег — целое неотрицательное; иначе форма скажет об этом до отправки. */
export function mileageBad(value: string): boolean {
  return value.trim() !== '' && !/^\d+$/.test(value.trim());
}

/** Поля формы — в значения запроса: пустое уезжает `null`, то есть «очищено». */
export function specToFields(spec: DonorSpec): Pick<DonorFields,
    'steering' | 'transmissionType' | 'transmissionModel' | 'driveType'
    | 'color' | 'equipmentCode' | 'mileageKm'> {
  return {
    steering: orNull(spec.steering),
    transmissionType: orNull(spec.transmissionType),
    transmissionModel: orNull(spec.transmissionModel),
    driveType: orNull(spec.driveType),
    color: orNull(spec.color),
    equipmentCode: orNull(spec.equipmentCode),
    mileageKm: spec.mileage.trim() === '' ? null : Number(spec.mileage.trim()),
  };
}

function specOf(form: DonorFields): DonorSpec {
  return {
    steering: form.steering ?? '',
    transmissionType: form.transmissionType ?? '',
    transmissionModel: form.transmissionModel ?? '',
    driveType: form.driveType ?? '',
    color: form.color ?? '',
    equipmentCode: form.equipmentCode ?? '',
    mileage: form.mileageKm === null ? '' : String(form.mileageKm),
  };
}

function orNull(value: string): string | null {
  return value.trim() === '' ? null : value.trim();
}

/**
 * «Общая информация» машины (задача 0364): номер донора, статус, описание
 * для клиента, заметка, ссылка на видео и рестайлинг. Слова — с формы
 * «Создание донора» ориентира. Одни на заведение и правку, как `DonorSpec`.
 */
export interface DonorExtra {
  /** Строкой, как в поле; при заведении стоит предложенный. */
  number: string;
  /** Номер статуса строкой; пусто — «не задан». */
  statusId: string;
  clientDescription: string;
  note: string;
  videoUrl: string;
  restyling: string;
}

export const EMPTY_EXTRA: DonorExtra = {
  number: '',
  statusId: '',
  clientDescription: '',
  note: '',
  videoUrl: '',
  restyling: '',
};

/** Номер донора — целое больше нуля; иначе форма скажет до отправки. */
export function numberBad(value: string): boolean {
  return value.trim() !== '' && !/^0*[1-9]\d{0,17}$/.test(value.trim());
}

/**
 * Ссылка на видео — то же правило, что у сервера (`DonorEditService.videoUrl`):
 * что-то с точкой и без пробелов. Сервер всё равно проверит; здесь — чтобы
 * сказать до отправки, а не после.
 */
export function videoBad(value: string): boolean {
  return value.trim() !== '' && !/^(https?:\/\/)?[^\s/]+\.\S+$/i.test(value.trim());
}

/**
 * Поля «Общей информации» — в значения запроса, кроме номера: его форма
 * заведения шлёт, только если человек его изменил (предложенный номер
 * — подсмотр, и две открытые формы показали бы одно число).
 */
export function extraToFields(extra: DonorExtra): Pick<DonorFields,
    'statusId' | 'clientDescription' | 'note' | 'videoUrl' | 'restyling'> {
  return {
    statusId: extra.statusId === '' ? null : Number(extra.statusId),
    clientDescription: orNull(extra.clientDescription),
    note: orNull(extra.note),
    videoUrl: orNull(extra.videoUrl),
    restyling: orNull(extra.restyling),
  };
}

function extraOf(form: DonorFields): DonorExtra {
  return {
    number: form.number === null || form.number === undefined ? '' : String(form.number),
    statusId: form.statusId === null || form.statusId === undefined ? '' : String(form.statusId),
    clientDescription: form.clientDescription ?? '',
    note: form.note ?? '',
    videoUrl: form.videoUrl ?? '',
    restyling: form.restyling ?? '',
  };
}

/**
 * Номер, статус, описание и заметка — верх формы, как «Общая информация»
 * у ориентира. Рестайлинг и видео стоят ниже, среди параметров машины
 * (`DonorRestylingField`, `DonorVideoField`): там их ищет пришедший с Bazon.
 */
export function DonorInfoFields({ extra, onChange, vocabulary, suggested }: {
  extra: DonorExtra;
  onChange: (next: DonorExtra) => void;
  vocabulary: VocabularyState;
  /** Предложенный номер: подпись, что он подставлен, а не выбран. */
  suggested?: number | null;
}) {
  const set = (patch: Partial<DonorExtra>) => onChange({ ...extra, ...patch });
  return (
    <>
      <div className="row">
        <label>
          Номер донора
          <input inputMode="numeric" value={extra.number}
                 placeholder={suggested === null || suggested === undefined ? '' : String(suggested)}
                 onChange={(e) => set({ number: e.target.value })} />
        </label>
        <Choice label="Статус" value={extra.statusId}
                options={vocabulary} pick={(v) => v.statuses}
                onChange={(statusId) => set({ statusId })} />
      </div>
      {numberBad(extra.number) && (
        <p className="note note--error">Номер донора — целое число больше нуля</p>
      )}
      <label>
        Описание (для клиента)
        <textarea rows={3} value={extra.clientDescription}
                  onChange={(e) => set({ clientDescription: e.target.value })} />
      </label>
      <label>
        Заметка (для вас)
        <input value={extra.note} onChange={(e) => set({ note: e.target.value })} />
      </label>
    </>
  );
}

export function DonorRestylingField({ extra, onChange }: {
  extra: DonorExtra;
  onChange: (next: DonorExtra) => void;
}) {
  return (
    <label>
      Рестайлинг
      <input value={extra.restyling} placeholder="1 рест."
             onChange={(e) => onChange({ ...extra, restyling: e.target.value })} />
    </label>
  );
}

export function DonorVideoField({ extra, onChange }: {
  extra: DonorExtra;
  onChange: (next: DonorExtra) => void;
}) {
  return (
    <>
      <label>
        Ссылка на видео
        <input value={extra.videoUrl} placeholder="https://youtu.be/…" inputMode="url"
               autoCapitalize="none" autoCorrect="off"
               onChange={(e) => onChange({ ...extra, videoUrl: e.target.value })} />
      </label>
      {videoBad(extra.videoUrl) && (
        <p className="note note--error">
          Ссылка на видео не похожа на адрес — вставьте ссылку целиком
        </p>
      )}
    </>
  );
}

/** Есть ли в «Общей информации» то, с чем форму отправлять нельзя. */
export function extraBad(extra: DonorExtra): boolean {
  return numberBad(extra.number) || videoBad(extra.videoUrl);
}

export function DonorSpecFields({ spec, onChange, vocabulary }: {
  spec: DonorSpec;
  onChange: (next: DonorSpec) => void;
  vocabulary: VocabularyState;
}) {
  const set = (patch: Partial<DonorSpec>) => onChange({ ...spec, ...patch });
  return (
    <>
      {vocabulary === 'failed' && (
        // «Пусто» и «не смогли узнать» — разные вещи: пустой выбор руля
        // читался бы как «у машины руля нет».
        <p className="note note--error">
          Руль, КПП и привод не загрузились — обновите страницу.
        </p>
      )}
      <div className="row">
        <Choice label="Расположение руля" value={spec.steering}
                options={vocabulary} pick={(v) => v.steering}
                onChange={(steering) => set({ steering })} />
        <Choice label="Тип КПП" value={spec.transmissionType}
                options={vocabulary} pick={(v) => v.transmission}
                onChange={(transmissionType) => set({ transmissionType })} />
      </div>
      <div className="row">
        <label>
          Модель КПП
          <input value={spec.transmissionModel} placeholder="U340E"
                 autoCapitalize="characters" autoCorrect="off"
                 onChange={(e) => set({ transmissionModel: e.target.value.toUpperCase() })} />
        </label>
        <Choice label="Привод" value={spec.driveType}
                options={vocabulary} pick={(v) => v.drive}
                onChange={(driveType) => set({ driveType })} />
      </div>
      <div className="row">
        <label>
          Цвет
          <input value={spec.color} placeholder="Черный"
                 onChange={(e) => set({ color: e.target.value })} />
        </label>
        <label>
          Комплектация
          <input value={spec.equipmentCode} placeholder="500000"
                 onChange={(e) => set({ equipmentCode: e.target.value })} />
        </label>
        <label>
          Пробег, км
          <input inputMode="numeric" value={spec.mileage} placeholder="158000"
                 onChange={(e) => set({ mileage: e.target.value })} />
        </label>
      </div>
      {mileageBad(spec.mileage) && (
        <p className="note note--error">Пробег — целое число километров, без букв и знаков</p>
      )}
    </>
  );
}

function Choice({ label, value, options, pick, onChange }: {
  label: string;
  value: string;
  options: VocabularyState;
  pick: (vocabulary: DonorVocabulary) => DonorOption[];
  onChange: (code: string) => void;
}) {
  const list = typeof options === 'string' ? [] : pick(options);
  return (
    <label>
      {label}
      <select value={value} disabled={typeof options === 'string'}
              onChange={(e) => onChange(e.target.value)}>
        <option value="">
          {options === 'loading' ? 'Загружаем…' : '— не задано —'}
        </option>
        {list.map((option) => (
          <option key={option.code} value={option.code}>{option.title}</option>
        ))}
      </select>
    </label>
  );
}

/**
 * Карточка машины под её строкой (задача 0364): плитка «N запчастей —
 * Посмотреть», строки машины словами и «карандаш» — правка той же формой,
 * что заведение.
 *
 * <p>Марка, модель, поколение и поставка здесь не правятся — уезжают тем,
 * что лежало. Ошибаются при заведении годом, пробегом и комплектацией,
 * а марку выбирают подсказкой; правка марки потянула бы на эту форму
 * справочник машин целиком.
 */
export function DonorCard({ donorId, vocabulary, online, onParts, onSaved }: {
  donorId: number;
  vocabulary: VocabularyState;
  online: boolean;
  /** Открыть склад с отбором по этой машине. */
  onParts: ((donorCode: string) => void) | undefined;
  /** Машина сохранена: список машин перечитать. */
  onSaved: () => void;
}) {
  const [details, setDetails] = useState<DonorDetails | null>(null);
  const [failure, setFailure] = useState<string | null>(null);
  const [editing, setEditing] = useState(false);
  const [year, setYear] = useState('');
  const [bodyCode, setBodyCode] = useState('');
  const [engineCode, setEngineCode] = useState('');
  const [vin, setVin] = useState('');
  const [extra, setExtra] = useState<DonorExtra>(EMPTY_EXTRA);
  const [spec, setSpec] = useState<DonorSpec>(EMPTY_SPEC);
  const [saving, setSaving] = useState(false);
  const [message, setMessage] = useState<string | null>(null);
  const mounted = useMounted();

  useEffect(() => {
    void donorCard(donorId)
      .then((found) => { if (mounted.current) setDetails(found); })
      .catch((cause: unknown) => {
        if (mounted.current) setFailure(describe(cause, 'Машину прочитать не удалось'));
      });
  }, [donorId, mounted]);

  if (details === null) {
    return failure !== null
      ? <p className="note note--error">{failure}</p>
      : <p className="muted">Загружаем…</p>;
  }

  const { card, form } = details;
  const rows = donorRows(card);
  if (details.purchaseCost != null) {
    const afterStatus = rows.findIndex(([label]) => label === 'Статус');
    const beforeBrand = rows.findIndex(([label]) => label === 'Марка');
    rows.splice(afterStatus >= 0 ? afterStatus + 1 : beforeBrand >= 0 ? beforeBrand : rows.length,
      0, ['Стоимость', `${details.purchaseCost.toLocaleString('ru-RU')} ₽`]);
  }
  const yearBad = year.trim() !== '' && !/^\d{4}$/.test(year.trim());

  return (
    <div className="donor-view">
      <div className="donor-view__parts">
        <b>{card.partsCount}</b>
        <span> {plural(card.partsCount, 'запчасть', 'запчасти', 'запчастей')} </span>
        {onParts !== undefined && card.partsCount > 0 && (
          <button type="button" className="mark__link" onClick={() => onParts(card.code)}>
            Посмотреть
          </button>
        )}
      </div>

      {!editing ? (
        <>
          <button type="button" className="button--ghost" onClick={startEditing}>
            ✎ Изменить
          </button>
          {message !== null && <p className="note">{message}</p>}
          <dl className="card-view__fields">
            {rows.map(([label, value]) => (
              <div key={label}>
                <dt>{label}</dt>
                <dd>{value}</dd>
              </div>
            ))}
          </dl>
          {details.purchaseCost != null && <p className="note">Стоимость — сумма записей «Покупка»</p>}
        </>
      ) : (
        <>
          <DonorInfoFields extra={extra} onChange={setExtra} vocabulary={vocabulary} />
          <div className="row">
            <label>
              Год
              <input type="number" inputMode="numeric" value={year} placeholder="2012"
                     onChange={(e) => setYear(e.target.value)} />
            </label>
            <label>
              Кузов
              <input value={bodyCode} placeholder="ACV40" autoCapitalize="characters"
                     autoCorrect="off" onChange={(e) => setBodyCode(e.target.value.toUpperCase())} />
            </label>
            <label>
              Двигатель
              <input value={engineCode} placeholder="2AZ-FE" autoCapitalize="characters"
                     autoCorrect="off" onChange={(e) => setEngineCode(e.target.value.toUpperCase())} />
            </label>
          </div>
          {yearBad && <p className="note note--error">Год — четыре цифры</p>}
          <DonorRestylingField extra={extra} onChange={setExtra} />
          <DonorSpecFields spec={spec} onChange={setSpec} vocabulary={vocabulary} />
          <label>
            VIN
            <input value={vin} placeholder="17 символов" autoCapitalize="characters"
                   autoCorrect="off" onChange={(e) => setVin(e.target.value.toUpperCase())} />
          </label>
          <DonorVideoField extra={extra} onChange={setExtra} />
          {message !== null && <p className="note note--error">{message}</p>}
          {!online && <p className="note note--error">Нет связи — сохранить нельзя.</p>}
          <div className="filter-row">
            <button type="button"
                    disabled={saving || !online || yearBad || mileageBad(spec.mileage)
                              || extraBad(extra)}
                    onClick={() => void save(form)}>
              {saving ? 'Сохраняем…' : 'Сохранить'}
            </button>
            {/* Отмена ничего не отправляет: правка живёт в форме до «Сохранить». */}
            <button type="button" className="button--ghost" disabled={saving}
                    onClick={() => { setEditing(false); setMessage(null); }}>
              Отменить
            </button>
          </div>
        </>
      )}
    </div>
  );

  function startEditing(): void {
    setYear(form.year === null ? '' : String(form.year));
    setBodyCode(form.bodyCode ?? '');
    setEngineCode(form.engineCode ?? '');
    setVin(form.vin ?? '');
    setExtra(extraOf(form));
    setSpec(specOf(form));
    setMessage(null);
    setEditing(true);
  }

  async function save(was: DonorFields): Promise<void> {
    setSaving(true);
    setMessage(null);
    try {
      const saved = await updateDonor(donorId, {
        ...was,
        year: year.trim() === '' ? null : Number(year.trim()),
        bodyCode: orNull(bodyCode),
        engineCode: orNull(engineCode),
        vin: orNull(vin),
        ...specToFields(spec),
        ...extraToFields(extra),
        // Пустое — «не менять»: снять номер у машины нельзя, сервер его оставит.
        number: extra.number.trim() === '' ? null : Number(extra.number.trim()),
      });
      if (!mounted.current) return;
      setDetails(saved);
      setEditing(false);
      setMessage(donorSavedMessage(saved));
      onSaved();
    } catch (cause) {
      if (mounted.current) setMessage(describe(cause, 'Машину сохранить не удалось'));
    } finally {
      if (mounted.current) setSaving(false);
    }
  }
}

function describe(cause: unknown, fallback: string): string {
  if (cause instanceof ApiError) {
    return cause.status === 0 ? 'Нет связи с сервером' : cause.message;
  }
  return fallback;
}
