package ru.partsflow.sales;

import jakarta.persistence.CascadeType;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.OneToMany;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import org.hibernate.annotations.Generated;
import org.hibernate.generator.EventType;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * Сделка.
 *
 * <p>Живёт внутри клиента: у постоянного покупателя их десятки, и смотрят на них
 * всегда в его контексте.
 *
 * <p><b>Резерв не снимается сам.</b> По истечении срока сделка остаётся
 * {@code RESERVED} и попадает в отдельный список «истёк срок», где менеджер
 * решает: продлить, отменить или дожать. Автоснятие выглядит аккуратнее, но
 * превращает очередь на обзвон в невидимую потерю — на реальной разборке
 * в этом списке висело 62 сделки, и это работа, а не мусор.
 */
@Entity
@Table(name = "deal")
public class Deal {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /**
     * Номер для человека; генерируется последовательностью в БД.
     *
     * <p>{@code @Generated} заставляет Hibernate вычитать значение после
     * вставки. Без него номер остаётся null в уже сохранённой сделке и
     * попадает в историю документа как «перенесено в сделку null».
     */
    @Generated(event = EventType.INSERT)
    @Column(insertable = false, updatable = false)
    private Long number;

    /**
     * Версия документа: двое продавцов не правят одну сделку одновременно.
     *
     * <p>Проверка статуса от этого не спасает — она читает то, что загружено
     * в начале транзакции, и обе операции проходят её одинаково. Часть гонок
     * отбивает склад, но только там, где обе операции его трогают: «выдать»
     * и «перенести позиции» проходили обе, потому что перенос резерв
     * не снимает — деталь уезжала к клиенту и одновременно числилась
     * обещанной в новом документе.
     *
     * <p>Блокировка оптимистичная, а не «документ занят Ивановым», как
     * у Bazon. У нас экран сделки — это кнопки, а не форма, которую держат
     * открытой: окно гонки измеряется миллисекундами, и проигравшему честнее
     * ответить «сделку только что изменили, откройте заново», чем занимать
     * документ. Пессимистичная блокировка вдобавок требует срока жизни —
     * без него продавец, отошедший от прилавка, держит сделку навсегда.
     */
    @Version
    private long version;

    @Column(name = "customer_id")
    private Long customerId;

    @Column(name = "branch_id")
    private Long branchId;

    /**
     * Менеджер заполняется всегда: учёт продаж по людям для расчёта зарплат
     * невозможно достоверно восстановить задним числом.
     */
    @Column(name = "manager_id")
    private Long managerId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private DealStatus status = DealStatus.DRAFT;

    @Column(name = "deal_source_id")
    private Long dealSourceId;

    /** Склад, с которого выдают. Позиции могут лежать на разных. */
    @Column(name = "warehouse_id")
    private Long warehouseId;

    @Column(name = "reserved_until")
    private Instant reservedUntil;

    /**
     * Дата прихода, названная клиенту до сдвига ожидаемой даты (задача 0170).
     * Пара с {@link #preorderShiftTo}: заполняется и гасится вместе. Не
     * журнал — журнал в истории документа; это пометка «продавец ещё не
     * сказал клиенту», и после того как он её увидел или деталь пришла,
     * её нет.
     */
    @Column(name = "preorder_shift_from")
    private java.time.LocalDate preorderShiftFrom;

    @Column(name = "preorder_shift_to")
    private java.time.LocalDate preorderShiftTo;

    @Column(name = "total_amount", nullable = false)
    private BigDecimal totalAmount = BigDecimal.ZERO;

    @Column(name = "discount_amount", nullable = false)
    private BigDecimal discountAmount = BigDecimal.ZERO;

    @Column(name = "paid_amount", nullable = false)
    private BigDecimal paidAmount = BigDecimal.ZERO;

    private String note;

    @Column(name = "delivery_note")
    private String deliveryNote;

    /**
     * Площадка, с которой пришёл заказ: {@code DROM}, {@code AVITO} или пусто
     * у обычной продажи.
     *
     * <p>Машинный код, а не ссылка на {@code deal_source}: справочник источников
     * редактирует клиент, и ключ идемпотентности, зависящий от переименованной
     * им строки, перестаёт быть ключом. {@code deal_source} остаётся тем,
     * по чему владелец считает, какой канал приносит деньги.
     */
    @Column(name = "marketplace")
    private String marketplace;

    /** Номер заказа у площадки — тот, который называет покупатель. */
    @Column(name = "external_order_no")
    private String externalOrderNo;

    /**
     * До какого момента площадка ждёт ответа продавца.
     *
     * <p>У Дрома по защищённой сделке это трое рабочих суток: не ответили —
     * деньги вернулись покупателю, а заказ пропал. Поэтому срок хранится
     * отдельно от срока резерва: резерв продлевают по договорённости
     * с покупателем, а этот назначает площадка, и продлить его нельзя.
     */
    @Column(name = "reply_deadline")
    private Instant replyDeadline;

    /** Момент, когда продавец подтвердил заказ площадке. */
    @Column(name = "order_accepted_at")
    private Instant orderAcceptedAt;

    /**
     * Секрет ссылки, которую продавец отправляет клиенту.
     *
     * <p>У клиента нет учётной записи и не будет: он видит свою сделку
     * по ссылке, а сама ссылка — единственное, что открывает доступ.
     * Поэтому она живёт днями, а не вечно, и показывает только то, что клиент
     * и так знает про свою покупку.
     */
    @Column(name = "share_token")
    private String shareToken;

    @Column(name = "share_expires")
    private Instant shareExpires;

    @Column(name = "created_by")
    private Long createdBy;

    /**
     * Момент создания ставит база, и Hibernate обязан его вычитать — как
     * и номер документа. Без этого только что созданная сделка возвращается
     * наружу с {@code createdAt: null}, а тип на клиенте объявляет строку:
     * первый же экран, который решит показать дату, нарисует «01.01.1970».
     */
    @Generated(event = EventType.INSERT)
    @Column(name = "created_at", insertable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "issued_at")
    private Instant issuedAt;

    @Column(name = "closed_at")
    private Instant closedAt;

    /**
     * Услуги сделки: доставка, упаковка.
     *
     * <p>Отдельно от позиций намеренно — см. {@link DealService}. В сумму
     * документа входят наравне с товаром: у заказа с площадки перевод приходит
     * вместе с доставкой, и сойтись он должен с суммой сделки.
     */
    @OneToMany(cascade = CascadeType.ALL, orphanRemoval = true)
    @JoinColumn(name = "deal_id", nullable = false)
    private List<DealService> services = new ArrayList<>();

    /**
     * {@code nullable = false} обязателен: без него Hibernate вставляет позицию
     * с пустым {@code deal_id} и лишь потом проставляет ссылку отдельным UPDATE,
     * а колонка объявлена NOT NULL — вставка падает.
     */
    @OneToMany(cascade = CascadeType.ALL, orphanRemoval = true)
    @JoinColumn(name = "deal_id", nullable = false)
    private List<DealItem> items = new ArrayList<>();

    protected Deal() {
    }

    public Deal(Long customerId, Long managerId) {
        this.customerId = customerId;
        this.managerId = managerId;
    }

    // ---------- поведение ----------

    /**
     * Добавляет услугу: доставку, упаковку.
     *
     * <p>Склад это не двигает и двигать не может — у услуги нет детали.
     * В сумму документа она входит наравне с товаром.
     */
    public DealService addService(Long serviceId, BigDecimal quantity, BigDecimal price) {
        requireOpen("добавить услугу");

        DealService service = new DealService(serviceId, quantity, price);
        services.add(service);
        recalculate();
        return service;
    }

    /**
     * Отмечает все позиции черновыми: склад под них ничего не отложил.
     *
     * <p>Так остаётся заказ с площадки, который нечем закрыть.
     */
    void markUnreserved() {
        items.forEach(DealItem::markUnreserved);
    }

    public DealItem addItem(Long partId, BigDecimal quantity, BigDecimal price, Long warehouseId) {
        requireOpen("добавить позицию");

        DealItem item = new DealItem(partId, quantity, price, warehouseId);
        items.add(item);
        recalculate();
        return item;
    }

    /**
     * Переносит позиции в другую сделку.
     *
     * <p>Операция из живой практики: клиент забирает половину сегодня, половину
     * на неделе, и вторая половина уезжает в отдельную сделку, чтобы первую
     * можно было закрыть. Перекладывать руками через удаление и добавление
     * нельзя — потеряется, что позиция уже была зарезервирована.
     */
    public List<DealItem> transferTo(Deal target, List<Long> itemIds) {
        requireOpen("перенести позиции");
        target.requireOpen("принять позиции");
        if (target == this) {
            throw new IllegalArgumentException("Перенос в ту же сделку бессмыслен");
        }

        // Сравнение через getId() != null обязательно: у ещё не сохранённых
        // позиций идентификатора нет, и List.of(...).contains(null) падает
        // с NullPointerException вместо внятной ошибки.
        List<DealItem> moved = items.stream()
                .filter(i -> i.getId() != null && itemIds.contains(i.getId()))
                .toList();

        if (moved.size() != itemIds.size()) {
            throw new IllegalArgumentException(
                    "Не все позиции найдены в сделке %s: запрошено %d, найдено %d. "
                            .formatted(number, itemIds.size(), moved.size())
                            + "Если сделка только что создана — сохраните её перед переносом");
        }

        items.removeAll(moved);
        target.items.addAll(moved);
        recalculate();
        target.recalculate();
        return moved;
    }

    /** Ставит резерв до указанного момента. Продление — этот же метод. */
    public void reserve(Instant until) {
        requireOpen("зарезервировать");
        if (items.isEmpty()) {
            throw new IllegalStateException("Нечего резервировать: в сделке нет позиций");
        }
        if (until == null || !until.isAfter(Instant.now())) {
            throw new IllegalArgumentException("Срок резерва должен быть в будущем");
        }
        this.status = DealStatus.RESERVED;
        this.reservedUntil = until;
    }

    /**
     * Продлевает срок резерва: клиент позвонил и попросил подержать ещё.
     *
     * <p>Не {@link #reserve}: тот поднимает статус до {@code RESERVED}
     * и годится для черновика, а продление — это разговор про уже отложенный
     * товар. Выданная и отменённая срока не имеют вовсе, и продлевать у них
     * нечего: отказ говорит это словами, а не молча пишет дату в закрытый
     * документ.
     *
     * <p>Просроченный резерв продлевается — ради этого продление и нужно:
     * половина отложенных сделок у живого клиента просрочена, и звонок
     * «подержите ещё до пятницы» приходит как раз по ним.
     */
    /** Сдвигает срок резерва вместе с ожидаемой датой: без проверки на будущее. */
    void moveReservationTo(Instant until) {
        this.reservedUntil = until;
    }

    public void extendReservation(Instant until) {
        if (status != DealStatus.RESERVED) {
            throw new IllegalStateException(
                    "Срок резерва продлевают у отложенной сделки, а эта в состоянии " + status);
        }
        if (until == null || !until.isAfter(Instant.now())) {
            throw new IllegalArgumentException("Срок резерва должен быть в будущем");
        }
        this.reservedUntil = until;
    }

    /**
     * Меняет контрагента: розничная продажа оказалась не розничной.
     *
     * <p>Порядок на разборке — сначала товар, потом клиент: сделка
     * открывается на «Частном лице», а имя покупателя выясняется по ходу
     * разговора. Поэтому смена контрагента — обычный шаг, а не исправление
     * ошибки, и она отдельным путём, а не сеттером: у поля два условия,
     * и оба про деньги.
     *
     * <p><b>Закрытый документ не трогаем.</b> У отменённой и возвращённой
     * сделки контрагент — часть того, что уже случилось; переписав его,
     * мы сказали бы, что товар возвращал не тот, кто возвращал.
     *
     * <p><b>И не трогаем, если по сделке двигались деньги.</b> Платёж
     * записан на прежнего клиента, зачёт списан с его счёта, переплата
     * легла туда же — сменив контрагента, мы оставили бы деньги одного
     * человека в документе другого, и касса перестала бы сходиться
     * с лицевыми счетами. Выданная и неоплаченная сделка при этом
     * переписывается: долг обязан числиться за тем, кто увёз товар.
     */
    public void changeCustomer(Long customerId) {
        if (customerId == null) {
            throw new IllegalArgumentException("Не указан клиент");
        }
        if (status.isClosed()) {
            throw new IllegalStateException(
                    "Сделка закрыта (%s): менять контрагента у закрытого документа нельзя"
                            .formatted(status));
        }
        if (paidAmount.signum() != 0) {
            throw new IllegalStateException(
                    "По сделке уже проходили деньги — смена контрагента оставила бы платежи "
                            + "за прежним клиентом. Оформите возврат или заведите новую сделку");
        }
        this.customerId = customerId;
    }

    /**
     * Принимает резерв исходной сделки при переносе.
     *
     * <p>Не {@link #reserve}: тот требует срок в будущем, а переносят
     * и просроченное — тогда просроченной честно остаётся и новая сделка,
     * и она попадёт в список для продавца. Черновиком новый документ быть
     * не может: товар при переносе не освобождается, он обещан клиенту,
     * а черновик не обещает ничего — и выдать его продавцу будет нечем.
     */
    public void inheritReservation(Instant until) {
        requireOpen("принять резерв");
        this.status = DealStatus.RESERVED;
        this.reservedUntil = until;
    }

    /**
     * Отмечает заказ площадки принятым.
     *
     * <p>Это не статус сделки: для склада ничего не меняется — товар уже
     * зарезервирован с момента, когда заказ приехал. Отметка нужна очереди
     * «ждут ответа»: пока её нет, заказ висит у продавца, а после срока
     * площадка вернёт деньги покупателю.
     */
    public void acceptOrder() {
        if (externalOrderNo == null) {
            throw new IllegalStateException("Это не заказ с площадки: принимать нечего");
        }
        if (orderAcceptedAt != null) {
            // Повторное подтверждение — не ошибка: продавец мог нажать дважды,
            // а очередь не отличает «принял только что» от «принял вчера».
            return;
        }
        this.orderAcceptedAt = Instant.now();
    }

    /** Заказ площадки, по которому продавец ещё не ответил. */
    public boolean isAwaitingReply() {
        return externalOrderNo != null && orderAcceptedAt == null && status.holdsStock();
    }

    public void markReady() {
        requireOpen("пометить готовой к выдаче");
        this.status = DealStatus.READY;
    }

    /**
     * Выдача клиенту. Именно здесь товар уходит со склада.
     *
     * <p>Долг выдачу не блокирует: на разборке отдают и в долг, и по частичной
     * оплате, и запрет здесь означал бы, что систему обходят мимо кассы.
     */
    public void issue(Instant when) {
        requireOpen("выдать");
        if (items.isEmpty()) {
            throw new IllegalStateException("Нечего выдавать: в сделке нет позиций");
        }
        // Предзаказ выдать нельзя: деталь ещё не пришла, и «выдача» списала бы
        // со склада то, чего на нём нет. Откладывается он до приёмки поставки.
        requireNoPreorder();
        items.forEach(DealItem::issue);
        this.status = DealStatus.ISSUED;
        this.issuedAt = when;
        this.closedAt = when;
    }

    /**
     * Отмечает позиции возвращёнными.
     *
     * <p>Сделка становится {@code RETURNED} только когда у клиента не осталось
     * ни одной выданной позиции. Частичный возврат — обычное дело: взяли четыре
     * детали, одна не подошла, — и такая сделка остаётся выданной.
     */
    public List<DealItem> registerReturn(List<Long> itemIds, Instant when) {
        if (status != DealStatus.ISSUED) {
            throw new IllegalStateException(
                    "Возврат оформляют по выданной сделке, а эта в состоянии " + status);
        }

        List<DealItem> returned = items.stream()
                .filter(i -> i.getId() != null && itemIds.contains(i.getId()))
                .toList();

        if (returned.size() != itemIds.size()) {
            throw new IllegalArgumentException(
                    "Не все позиции найдены в сделке %s: запрошено %d, найдено %d"
                            .formatted(number, itemIds.size(), returned.size()));
        }

        returned.forEach(DealItem::markReturned);

        if (items.stream().noneMatch(i -> i.getStatus() == DealItemStatus.ISSUED)) {
            this.status = DealStatus.RETURNED;
            this.closedAt = when;
        }
        return returned;
    }

    public void cancel(Instant when) {
        if (status == DealStatus.ISSUED) {
            throw new IllegalStateException(
                    "Выданную сделку не отменяют, а оформляют возвратом: иначе товар "
                            + "вернётся на склад без документа и без возврата денег");
        }
        // Закрытую отменять нечем, и молчаливое согласие тут хуже отказа:
        // повторное нажатие отвечало успехом и писало в историю документа
        // вторую отмену — то есть история говорила о действии, которого
        // не было. Разбирают её через недели, когда вспомнить некому.
        if (!status.holdsStock()) {
            throw new IllegalStateException(
                    "Сделка уже закрыта (%s), отменять нечего".formatted(status));
        }
        items.forEach(DealItem::cancel);
        this.status = DealStatus.CANCELLED;
        this.closedAt = when;
    }

    /**
     * Выдавать нельзя, пока в сделке есть предзаказ. Зовётся и из
     * {@link #issue}, и раньше — из сервиса, до того как тот спишет первую
     * позицию: отказ посреди выдачи откатил бы её, но писать движения ради
     * отката незачем.
     */
    void requireNoPreorder() {
        if (hasPreorder()) {
            throw new IllegalStateException(
                    "В сделке есть предзаказ: деталь по ожидаемой поставке ещё не пришла, "
                            + "выдавать нечего. Дождитесь приёмки поставки или отмените сделку");
        }
    }

    /** В сделке есть позиция, отложенная из ожидаемой поставки (ещё не принятая). */
    public boolean hasPreorder() {
        return items.stream().anyMatch(i -> i.getStatus() == DealItemStatus.PREORDER);
    }

    /** Предзаказ есть, и обычной отложенной позиции рядом нет: срок резерва такой сделки не «истекает». */
    public boolean hasOnlyPreorder() {
        return hasPreorder()
                && items.stream().noneMatch(i -> i.getStatus() == DealItemStatus.RESERVED
                        || i.getStatus() == DealItemStatus.IN_TRANSIT);
    }

    /**
     * Запоминает, что ожидаемая дата сдвинулась. Если пометку ещё не видели,
     * «было» остаётся первой названной клиентом датой: двух сдвигов подряд
     * клиент не помнит, он помнит первое обещание. Вернулась на прежнюю —
     * сдвига больше нет.
     */
    void markShifted(java.time.LocalDate from, java.time.LocalDate to) {
        java.time.LocalDate named = preorderShiftFrom != null ? preorderShiftFrom : from;
        if (named.equals(to)) {
            clearShift();
            return;
        }
        this.preorderShiftFrom = named;
        this.preorderShiftTo = to;
    }

    void clearShift() {
        this.preorderShiftFrom = null;
        this.preorderShiftTo = null;
    }

    public java.time.LocalDate getPreorderShiftFrom() {
        return preorderShiftFrom;
    }

    public java.time.LocalDate getPreorderShiftTo() {
        return preorderShiftTo;
    }

    /**
     * Срок резерва вышел, но резерв остаётся — это очередь на обзвон.
     *
     * <p>Предзаказ срока не истекает, пока деталь не пришла (решение владельца
     * продукта, задача 0170): резерва склада у него нет, и «подержите ещё»
     * не про что. Просрочка появится, когда приёмка превратит его в обычный.
     */
    public boolean isReservationExpired(Instant now) {
        return status == DealStatus.RESERVED
                && !hasPreorder()
                && reservedUntil != null
                && reservedUntil.isBefore(now);
    }

    /**
     * Сколько клиент должен по этой сделке.
     *
     * <p><b>У закрытой сделки долга нет, и это не косметика.</b> Разность
     * «сумма минус оплачено» у отменённой и возвращённой отвечает на вопрос,
     * которого никто не задавал: товара у клиента нет, платить не за что.
     * Продавец же видел «Долг 1000 ₽» у детали, которую клиент сам принёс
     * обратно, — и шёл звонить за деньгами. Рядом с этим числом стоит кнопка
     * «Зачесть со счёта», и нажатая, она забирала у клиента его же деньги
     * в счёт возвращённого товара.
     */
    public BigDecimal debt() {
        if (status.isClosed()) {
            return BigDecimal.ZERO;
        }
        return totalAmount.subtract(paidAmount).max(BigDecimal.ZERO);
    }

    /**
     * Оплата больше суммы открытой сделки (задача 0260). Появляется, когда
     * просроченный предзаказ снят с сделки, где остались другие позиции, а
     * внесённое уже превышает новую сумму. Деньги сами не двигаются (ответ
     * владельца 11 октября 2026): продавец видит признак и решает — вернуть
     * на счёт отменой или зачесть иначе.
     */
    public boolean isOverpaid() {
        return !status.isClosed() && paidAmount.compareTo(totalAmount) > 0;
    }

    public boolean isPartiallyPaid() {
        return paidAmount.signum() > 0 && paidAmount.compareTo(totalAmount) < 0;
    }

    public boolean isFullyPaid() {
        return paidAmount.compareTo(totalAmount) >= 0;
    }

    /**
     * Сумма пересчитывается от позиций: хранить её независимо — гарантированное
     * расхождение.
     *
     * <p>Услуги входят наравне с товаром. Без этого сумма сделки по заказу
     * с площадки не сходилась с переводом: Дром присылает деньги за деталь
     * вместе с доставкой, а в документе была одна цена детали.
     *
     * <p>Отменённые позиции не входят, услуги отменять нечем: доставка либо
     * оказана, либо не заведена.
     */
    public void recalculate() {
        BigDecimal goods = items.stream()
                .filter(i -> i.getStatus() != DealItemStatus.CANCELLED)
                .map(DealItem::lineTotal)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal work = services.stream()
                .map(DealService::lineTotal)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        this.totalAmount = goods.add(work);
    }

    public void registerPayment(BigDecimal amount) {
        this.paidAmount = this.paidAmount.add(amount);
    }

    private void requireOpen(String action) {
        if (!status.holdsStock()) {
            throw new IllegalStateException(
                    "Нельзя %s: сделка в состоянии %s".formatted(action, status));
        }
    }

    // ---------- доступ ----------

    public Long getId() {
        return id;
    }

    public Long getNumber() {
        return number;
    }

    public Long getCustomerId() {
        return customerId;
    }

    public Long getManagerId() {
        return managerId;
    }

    public void setManagerId(Long managerId) {
        this.managerId = managerId;
    }

    public DealStatus getStatus() {
        return status;
    }

    public Instant getReservedUntil() {
        return reservedUntil;
    }

    public BigDecimal getTotalAmount() {
        return totalAmount;
    }

    public BigDecimal getPaidAmount() {
        return paidAmount;
    }

    public BigDecimal getDiscountAmount() {
        return discountAmount;
    }

    public List<DealItem> getItems() {
        return List.copyOf(items);
    }

    public Long getWarehouseId() {
        return warehouseId;
    }

    public void setWarehouseId(Long warehouseId) {
        if (!status.holdsStock()) throw new IllegalStateException("Сделка уже закрыта");
        this.warehouseId = warehouseId;
    }

    public String getShareToken() {
        return shareToken;
    }

    public Instant getShareExpires() {
        return shareExpires;
    }

    void share(String token, Instant expires) {
        this.shareToken = token;
        this.shareExpires = expires;
    }

    public String getMarketplace() {
        return marketplace;
    }

    public String getExternalOrderNo() {
        return externalOrderNo;
    }

    public Instant getReplyDeadline() {
        return replyDeadline;
    }

    public Instant getOrderAcceptedAt() {
        return orderAcceptedAt;
    }

    void fromMarketplace(String marketplace, String orderNo, Instant replyDeadline) {
        this.marketplace = marketplace;
        this.externalOrderNo = orderNo;
        this.replyDeadline = replyDeadline;
    }

    public List<DealService> getServices() {
        return List.copyOf(services);
    }

    public long getVersion() {
        return version;
    }

    public Long getDealSourceId() {
        return dealSourceId;
    }

    public void setDealSourceId(Long dealSourceId) {
        this.dealSourceId = dealSourceId;
    }

    public Long getBranchId() {
        return branchId;
    }

    public void setBranchId(Long branchId) {
        this.branchId = branchId;
    }

    public String getNote() {
        return note;
    }

    public void setNote(String note) {
        this.note = note;
    }

    public String getDeliveryNote() {
        return deliveryNote;
    }

    public void setDeliveryNote(String deliveryNote) {
        this.deliveryNote = deliveryNote;
    }

    public Long getCreatedBy() {
        return createdBy;
    }

    public void setCreatedBy(Long createdBy) {
        this.createdBy = createdBy;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getIssuedAt() {
        return issuedAt;
    }

    public Instant getClosedAt() {
        return closedAt;
    }

    /**
     * Момент последней правки. До 4 августа 2026 его ставил триггер
     * {@code touch_updated_at}; теперь — приложение, как и всё остальное.
     *
     * <p>{@code @PreUpdate}, а не присваивание в каждом сеттере: полей
     * у сущности десятки, и забыть один из них — вопрос времени.
     */
    @Column(name = "updated_at", insertable = false)
    private java.time.Instant updatedAt;

    @jakarta.persistence.PreUpdate
    void touchUpdatedAt() {
        this.updatedAt = java.time.Instant.now();
    }

    public java.time.Instant getUpdatedAt() {
        return updatedAt;
    }

}
