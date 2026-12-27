import { OemWord } from '../inventory/OemWord';
import { useEffect, useState } from 'react';
import { useMovesEnabled } from '../features/availability';
import { ApiError } from '../api/client';
import {
  DEAL_FUNNEL,
  dealBoard,
  listDeals,
  shiftNote,
  reservationTerm,
} from '../sales/sales';
import { partNumber } from '../inventory/partNumber';
import { moveTitle } from '../inventory/catalog';
import { dealProductStatusName, customerName, dealStageStatus, dealStatusName } from '../sales/dealStatus';
import type {
  DealBoard, DealBoardCard, DealBoardOption, DealFunnelKey, DealListRow, DealsPage,
} from '../sales/sales';
import { count, shown } from '../ui/plural';
import { shortDate } from '../ui/shortDate';
import { useMounted } from '../ui/useMounted';

/**
 * Раздел «Сделки»: два взгляда на одни и те же документы.
 *
 * <p><b>Как выглядело до него.</b> На экране «Продажа» была ровно одна дорога
 * к чужой сделке — «Найти сделку клиента», — и она спрашивала **только
 * клиента**. Продавец, вышедший на смену, не видел ни что отложено вчера,
 * ни что просрочено, ни сколько сделок висит на нём самом. «Я вчера у вас
 * откладывал, фамилия Петров» работало, только если фамилия записана так же,
 * как её сейчас произнесли — записывал-то другой продавец; а «мне звонили,
 * деталь номер 111 157» не работало вовсе: пути от товара к сделке
 * не существовало.
 *
 * <p>Экран только читает — в обоих видах. Выдача, оплата, отмена и возврат
 * остаются в карточке сделки на вкладке «Продажа»: нажатие открывает её там же
 * (`onOpenDeal`), тем же приёмом, что реестр возвратов и карточка клиента.
 *
 * <p>Себестоимости и наценки здесь нет: раздел открыт продавцу, а это отчёты
 * владельца.
 */
export function DealsScreen({ onOpenDeal }: { onOpenDeal: (dealId: number) => void }) {
  // «Списком» — то, чем раздел был до доски: переключатель вида ничего
  // не меняет в поведении прежнего экрана, он даёт второй взгляд на те же
  // сделки. Открывается раздел на нём же: доска отвечает на «что делать
  // сегодня», список — на «найди мне вот эту сделку», и второе продавец
  // делает чаще.
  const moves = useMovesEnabled();
  const [view, setView] = useState<'list' | 'board' | 'products'>('list');

  return (
    <section className="screen screen--wide">
      <div className="screen-head">
        <h2>Сделки</h2>
        <nav className="tabs">
          <button
            type="button"
            className={view === 'list' ? 'tab tab--active' : 'tab'}
            onClick={() => setView('list')}
          >
            Списком
          </button>
          <button
            type="button"
            className={view === 'board' ? 'tab tab--active' : 'tab'}
            onClick={() => setView('board')}
          >
            По статусам
          </button>
          {moves && <button type="button" className={view === 'products' ? 'tab tab--active' : 'tab'}
            onClick={() => setView('products')}>По товарам</button>}
        </nav>
      </div>

      {moves && view === 'board' && <p className="note">
        В «Готов к выдаче» попадают и оплаченные сделки. Если товар на другом складе,
        выдать его можно только после приёмки на складе выдачи.
      </p>}
      {view !== 'board'
        ? <DealsList key={String(moves && view === 'products')} products={moves && view === 'products'} onOpenDeal={onOpenDeal} />
        : <DealsBoard onOpenDeal={onOpenDeal} />}
    </section>
  );
}

/**
 * Доска сделок по состояниям (задача 0052): первый экран смены.
 *
 * <p><b>Что она отвечает и чего не отвечает список.</b> Продавец, вышедший
 * на смену, спрашивает не «покажи все сделки», а «что мне сегодня делать»:
 * сколько просрочено, сколько ждёт оплаты, что готово к выдаче. Воронка
 * списка на это не отвечает — чтобы узнать число выданных, надо переключиться
 * и потерять из виду отложенные, а стадий «ждёт оплаты» и «истёк срок»
 * у неё нет вовсе.
 *
 * <p><b>Колонки считает сервер, а не экран.</b> Счётчик над колонкой — это
 * все сделки, попавшие в неё, а не карточки, которые доехали: разложи доску
 * на клиенте по загруженной странице, и «Истек срок 58» превратилось бы
 * в «50» ровно там, где число и важно. Слова колонок приезжают оттуда же,
 * где `CASE` по ним раскладывает, — иначе два списка названий разошлись бы
 * молча.
 *
 * <p>Экран только читает: продлить резерв, принять оплату и выдать
 * по-прежнему можно в карточке сделки, куда уводит нажатие на карточку.
 */
function DealsBoard({ onOpenDeal }: { onOpenDeal: (dealId: number) => void }) {
  const mounted = useMounted();
  // Умолчание у всех трёх — «Все»: доска открывается на всём, что висит
  // на компании, а сужают её уже руками.
  const [warehouse, setWarehouse] = useState<number | null>(null);
  const [source, setSource] = useState<number | null>(null);
  const [manager, setManager] = useState<number | null>(null);
  const [board, setBoard] = useState<DealBoard | null>(null);
  // Значения отборов живут отдельно от колонок и переживают перезапрос.
  // Обнулись они вместе с доской — выбранный склад пропал бы из своего же
  // списка, пока идёт ответ: отбор поставлен, а снять его нечем, и это
  // ровно то запирание, из-за которого отбор и не прячут.
  const [choices, setChoices] = useState<Choices | null>(null);
  const [error, setError] = useState<string | null>(null);

  useEffect(() => {
    let ignore = false;
    setBoard(null);
    setError(null);
    dealBoard(warehouse, source, manager)
      .then((found) => {
        if (!ignore && mounted.current) {
          setBoard(found);
          setChoices({
            warehouses: found.warehouses,
            sources: found.sources,
            managers: found.managers,
          });
        }
      })
      .catch((cause) => {
        if (!ignore && mounted.current) {
          setError(cause instanceof ApiError ? cause.message : 'Доска не загрузилась');
        }
      });
    return () => { ignore = true; };
  }, [warehouse, source, manager, mounted]);

  return (
    <>
      {/* Отбор рисуется и на пустой доске: спрятанный вместе с колонками,
          он запирает продавца — сужено, ничего не видно, а снять нечем. */}
      <div className="filter-row">
        <Picker
          label="Склад выдачи"
          value={warehouse}
          options={choices?.warehouses ?? []}
          onPick={setWarehouse}
        />
        <Picker
          label="Источник"
          value={source}
          options={choices?.sources ?? []}
          onPick={setSource}
        />
        <Picker
          label="Ответственный"
          value={manager}
          options={choices?.managers ?? []}
          onPick={setManager}
        />
      </div>

      {/* Три состояния различимы: грузим, пусто, не смогли узнать. */}
      {error !== null && <p className="note note--error">{error}</p>}
      {board === null && error === null && <p className="note">Загружаем…</p>}
      {board !== null && (
        <div className="deal-board">
          {board.columns.map((column) => (
            <section className="deal-board__column" key={column.key}>
              <h3 className="deal-board__head">
                {column.title}
                {' '}
                <span className="deal-board__count">{count(column.count)}</span>
              </h3>
              <div className="deal-board__cards">
                {column.cards.map((card) => (
                  <BoardCard key={card.id} card={card} onOpenDeal={onOpenDeal} />
                ))}
              </div>
              {/* Колонка обрезана сотней карточек, и молчать об этом нельзя:
                  счётчик над ней говорит про все, а видно не все. */}
              {column.cards.length < column.count && (
                <p className="muted">
                  Показаны первые{' '}
                  {shown(column.cards.length, column.count, 'сделка', 'сделки', 'сделок')}
                </p>
              )}
            </section>
          ))}
        </div>
      )}
    </>
  );
}

/** Значения трёх отборов: то, что встретилось в незакрытых сделках. */
type Choices = Pick<DealBoard, 'warehouses' | 'sources' | 'managers'>;

/** Отбор доски: «Все» плюс то, что встретилось в незакрытых сделках. */
function Picker({
  label,
  value,
  options,
  onPick,
}: {
  label: string;
  value: number | null;
  options: DealBoardOption[];
  onPick: (id: number | null) => void;
}) {
  return (
    <label className="field">
      {label}
      <select
        value={value === null ? '' : String(value)}
        onChange={(e) => onPick(e.target.value === '' ? null : Number(e.target.value))}
      >
        <option value="">Все</option>
        {options.map((option) => (
          <option key={option.id} value={String(option.id)}>{option.name}</option>
        ))}
      </select>
    </label>
  );
}

/**
 * Карточка колонки.
 *
 * <p>Внесённое показывается только у частично оплаченной: у неоплаченной это
 * ноль, у полностью оплаченной — та же сумма, что строкой выше, и в обоих
 * случаях второе число рядом с первым читается дольше, чем несёт смысла.
 * Считается оно по самим деньгам, а не по колонке, — иначе экран повторял бы
 * решение сервера своими словами.
 */
function BoardCard({
  card,
  onOpenDeal,
}: {
  card: DealBoardCard;
  onOpenDeal: (dealId: number) => void;
}) {
  const paid = Number(card.paidAmount);
  const partly = paid > 0 && paid < Number(card.totalAmount);
  // Поправка на стадию — одной функцией на все три поверхности, где сделку
  // подписывают словом: доска, заголовок её карточки и список сделок клиента.
  // Копия этого соответствия разошлась бы с оригиналом молча.
  const state = dealStageStatus(card.stage, card.status);
  const term = reservationTerm({
    status: state, reservedUntil: card.reservedUntil, preorder: card.preorder, preorderOnly: card.preorderOnly,
  });
  return (
    <button type="button" className="deal-card" onClick={() => onOpenDeal(card.id)}>
      <span className="deal-card__line">
        <strong>{card.number === null ? '—' : `№${card.number}`}</strong>
        <span>{money(card.totalAmount)}</span>
      </span>
      <span className="deal-card__line muted">
        <span>{shortDate(card.createdAt)}</span>
        {partly && <span className="deal-card__paid">{money(card.paidAmount)}</span>}
      </span>
      {/* Состояние и срок — теми же словами и той же функцией, что в списке
          и в карточке сделки: копия правила «просроченный не показывает
          вчерашнее число» разошлась бы с оригиналом на первой правке.
          Слово при этом берётся от стадии: у готовой к выдаче сделки
          документ всё ещё «Отложена», и сроку резерва на ней взяться
          неоткуда. */}
      <span className="deal-card__state">{dealStatusName(state)}</span>
      {term !== null && (
        <span className={term.expired ? 'deal-card__state note--error' : 'deal-card__state muted'}>
          {term.expired ? 'срок истёк' : `до ${term.day}`}
        </span>
      )}
      {/* Предзаказ: деталь ещё в пути, и «срок истёк» к такой сделке не
          применимо. Сдвиг даты прихода виден отсюда же — звонить клиенту
          продавец начинает с доски, а не из ленты истории. */}
      {card.preorder && <span className="deal-card__state muted">ожидается поставка</span>}
      {shiftNote(card) !== null && (
        <span className="deal-card__state note--error">{shiftNote(card)}</span>
      )}
      {/* У заказа с площадки покупателя нет вовсе, и строки о нём тоже. */}
      {card.customerName !== null && (
        <span className="deal-card__customer">{card.customerName}</span>
      )}
    </button>
  );
}

/**
 * Список сделок: воронка по состоянию, поиск, отбор «мои».
 *
 * <p>Вместо курсора — растущий предел, как у реестра возвратов: список читают
 * с конца и вглубь не листают.
 */
function DealsList({ onOpenDeal, products }: { products: boolean; onOpenDeal: (dealId: number) => void }) {
  const mounted = useMounted();
  const moves = useMovesEnabled();
  // Отложенные первыми: это то, что требует действия.
  const [funnel, setFunnel] = useState<DealFunnelKey>('RESERVED');
  const [mine, setMine] = useState(false);
  // Набранное отдельно от отправленного: список перезапрашивается по «Найти»,
  // а не на каждую букву — за ним ходят на сервер, а не отбирают загруженное.
  const [draft, setDraft] = useState('');
  const [query, setQuery] = useState('');
  const [size, setSize] = useState(PAGE);
  const [page, setPage] = useState<DealsPage | null>(null);
  const [error, setError] = useState<string | null>(null);

  useEffect(() => {
    let ignore = false;
    setPage(null);
    setError(null);
    listDeals(funnel, query, mine, size, products)
      .then((found) => {
        if (!ignore && mounted.current) {
          setPage(found);
        }
      })
      .catch((cause) => {
        if (!ignore && mounted.current) {
          setError(cause instanceof ApiError ? cause.message : 'Список не загрузился');
        }
      });
    return () => { ignore = true; };
  }, [funnel, query, mine, size, mounted, products]);

  const byId = new Map(page?.items.map(r => [r.id, r]));
  const searching = query.trim() !== '';

  return (
    <>
      <form
        className="filter-row filter-row--search"
        onSubmit={(e) => {
          e.preventDefault();
          setSize(PAGE);
          setQuery(draft);
        }}
      >
        <label className="field">
          Поиск
          <input
            value={draft}
            placeholder="Номер сделки, клиент, номер товара или код детали"
            onChange={(e) => setDraft(e.target.value)}
          />
        </label>
        {/* «Мои» и «все» — переключатель, а не отдельная воронка: продавец
            чаще ищет своё, но чужое ему тоже нужно — возвращают не тому,
            кто продавал. */}
        <label className="field">
          Чьи
          <select
            value={mine ? 'mine' : 'all'}
            onChange={(e) => {
              setSize(PAGE);
              setMine(e.target.value === 'mine');
            }}
          >
            <option value="all">Все продавцы</option>
            <option value="mine">Мои</option>
          </select>
        </label>
        <button type="submit">Найти</button>
      </form>

      <div className="funnel-layout">
        <nav className="funnel">
          {DEAL_FUNNEL.map((f) => (
            <button
              key={f.key}
              type="button"
              className={funnel === f.key ? 'funnel__item funnel__item--active' : 'funnel__item'}
              onClick={() => {
                setSize(PAGE);
                setFunnel(f.key);
              }}
            >
              {f.label}
            </button>
          ))}
        </nav>

        <div className="funnel-body">
          {/* Три состояния различимы: грузим, пусто, не смогли узнать.
              «Загружаем…» показывается, пока грузим, а не пока пусто. */}
          {error !== null && <p className="note note--error">{error}</p>}
          {page === null && error === null && <p className="note">Загружаем…</p>}
          {page !== null && (
            page.items.length === 0 ? (
              <p className="note">
                {searching ? 'Ничего не найдено' : 'Сделок в этом состоянии нет'}
              </p>
            ) : products ? (
              <div className="table-scroll">
                {!page.products?.length ? <p>Нет товаров в показанных сделках</p> :
                  <table className="report">
                    <thead><tr><th>Номер сделки</th><th>Номер товара</th><th>Наименование</th>
                      <th>Склад выдачи</th><th>Статус товара</th><th>Статус сделки</th></tr></thead>
                    <tbody>{page.products.map((item, index) => {
                      const deal = byId.get(item.dealId);
                      return deal && <tr key={index}>
                        <td><button type="button" className="button--ghost" onClick={() => onOpenDeal(deal.id)}>
                          №{deal.number}</button></td>
                        <td>{partNumber(item.number)}</td>
                        <td>{moveTitle(item.title, item.condition)}<OemWord number={item.primaryOem} /></td>
                        <td>{deal.pickupName ?? '—'}</td>
                        <td>{dealProductStatusName(item.status)}</td>
                        <td>{dealStatusName(deal.status)}</td>
                      </tr>;
                    })}</tbody>
                  </table>}
                <p>{shown(page.items.length, page.total, 'сделка', 'сделки', 'сделок')}</p>
              </div>
            ) : (
              /* Шесть колонок в телефон не помещаются, а без этой обёртки
                 вбок уезжает вся страница вместе с рельсом — записанная
                 ловушка проекта. Прокручивается таблица внутри своих границ. */
              <div className="table-scroll">
                <table className="report">
                  <thead>
                    <tr>
                      <th>Номер/дата</th>
                      <th>Клиент</th>
                      {moves && <th>Склад выдачи</th>}
                      <th className="num">Сумма</th>
                      <th className="num">Оплачено</th>
                      <th>Состояние</th>
                      <th>Ответственный</th>
                    </tr>
                  </thead>
                  <tbody>
                    {page.items.map((row) => (
                      <Row key={row.id} row={row} onOpenDeal={onOpenDeal} />
                    ))}
                  </tbody>
                  <tfoot>
                    {/* Счёт по отбору целиком, а не по показанному: список
                        обрезан пределом, и счётчик, считающий строки экрана,
                        врал бы ровно на то, чего не видно. */}
                    <tr>
                      <td colSpan={moves ? 7 : 6}>
                        Сделок: {count(page.total)}
                      </td>
                    </tr>
                    {page.items.length < page.total && (
                      <tr>
                        <td colSpan={moves ? 7 : 6} className="muted">
                          Показаны первые{' '}
                          {shown(page.items.length, page.total, 'сделка', 'сделки', 'сделок')}
                        </td>
                      </tr>
                    )}
                  </tfoot>
                </table>
              </div>
            )
          )}

          {page !== null && page.items.length < page.total && (
            <button type="button" className="button--ghost" onClick={() => setSize(size + PAGE)}>
              Показать ещё
            </button>
          )}
        </div>
      </div>
    </>
  );
}

const PAGE = 50;

function Row({
  row,
  onOpenDeal,
}: {
  row: DealListRow;
  onOpenDeal: (dealId: number) => void;
}) {
  // Срок резерва в той же клетке, что и состояние: «отложена» без числа
  // не говорит ничего — освободится деталь завтра или через неделю, из списка
  // не понять. Просроченный красным и словами, а не вчерашним числом:
  // у живого клиента просрочена больше половины отложенных сделок, и это
  // очередь на обзвон, а не срок.
  const moves = useMovesEnabled();
  const term = reservationTerm(row);
  return (
    <tr className="row--clickable" onClick={() => onOpenDeal(row.id)}>
      <td>
        <strong>{row.number === null ? '—' : `№${row.number}`}</strong>
        <div className="muted">{shortDate(row.createdAt)}</div>
        {/* Чем найдена (задача 0099): цифровой запрос идёт и по номеру
            сделки, и по номеру позиции, а продавец часто сам не знает,
            какое число ему назвали. Пометка у строки в клетке номера,
            а не новая колонка: реестр и так плотный, на телефоне она
            падает под номер. */}
        {row.foundBy.map((reason) => (
          <div key={reason} className="muted deal-found-by">
            {FOUND_BY_NAMES[reason] ?? ''}
          </div>
        ))}
      </td>
      {/* Покупатель, которого продавец не проставил, зовётся «Частным лицом» —
          одним словом на всю систему (решение владельца от 12 сентября 2026,
          задача 0062). Своё «Без клиента» здесь читалось как потерянные
          данные, хотя это обычная розничная продажа. */}
      <td>{customerName(row.customerName)}</td>
      {moves && <td>{row.pickupName ?? '—'}</td>}
      <td className="num">{money(row.totalAmount)}</td>
      <td className="num">{money(row.paidAmount)}</td>
      <td>
        {dealStatusName(row.status)}
        {term !== null && (
          <div className={term.expired ? 'note--error' : 'muted'}>
            {term.expired ? 'срок истёк' : `до ${term.day}`}
          </div>
        )}
        {row.preorder && <div className="muted">ожидается поставка</div>}
        {shiftNote(row) !== null && <div className="note--error">{shiftNote(row)}</div>}
      </td>
      <td>{row.managerName ?? ''}</td>
    </tr>
  );
}

/** Слова подписей «чем найдена»; сервер отдаёт коды (задача 0099). */
const FOUND_BY_NAMES: Record<string, string> = {
  DEAL_NUMBER: 'по номеру сделки',
  PART_NUMBER: 'по номеру позиции',
};

/** Рубли: строка сделки на экране продавца показывает ту же сумму. */
function money(value: string): string {
  return `${Number(value).toLocaleString('ru-RU')} ₽`;
}
