package ru.partsflow.sales;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import ru.partsflow.inventory.PartCondition;
import ru.partsflow.inventory.PartService;
import ru.partsflow.platform.security.CurrentUser;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * REST продаж.
 *
 * <p><b>Ключа идемпотентности здесь нет намеренно</b>, в отличие от приёмки.
 * Продают за столом при связи, а не из ангара через офлайн-очередь: повтор
 * запроса — это повтор нажатия, и второй сделки от него не появится, потому
 * что продавец видит первую. Появится офлайн-продажа — понадобится ключ,
 * и это будет отдельное решение, а не догадка заранее.
 *
 * <p><b>Автор операции берётся из сессии.</b> {@code managerId} в телах
 * отсутствует: то, что клиент про себя сообщил, для расчёта премий по продажам
 * не годится.
 *
 * <p>Роли: продаёт продавец, выдаёт ещё и кладовщик — товар со склада отдаёт
 * он. <b>Читать сделку может тот, кто может по ней действовать</b>, а не любой
 * вошедший, как было до задачи 0022: «цена и наличие нужны всем» — это про
 * склад, и пути склада открыты по-прежнему, а сделка несёт клиента, суммы
 * и долг. История покупателя ({@link #byCustomer}) — и вовсе вкладка раздела
 * «Клиенты», и роли у неё те же.
 *
 * <p><b>Правило перебора (задача 0029): у каждого читающего пути здесь либо
 * стоит {@code @PreAuthorize}, либо в его javadoc написано, почему его нет.</b>
 * Задача 0022 закрыла две двери — {@code GET /deals/{id}} и
 * {@code GET /deals?customerId=}, — а окна той же комнаты остались открыты:
 * возвраты сделки, её журнал и просроченные резервы читал любой вошедший,
 * и «Просмотр» доставал по тому же идентификатору то, что ему только что
 * закрыли. Нашлись они взглядом на соседей закрытого метода, четвёртый так
 * бы не нашёлся — поэтому правило записано здесь, а не в теле PR: тело PR
 * через месяц не читает никто.
 */
@RestController
@RequestMapping("/api/deals")
public class SalesController {

    private static final String SELLS = "hasAuthority('deal.sell')";
    private static final String ISSUES = "hasAuthority('deal.issue')";

    private final SalesService sales;
    private final PartService parts;
    private final ru.partsflow.platform.security.MemberSignatures members;
    private final ru.partsflow.platform.settings.CompanySettingsService companySettings;
    private final DealPrintService dealPrint;
    private final PreorderService preorders;
    private final ru.partsflow.inventory.PartNaming partNaming;

    public SalesController(SalesService sales, PartService parts,
                           ru.partsflow.platform.security.MemberSignatures members,
                           ru.partsflow.platform.settings.CompanySettingsService companySettings,
                           DealPrintService dealPrint, PreorderService preorders,
                           ru.partsflow.inventory.PartNaming partNaming) {
        this.preorders = preorders;
        this.partNaming = partNaming;
        this.sales = sales;
        this.parts = parts;
        this.members = members;
        this.companySettings = companySettings;
        this.dealPrint = dealPrint;
    }

    /**
     * Что напечатать по этой сделке: чек, накладную, счёт.
     *
     * <p><b>Роли те же, что у самой сделки ({@link #get}), а не у настроек
     * печати.</b> Печать — это раздел того же документа, и правило задачи 0029
     * записано в javadoc класса: разделы одного документа идут за самим
     * документом. Кладовщик здесь нужен не формально — товар покупателю
     * отдаёт он, и бумагу вместе с товаром отдаёт он же. А вот <b>настройку</b>
     * печати правит только владелец ({@code PrintSettingsController}): это
     * пункт 7 критерия приёмки задачи 0051 — «менеджер и продавец печатают,
     * но настройку не меняют».
     *
     * <p>Форму выбирает человек в меню, а сервер отдаёт один ответ на все
     * четыре: данные у них одни и те же, различаются вёрстка и то, чьи
     * реквизиты стоят в шапке.
     */
    @GetMapping("/{id}/print")
    @PreAuthorize(ISSUES)
    public DealPrintService.DealPrintView print(@PathVariable Long id) {
        return dealPrint.of(id);
    }

    /**
     * Создаёт сделку и сразу резервирует товар.
     *
     * <p>Черновика без резерва нет: продавец говорит с клиентом по телефону,
     * и деталь надо отложить в тот же момент, иначе её продаст сосед
     * за соседним столом.
     *
     * <p><b>Срок по умолчанию задаёт владелец, а не сборка</b> (задача 0049):
     * трое суток подходили не всем — разборка с ходовыми деталями держит
     * резерв сутки, иначе полка стоит, а разборка на редкие машины неделю,
     * потому что клиент едет из другого города. Настройка читается на каждой
     * сделке: поменянная сегодня, она действует со следующей продажи,
     * а уже открытые сделки свой срок не меняют — он в них проставлен.
     */
    @PostMapping
    @PreAuthorize(SELLS)
    public ResponseEntity<DealView> create(@Valid @RequestBody CreateRequest request) {
        Instant until = request.reservedUntil();
        if (until == null) {
            // Предзаказу срок называет тот, кто откладывает («тот, кто деталь
            // кладёт, решает сам», решение владельца продукта 30.09.2026), а
            // настройка компании к нему не применяется: три дня на контейнер,
            // идущий месяц, делали бы предзаказ просроченным в день заведения.
            // Пустой срок у обычной продажи берёт настройку, как раньше.
            if (!preorders.expectedAmong(request.items().stream()
                    .map(ItemBody::partId).toList()).isEmpty()) {
                throw new IllegalArgumentException(
                        "Для предзаказа назовите срок: до какого числа держать деталь, "
                                + "пока контейнер в пути");
            }
            until = Instant.now().plus(
                    Duration.ofDays(companySettings.read().reservationDays()));
        }

        Deal deal = sales.createReserved(
                request.customerId(), CurrentUser.memberId(), until, request.dealSourceId(),
                request.items().stream()
                        .map(i -> new SalesService.ItemRequest(
                                i.partId(), i.quantity(), i.price(), i.warehouseId()))
                        .toList(),
                servicesOf(request.services()), request.pickupWarehouseId());

        return ResponseEntity.status(HttpStatus.CREATED).body(view(deal));
    }

    /**
     * Принимает заказ, оформленный покупателем на площадке.
     *
     * <p>Пока заводится руками: продавец видит заказ в кабинете Дрома
     * и переносит его сюда. Ключ к API защищённых сделок Дром выдаёт
     * по запросу, и до него автоматический приём написать не на чем —
     * но модель от способа доставки заказа не зависит, и когда ключ появится,
     * поменяется только то, кто зовёт этот метод.
     *
     * <p>Повтор по тому же номеру заказа возвращает прежнюю сделку и код 200
     * вместо 201: продавец мог завести заказ дважды, а вторая сделка на тот же
     * товар — это одна деталь, обещанная двум покупателям.
     */
    @PostMapping("/orders")
    @PreAuthorize(SELLS)
    public ResponseEntity<OrderView> receiveOrder(@Valid @RequestBody OrderRequest request) {
        SalesService.AcceptedOrder accepted;
        try {
            accepted = sales.registerMarketplaceOrder(
                    request.marketplace(), request.orderNo(), request.replyDeadline(),
                    request.customerId(), CurrentUser.memberId(), request.dealSourceId(),
                    request.deliveryNote(), request.reservedUntil(),
                    request.items().stream()
                            .map(i -> new SalesService.ItemRequest(
                                    i.partId(), i.quantity(), i.price(), i.warehouseId()))
                            .toList(),
                    servicesOf(request.services()));
        } catch (org.springframework.dao.DataIntegrityViolationException conflict) {
            // Одновременный повтор: первый запрос успел завести сделку, второй
            // упёрся в deal_external_order_uk. Заказ при этом принят и товар
            // отложен — отвечать «нарушает целостность данных» продавцу,
            // нажавшему «Принять заказ» второй раз, значит послать его искать
            // поломку сервера. Та же половина защиты, что была у приёмки.
            SalesService.AcceptedOrder done = sales.replayOrderAfterConflict(
                    request.marketplace(), request.orderNo() == null
                            ? null : request.orderNo().strip());
            if (done == null) {
                throw conflict;
            }
            accepted = done;
        }

        OrderView body = new OrderView(view(accepted.deal()), accepted.replayed(),
                accepted.missing());
        return ResponseEntity.status(accepted.replayed() ? HttpStatus.OK : HttpStatus.CREATED)
                .body(body);
    }

    /**
     * Заказы площадок, по которым ещё не ответили.
     *
     * <p>Отдельный список, а не отметка в общем: у Дрома по защищённой сделке
     * трое рабочих суток, после чего деньги возвращаются покупателю, — заказ,
     * потерявшийся среди сотни сделок, это потерянные деньги и рейтинг
     * у площадки.
     */
    @GetMapping("/orders/awaiting-reply")
    @PreAuthorize(SELLS)
    public List<DealView> ordersAwaitingReply() {
        return views(sales.ordersAwaitingReply());
    }

    /** Подтверждает заказ площадке: убирает его из очереди «ждут ответа». */
    @PostMapping("/orders/{id}/accept")
    @PreAuthorize(SELLS)
    public DealView acceptOrder(@PathVariable Long id) {
        return view(sales.acceptOrder(id, CurrentUser.memberId()));
    }

    /**
     * Одна сделка целиком.
     *
     * <p><b>Читает тот, кто может по ней действовать</b> — те же роли, что
     * выдают ({@link #ISSUES}), а не «любой вошедший», как было до задачи 0022.
     * Прежнее правило объяснялось тем, что цена и наличие нужны всем, включая
     * приёмщика: это верно про склад, и пути склада остались открытыми. Сделка
     * же — документ продажи: в ней клиент, суммы, оплаченное и долг, и роль
     * «Просмотр», которой закрыты все прочие пути к клиенту
     * ({@code CustomerController}), получала здесь то же самое с другой стороны.
     */
    @GetMapping("/{id}")
    @PreAuthorize(ISSUES)
    public DealView get(@PathVariable Long id) {
        return view(sales.require(id));
    }

    /**
     * Сделки клиента — история покупок, свежие сверху.
     *
     * <p>Роли те же, что у раздела «Клиенты»: это и есть его вкладка «Сделки».
     * Кладовщика тут нет и с выдачей это не спорит — выдают конкретный
     * документ, а не перебирают историю покупателя с суммами и долгом.
     */
    @GetMapping
    @PreAuthorize(SELLS)
    public List<DealView> byCustomer(@RequestParam Long customerId) {
        return views(sales.ofCustomer(customerId));
    }

    /**
     * Список сделок продавца: воронка по состоянию, поиск, отбор «мои».
     *
     * <p>До него у продавца была ровно одна дорога к чужой сделке — «Найти
     * сделку клиента», и она спрашивала только клиента. «Я вчера у вас
     * откладывал, фамилия Петров» работало, если фамилия записана так же,
     * как её сейчас произнесли; «мне звонили, деталь номер такой-то»
     * не работало вовсе.
     *
     * <p><b>Роль {@code SELLS}, а не {@code ISSUES}</b> — по правилу задачи
     * 0029, записанному в javadoc класса: <b>выборка чужих документов пачкой
     * идёт за историей покупателя</b> ({@link #byCustomer}), потому что это
     * клиент, суммы, оплаченное и срок резерва по всему складу, а не тот
     * единственный документ, по которому кладовщик выдаёт товар.
     *
     * <p>Статусы принимаются набором, повтором параметра — как у журнала
     * пересчётов: имена воронок знает экран, сервер отбирает по состояниям.
     * Иначе список воронок пришлось бы держать в двух местах, и он разошёлся
     * бы на первой правке.
     *
     * @param status состояния сделки; пусто — все разом (воронка «Все»)
     * @param q      поиск: номер сделки точно, клиент и публичный код детали —
     *               вхождением
     * @param mine   только свои сделки: продавец чаще ищет своё, но чужое ему
     *               тоже нужно — возвращают не тому, кто продавал
     * @param size   сколько строк вернуть; список читают с конца и вглубь
     *               не листают, поэтому вместо курсора — растущий предел
     */
    @GetMapping("/registry")
    @PreAuthorize(SELLS)
    public SalesService.DealsPage registry(
            @RequestParam(value = "status", required = false) List<String> status,
            @RequestParam(value = "q", required = false) String q,
            @RequestParam(value = "mine", defaultValue = "false") boolean mine,
            @RequestParam(value = "products", defaultValue = "false") boolean products,
            @RequestParam(value = "size", defaultValue = "50") int size) {
        return sales.listDeals(parseStatuses(status), q,
                mine ? CurrentUser.memberId() : null, size, products);
    }

    private static List<DealStatus> parseStatuses(List<String> statuses) {
        if (statuses == null) {
            return List.of();
        }
        return statuses.stream()
                .filter(s -> s != null && !s.isBlank())
                .map(SalesController::parseStatus)
                .distinct()
                .toList();
    }

    private static DealStatus parseStatus(String status) {
        try {
            return DealStatus.valueOf(status);
        } catch (IllegalArgumentException e) {
            // 400 со словами, а не 500: это ошибка вызывающего, и разбирать
            // её человеку придётся по тексту ответа, а не по стектрейсу.
            throw new IllegalArgumentException("Неизвестное состояние сделки: " + status);
        }
    }

    /**
     * Доска сделок по состояниям: пять колонок со счётчиками.
     *
     * <p>Первый экран смены у продавца: он отвечает на «что мне сегодня
     * делать», а не «покажи все сделки». Роль та же, что у списка
     * ({@link #registry}), и по той же причине — это выборка чужих
     * документов пачкой.
     *
     * <p>Отборы принимаются номерами справочников, а значения для них
     * приезжают тем же ответом: собранный на клиенте список разошёлся бы
     * с тем, по чему сервер отбирает.
     *
     * @param warehouseId склад выдачи; пусто — все
     * @param sourceId    источник сделки; пусто — все
     * @param managerId   ответственный; пусто — все
     */
    @GetMapping("/board")
    @PreAuthorize(SELLS)
    public SalesService.DealBoard board(
            @RequestParam(value = "warehouseId", required = false) Long warehouseId,
            @RequestParam(value = "sourceId", required = false) Long sourceId,
            @RequestParam(value = "managerId", required = false) Long managerId) {
        return sales.dealBoard(warehouseId, sourceId, managerId);
    }

    /**
     * Просроченные резервы.
     *
     * <p><b>Список их человеку показывает доска</b> ({@link #board}, колонка
     * «Истек срок»), и она собирает его тем же условием — этот путь остался
     * сверочным: разъехавшись, два ответа на один вопрос спорили бы между
     * собой. Экрана, зовущего именно его, поэтому нет, и так написано
     * в {@code tools/endpoint-coverage.py}.
     *
     * <p>Экран для продавца, а не фоновая задача: снимать резерв автоматически
     * нельзя — «до завтра» на разборке часто значит «до послезавтра», и деталь,
     * освобождённая роботом ночью, уедет к другому клиенту.
     *
     * <p><b>Роли те же, что у истории покупателя ({@link #byCustomer}), а не
     * у одной сделки.</b> Это выборка чужих документов пачкой — клиент, суммы,
     * оплаченное и долг по каждому, — а не тот единственный документ, по
     * которому кладовщик выдаёт товар. До задачи 0029 путь стоял без единой
     * аннотации: «Просмотр», которому закрыт {@code GET /deals/{id}}, получал
     * здесь полные {@code DealView} по всему складу — дверь закрыта, окно
     * в той же комнате открыто.
     */
    @GetMapping("/expired-reservations")
    @PreAuthorize(SELLS)
    public List<DealView> expiredReservations() {
        return views(sales.expiredReservations());
    }

    @PostMapping("/{id}/pickup")
    @PreAuthorize(SELLS)
    public DealView pickup(@PathVariable Long id, @Valid @RequestBody Pickup request) {
        return view(sales.pickup(id, request.warehouseId(), CurrentUser.memberId()));
    }

    public record Pickup(@NotNull Long warehouseId) { }

    /**
     * Продление срока резерва.
     *
     * <p>Продлевает продавец, а не только владелец: это его разговор
     * с клиентом — «подержите до пятницы» говорят тому, кто взял трубку,
     * и отправлять его за владельцем значит не продлить вовсе.
     */
    @PostMapping("/{id}/reservation")
    @PreAuthorize(SELLS)
    public DealView extendReservation(@PathVariable Long id,
                                      @Valid @RequestBody ExtendReservationRequest request) {
        return view(sales.extendReservation(id, request.reservedUntil(), CurrentUser.memberId()));
    }

    /**
     * Продавец увидел, что ожидаемая дата сдвинулась, и сказал клиенту.
     * Пометка на сделке гаснет (задача 0170).
     */
    @PostMapping("/{id}/shift-seen")
    @PreAuthorize(SELLS)
    public DealView shiftSeen(@PathVariable Long id) {
        return view(sales.acknowledgeShift(id));
    }

    /** @param reservedUntil до какого момента держим товар. Пусто — продлевать нечем */
    public record ExtendReservationRequest(@NotNull Instant reservedUntil) {
    }

    /**
     * Смена контрагента сделки.
     *
     * <p>Сделка заводится на «Частном лице», а имя покупателя выясняется
     * по ходу разговора — и это обычный порядок, а не исправление ошибки.
     * Роль та же, что у создания: меняет тот, кто продал.
     */
    @PostMapping("/{id}/customer")
    @PreAuthorize(SELLS)
    public DealView changeCustomer(@PathVariable Long id,
                                   @Valid @RequestBody ChangeCustomerRequest request) {
        return view(sales.changeCustomer(id, request.customerId(), CurrentUser.memberId()));
    }

    /** @param customerId новый контрагент. Пусто — менять не на кого */
    public record ChangeCustomerRequest(@NotNull Long customerId) {
    }

    @PostMapping("/{id}/issue")
    @PreAuthorize(ISSUES)
    public DealView issue(@PathVariable Long id) {
        return view(sales.issue(id, CurrentUser.memberId()));
    }

    /** Отмена возможна, пока товар не ушёл. После выдачи — только возврат. */
    @PostMapping("/{id}/cancel")
    @PreAuthorize(SELLS)
    public DealView cancel(@PathVariable Long id,
                           @RequestBody(required = false) CancelRequest request) {
        return view(sales.cancel(id, CurrentUser.memberId(),
                request == null ? null : request.reason()));
    }

    @PostMapping("/{id}/payments")
    @PreAuthorize(SELLS)
    public ResponseEntity<PaymentView> pay(@PathVariable Long id,
                                           @Valid @RequestBody PaymentRequest request) {
        Payment payment = sales.takePayment(
                id, request.amount(), request.paymentSourceId(), CurrentUser.memberId());
        return ResponseEntity.status(HttpStatus.CREATED).body(PaymentView.of(payment));
    }

    /**
     * Зачёт с лицевого счёта клиента.
     *
     * <p>Отдельным путём, а не флагом в обычной оплате: платежа в кассу здесь
     * не создаётся — деньги получены раньше, тогда же записан приход.
     * Второй платёж на зачёте задвоил бы выручку.
     */
    @PostMapping("/{id}/payments/from-account")
    @PreAuthorize(SELLS)
    public DealView payFromAccount(@PathVariable Long id,
                                   @Valid @RequestBody FromAccountRequest request) {
        return view(sales.payFromAccount(id, request.amount(), CurrentUser.memberId()));
    }

    public record FromAccountRequest(
            @jakarta.validation.constraints.NotNull
            @jakarta.validation.constraints.Positive java.math.BigDecimal amount) {
    }

    /**
     * Возврат выданного товара.
     *
     * <p>Отдельный документ со своим номером, а не отмена: деталь у клиента,
     * деньги в кассе, и оба факта надо отразить. Склад возврата не обязан
     * совпадать со складом выдачи.
     */
    @PostMapping("/{id}/returns")
    @PreAuthorize("hasAuthority('deal.return')")
    public ResponseEntity<ReturnView> registerReturn(@PathVariable Long id,
                                                     @Valid @RequestBody ReturnDocRequest request) {
        DealReturn dealReturn = sales.registerReturn(
                id, request.warehouseId(),
                request.items().stream()
                        .map(i -> new SalesService.ReturnRequest(
                                i.dealItemId(), i.quantity(), i.amount(), i.restocked()))
                        .toList(),
                request.reason(), request.refundToAccount(), request.paymentSourceId(),
                CurrentUser.memberId(), request.requestId());

        return ResponseEntity.status(HttpStatus.CREATED).body(ReturnView.of(dealReturn));
    }

    /**
     * Возвраты по одной сделке.
     *
     * <p><b>Роли те же, что у самой сделки ({@link #get}), а не у реестра
     * возвратов.</b> Это часть того же документа: кто открыл карточку сделки,
     * тот видит и её возвраты — закрой их теснее, и кладовщик получил бы
     * карточку с пустым разделом на исправном сервере. До задачи 0029 путь
     * стоял без аннотации, и «Просмотр», которому закрыт
     * {@code GET /deals/{id}}, по тому же идентификатору читал суммы и причины
     * возвратов: защита обходилась соседним путём, а не подбором прав.
     */
    @GetMapping("/{id}/returns")
    @PreAuthorize(ISSUES)
    public List<ReturnView> returns(@PathVariable Long id) {
        return sales.returnsOf(id).stream().map(ReturnView::of).toList();
    }

    /**
     * Реестр возвратов: все документы, а не только по открытой сделке.
     *
     * <p>До этого экрана возврат было не найти иначе, чем через клиента и его
     * сделку — продавец, оформивший его в чужую смену, найти его не мог
     * вовсе. Роли те же, что у продажи: оформляет возврат продавец, ему же
     * и искать.
     *
     * @param q          поиск: точное совпадение по номеру сделки, вхождение —
     *                   по клиенту и по причине
     * @param from       начало периода; пусто — с начала времён
     * @param to         конец периода (исключая); пусто — по текущий момент
     * @param size       сколько строк вернуть; список читают с конца и не листают
     *                   вглубь, поэтому вместо курсора — растущий предел
     * @param customerId непусто — только возвраты этого клиента: вкладка
     *                   «Возвраты» карточки клиента (задача 0022)
     */
    @GetMapping("/returns")
    @PreAuthorize("hasAuthority('deal.return')")
    public SalesService.ReturnsPage returns(
            @RequestParam(value = "q", required = false) String q,
            @RequestParam(value = "from", required = false) String from,
            @RequestParam(value = "to", required = false) String to,
            @RequestParam(value = "size", defaultValue = "50") int size,
            @RequestParam(value = "customerId", required = false) Long customerId) {
        return sales.listReturns(q, parseInstant(from), parseInstant(to), size, customerId);
    }

    /**
     * Платежи клиента — вкладка «Платежи» карточки клиента (задача 0022).
     *
     * <p>Соседний путь про деньги того же клиента —
     * {@code GET /api/customers/{id}/account} — отдаёт журнал лицевого счёта,
     * это другая книга: платёж это факт кассы, счёт — обязательство перед
     * клиентом.
     */
    @GetMapping("/payments")
    @PreAuthorize(SELLS)
    public List<SalesService.PaymentRow> paymentsOfCustomer(@RequestParam Long customerId) {
        return sales.paymentsOfCustomer(customerId);
    }

    /**
     * Границы периода приходят строкой, а не {@code Instant}: неявная
     * конвертация Spring для этого типа не гарантирована, а нарушение
     * формата обязано отвечать словами — «неверная дата», а не пятисоткой
     * на разборе параметра.
     */
    private static Instant parseInstant(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Instant.parse(value);
        } catch (java.time.format.DateTimeParseException e) {
            throw new IllegalArgumentException("Неверный формат даты: " + value);
        }
    }

    /**
     * Отмена возврата.
     *
     * <p>Возможна, пока возврат не завершён: клиент передумал, деталь уехала
     * обратно с ним.
     */
    @PostMapping("/{dealId}/returns/{returnId}/cancel")
    @PreAuthorize("hasAuthority('deal.return')")
    public ReturnView cancelReturn(@PathVariable Long dealId, @PathVariable Long returnId) {
        return ReturnView.of(sales.cancelReturn(dealId, returnId, CurrentUser.memberId()));
    }

    /**
     * Переносит позиции в новую сделку.
     *
     * <p>Обычное дело: клиент забирает половину сейчас, остальное оставляет
     * на потом. Резерв при этом не снимается — товар просто меняет документ.
     */
    @PostMapping("/{id}/transfer")
    @PreAuthorize(SELLS)
    public ResponseEntity<DealView> transfer(@PathVariable Long id,
                                             @Valid @RequestBody TransferRequest request) {
        Deal created = sales.transferItems(id, request.itemIds(), CurrentUser.memberId());
        return ResponseEntity.status(HttpStatus.CREATED).body(view(created));
    }

    /**
     * Ссылка на сделку для клиента: продавец отправляет её сам.
     *
     * <p>Своего отправителя SMS или Telegram нет намеренно — это договор
     * с провайдером и деньги, а интерфейс, написанный раньше договора,
     * повторит форму воображаемого провайдера. Ссылка работает в любом канале
     * и не требует ничего.
     */
    @PostMapping("/{id}/share")
    @PreAuthorize(SELLS)
    public ShareView share(@PathVariable Long id) {
        Deal deal = sales.share(id);
        // Код компании в адресе: он говорит, у какого арендатора искать,
        // а доступ открывает токен. Сам по себе код не даёт ничего —
        // то же устройство, что у ссылки на прайс площадки.
        return new ShareView("/s/%s/%s".formatted(sales.companyCode(), deal.getShareToken()),
                deal.getShareExpires());
    }

    public record ShareView(String path, Instant expires) {
    }

    /**
     * История документа: кто и что сделал со сделкой.
     *
     * <p>Имена сотрудников идут одним запросом на всю выдачу — как
     * и наименования в строках. Без имени строка читается «автор 3»,
     * а разбирают историю через недели, когда по номеру никто никого
     * не вспомнит. С задачи 0373 это подпись «Имя (логин, ID N)»
     * ({@code MemberSignatures}): одно имя на разборке с двумя Сергеями
     * сотрудника не называет.
     *
     * <p><b>Роли те же, что у самой сделки ({@link #get}).</b> Журнал —
     * это та же карточка, только с другой стороны: он несёт {@code message}
     * («оплата 7 500», «перенесено в сделку №12») и имя автора, то есть
     * и суммы, и кто их провёл. До задачи 0029 аннотации не было вовсе,
     * и «Просмотр» читал журнал сделки, закрытой ему целиком.
     */
    @GetMapping("/{id}/history")
    @PreAuthorize(ISSUES)
    public List<HistoryView> history(@PathVariable Long id) {
        List<DocumentEvent> events = sales.history(id);
        Map<Long, String> names = members.of(
                events.stream().map(DocumentEvent::getAuthorId).toList());
        return events.stream().map(event -> HistoryView.of(event, names)).toList();
    }

    /**
     * Один запрос наименований на всю выдачу, а не на позицию.
     *
     * <p>История клиента — это десятки сделок; запрос на строку превратил бы
     * её открытие в сотню запросов к базе.
     */
    private static List<SalesService.ServiceRequest> servicesOf(List<ServiceBody> bodies) {
        return bodies == null ? List.of() : bodies.stream()
                .map(b -> new SalesService.ServiceRequest(b.serviceId(), b.quantity(), b.price()))
                .toList();
    }

    /**
     * Справочник источников: откуда пришла продажа.
     *
     * <p>Отвечает на вопрос владельца «окупается ли размещение на Дроме»,
     * и потому заполняться должен при каждой продаже, а не только у заказов
     * с площадки.
     *
     * <p><b>Ограничения роли нет намеренно</b> (перебор задачи 0029). Это
     * справочник — пара десятков названий («Дром», «Прилавок»), — а не документ
     * продажи: ни клиента, ни сумм, ни долга в нём нет, и по нему нельзя
     * узнать ни одной сделки. Экран «Продажа» при этом открыт <b>всем</b>
     * вошедшим ролям (поиск товара с ценой и наличием нужен и приёмщику),
     * а список источников он читает при открытии, до всякой продажи:
     * закрытый ролями, он ответил бы отказом кладовщику и «Просмотру»
     * на экране, который им положен. Появятся у справочника поля, которых
     * не должен видеть каждый, — ограничение ставить вместе с ними.
     */
    @GetMapping("/sources")
    public List<SourceView> sources() {
        return sales.dealSources().stream()
                .map(s -> new SourceView(s.getId(), s.getName()))
                .toList();
    }

    public record SourceView(Long id, String name) {
    }

    /**
     * Справочник услуг для экрана продавца.
     *
     * <p><b>Ограничения роли нет намеренно</b>, по той же причине, что
     * и у {@link #sources()}: это прайс на доставку и упаковку — тот же
     * сорт данных, что цена детали на витрине склада, открытой всем
     * вошедшим, — и читается он при открытии экрана «Продажа», который
     * положен каждой роли. Ни одной сделки по нему не видно.
     */
    @GetMapping("/services")
    public List<ServiceView> services() {
        return sales.serviceKinds().stream()
                .map(k -> new ServiceView(k.getId(), k.getName(), k.getPrice()))
                .toList();
    }

    public record ServiceView(Long id, String name, BigDecimal price) {
    }

    /**
     * Строка услуги в сделке: доставка, упаковка. Склад не двигает.
     *
     * @param name название услуги. Без него экран продавца показать её
     *             не может, а не показать нельзя: сумма строк тогда
     *             не сходится с итогом документа — «итого 7 500» под
     *             деталями на 7 000, — и спор об этом начинается
     *             в момент оплаты. Та же причина, по которой наименование
     *             несёт и строка запчасти
     */
    public record ServiceLineView(Long id, Long serviceId, String name,
                                  BigDecimal quantity, BigDecimal price) {
    }

    private List<DealView> views(List<Deal> deals) {
        Map<Long, String> titles = parts.titlesOf(deals.stream()
                .flatMap(deal -> deal.getItems().stream())
                .map(DealItem::getPartId)
                .distinct()
                .toList());
        // Номер позиции — тем же приёмом, одним запросом на всю выдачу
        // (задача 0168): состав сделки и выбор позиций на возврат называют
        // деталь вслух, а публичный код для этого не годится.
        Map<Long, Long> partNumbers = parts.numbersOf(deals.stream()
                .flatMap(deal -> deal.getItems().stream())
                .map(DealItem::getPartId)
                .distinct()
                .toList());
        // Состояние — тем же приёмом (задача 0318): «Фара Toyota Camry 2007»
        // новая и б/у — разный товар, и в составе сделки их различала только
        // пометка в наименовании, а она из наименования уходит (0315, 0316).
        Map<Long, PartCondition> conditions = parts.conditionsOf(deals.stream()
                .flatMap(deal -> deal.getItems().stream())
                .map(DealItem::getPartId)
                .distinct()
                .toList());
        // Основной номер производителя — тем же приёмом (задача 0327, решение
        // владельца «7 - а»): «Фара левая Toyota Camry · контрактная» бывает
        // не одна, и в составе сделки, в выборе на возврат и в заказе с площадки
        // деталь опознают по номеру. Тем же выражением, что в отказах (0320).
        Map<Long, String> primaryOems = partNaming.primaryOemsOf(deals.stream()
                .flatMap(deal -> deal.getItems().stream())
                .map(DealItem::getPartId)
                .distinct()
                .toList());
        // Справочник услуг — это несколько строк на арендатора, и читается он
        // одним запросом на всю выдачу: по запросу на строку история клиента
        // превратилась бы в сотню обращений к базе.
        Map<Long, String> serviceNames = sales.serviceKinds().stream()
                .collect(java.util.stream.Collectors.toMap(
                        ru.partsflow.sales.ServiceKind::getId,
                        ru.partsflow.sales.ServiceKind::getName));
        // Имя ответственного — как и наименования выше, одним запросом на всю
        // выдачу: вкладка «Сделки» карточки клиента (задача 0022) показывает
        // «Ответственный» по имени, а /api/members, откуда его можно было бы
        // взять на клиенте, доступен только владельцу.
        Map<Long, String> managerNames = members.of(deals.stream()
                .map(Deal::getManagerId)
                .toList());
        // Стадия — тем же выражением, что раскладывает доску сделок, и тоже
        // одним запросом на всю выдачу. Считать её здесь, в Java, значило бы
        // завести вторую формулу рядом с первой: разошлись бы они не при
        // копировании, а на первой правке одной из них — и разошлись бы молча.
        Map<Long, String> stages = sales.stagesOf(deals.stream().map(Deal::getId).toList());
        // Имя клиента — тем же приёмом. Без него карточка сделки называет
        // контрагента номером, а после того как «Частное лицо» стало
        // умолчанием, именно по имени видно, розничная это продажа или
        // покупатель назвался.
        Map<Long, String> customerNames = sales.customerNamesOf(deals.stream()
                .map(Deal::getCustomerId)
                .toList());
        // Ожидаемая дата поставки по предзаказам сделки — тем же приёмом, одним
        // запросом на всю выдачу (задача 0170).
        Map<Long, java.time.LocalDate> expectedDates = sales.expectedDatesOf(
                deals.stream().map(Deal::getId).toList());
        var returnable = sales.returnableQuantities(deals.stream().map(Deal::getId).toList());
        return deals.stream()
                .map(deal -> DealView.of(deal, titles, partNumbers, conditions, primaryOems,
                        serviceNames,
                        managerNames, stages, customerNames, expectedDates, returnable))
                .toList();
    }

    private DealView view(Deal deal) {
        return views(List.of(deal)).getFirst();
    }

    /**
     * @param customerId кто покупает. <b>Необязателен:</b> пусто означает
     *                   розничную продажу, и сервер подставляет контрагента
     *                   «Частное лицо». Половина продаж на разборке — человек
     *                   с улицы, которому нечего заводить в справочник;
     *                   пока поле было обязательным, продавец выдумывал имя,
     *                   чтобы кнопка ожила
     */
    public record CreateRequest(Long customerId, Long pickupWarehouseId,
                                /* Откуда пришла продажа: строка справочника источников. */
                                Long dealSourceId,
                                /* Пусто — резерв на трое суток. */
                                Instant reservedUntil,
                                @NotEmpty List<ItemBody> items,
                                /* Доставка и упаковка: деньги сделки, а не примечание. */
                                List<ServiceBody> services) {
    }

    /** @param price пусто — берётся подсказка из справочника, а не ноль */
    public record ServiceBody(@NotNull Long serviceId,
                              BigDecimal quantity,
                              BigDecimal price) {
    }

    /** Цена необязательна: по умолчанию берётся из карточки детали. */
    public record ItemBody(@NotNull Long partId,
                           @NotNull @Positive BigDecimal quantity,
                           BigDecimal price,
                           @NotNull Long warehouseId) {
    }

    public record CancelRequest(String reason) {
    }

    public record PaymentRequest(@NotNull @Positive BigDecimal amount, Long paymentSourceId) {
    }

    public record ReturnDocRequest(@NotNull Long warehouseId,
                                   @NotEmpty List<@NotNull @Valid ReturnItemBody> items,
                                   String reason,
                                   boolean refundToAccount,
                                   Long paymentSourceId, java.util.UUID requestId) {
    }

    /**
     * @param restocked снимают для брака: деньги клиенту вернуть,
     *                  в остаток не ставить
     */
    public record ReturnItemBody(@NotNull Long dealItemId,
                                 BigDecimal quantity,
                                 BigDecimal amount,
                                 boolean restocked) {
    }

    public record TransferRequest(@NotEmpty List<Long> itemIds) {
    }

    /**
     * @param marketplace    {@code DROM} или {@code AVITO}
     * @param orderNo        номер заказа у площадки — тот, который называет покупатель
     * @param replyDeadline  до какого момента площадка ждёт ответа; у Дрома
     *                       это трое рабочих суток, потом деньги вернутся
     * @param dealSourceId   строка справочника источников для отчётов; площадка
     *                       и источник — разные вещи: первый машинный код,
     *                       второй владелец переименовывает как хочет
     */
    public record OrderRequest(@NotBlank String marketplace,
                               @NotBlank String orderNo,
                               Instant replyDeadline,
                               Long customerId,
                               Long dealSourceId,
                               String deliveryNote,
                               Instant reservedUntil,
                               @NotEmpty List<ItemBody> items,
                               List<ServiceBody> services) {
    }

    /**
     * @param replayed заказ с таким номером уже был заведён — вернулась прежняя сделка
     * @param missing  чего не хватило на складе; непусто — сделка осталась
     *                 черновиком, товар не зарезервирован, и заказ,
     *                 скорее всего, придётся отклонить
     */
    public record OrderView(DealView deal, boolean replayed, List<String> missing) {
    }

    /**
     * @param marketplace   площадка, если сделка пришла заказом; иначе пусто
     * @param externalOrderNo номер заказа у площадки — его называет покупатель
     * @param replyDeadline срок ответа площадке; у Дрома пропущенный означает
     *                      возврат денег покупателю
     * @param warehouseId   склад выдачи сделки. Экран возврата подставляет
     *                      его складом возврата: угаданный первым попавшимся
     *                      ставит деталь на чужую полку, а искать её будут
     *                      по прежнему адресу. Если склад не выбран,
     *                      источник известен по позициям сделки
     * @param customerName  имя контрагента. Пусто — клиента нет вовсе (заказ
     *                      с площадки: покупателя она не называет). У обычной
     *                      продажи здесь либо имя покупателя, либо «Частное
     *                      лицо» — и различить их можно только по имени,
     *                      номер об этом не говорит ничего
     * @param managerName   имя ответственного продавца/менеджера; пусто —
     *                      сотрудника удалили или сделка ещё не привязана
     *                      (заказ с площадки до принятия)
     * @param stage         стадия работы над сделкой — та же, по которой
     *                      раскладывается доска ({@code SalesService.stagesOf}).
     *                      Экран подписывает сделку <b>по ней</b>, а не
     *                      по {@code status}: у полностью оплаченной невыданной
     *                      сделки документ так и остаётся {@code RESERVED}
     *                      со сроком резерва, и подписанная сырым статусом,
     *                      она читается как «Отложена до 15 сентября» — то есть
     *                      «ещё не оплачена, ждём до этой даты», ровно наоборот.
     *                      Пусто у закрытой сделки: стадии у неё нет, и слово
     *                      берётся из состояния документа («выдана», «отменена»)
     */
    public record DealView(Long id, Long number, Long customerId, String customerName,
                           Long managerId,
                           String managerName, String stage,
                           DealStatus status, Instant reservedUntil,
                           BigDecimal totalAmount, BigDecimal paidAmount, BigDecimal debt,
                           Instant createdAt, Instant issuedAt,
                           Long dealSourceId, Long warehouseId,
                           String marketplace, String externalOrderNo,
                           Instant replyDeadline, Instant orderAcceptedAt,
                           String deliveryNote, List<ItemView> items,
                           List<ServiceLineView> services,
                           boolean preorder, boolean preorderOnly,
                           java.time.LocalDate expectedOn,
                           java.time.LocalDate shiftFrom, java.time.LocalDate shiftTo,
                           boolean overpaid) {

        static DealView of(Deal deal, Map<Long, String> titles, Map<Long, Long> partNumbers,
                           Map<Long, PartCondition> conditions,
                           Map<Long, String> primaryOems,
                           Map<Long, String> serviceNames, Map<Long, String> managerNames,
                           Map<Long, String> stages, Map<Long, String> customerNames,
                           Map<Long, java.time.LocalDate> expectedDates, Map<Long, BigDecimal> returnable) {
            DealStatus status = deal.getStatus();
            if (status == DealStatus.RETURNED && deal.getItems().stream().anyMatch(i -> returnable.get(i.getId()) != null)) {
                status = DealStatus.ISSUED;
            }
            return new DealView(deal.getId(), deal.getNumber(), deal.getCustomerId(),
                    nameOf(deal.getCustomerId(), customerNames),
                    deal.getManagerId(), nameOf(deal.getManagerId(), managerNames),
                    stageOf(deal.getId(), stages),
                    status, deal.getReservedUntil(),
                    deal.getTotalAmount(), deal.getPaidAmount(), deal.debt(),
                    deal.getCreatedAt(), deal.getIssuedAt(),
                    deal.getDealSourceId(), deal.getWarehouseId(),
                    deal.getMarketplace(), deal.getExternalOrderNo(),
                    deal.getReplyDeadline(), deal.getOrderAcceptedAt(),
                    deal.getDeliveryNote(),
                    deal.getItems().stream()
                            .map(item -> ItemView.of(item, titles, partNumbers, conditions,
                                    primaryOems, returnable))
                            .toList(),
                    deal.getServices().stream()
                            .map(s -> new ServiceLineView(s.getId(), s.getServiceId(),
                                    serviceNames.get(s.getServiceId()),
                                    s.getQuantity(), s.getPrice()))
                            .toList(),
                    deal.hasPreorder(), deal.hasOnlyPreorder(),
                    deal.getId() == null ? null : expectedDates.get(deal.getId()),
                    deal.getPreorderShiftFrom(), deal.getPreorderShiftTo(),
                    deal.isOverpaid());
        }

        /**
         * Имя по номеру, когда номера может не быть вовсе, — ответственного
         * и клиента (у заказа с площадки пусты оба).
         *
         * <p><b>Проверка `null` до обращения к карте, а не после.</b>
         * {@code MemberService.namesOf} на пустом списке идентификаторов
         * возвращает {@code Map.of()}, а неизменяемые карты запрещают
         * {@code null}-ключи и проверяют это на каждом чтении: {@code get(null)}
         * бросает {@code NullPointerException}, а не отдаёт {@code null}, как
         * обычная {@code HashMap}. Значит выдача, в которой **у всех** сделок
         * ответственного нет, уходила пятисоткой — а пустой {@code managerId}
         * контракт допускает сам (сотрудника удалили, заказ с площадки
         * до принятия). Ровно тот же капкан, что уже был у
         * {@code EntryView.of} в лицевом счёте, и лечится он тем же:
         * проверкой ключа, а не выбором сорта пустой карты.
         */
        private static String nameOf(Long id, Map<Long, String> names) {
            return id == null ? null : names.get(id);
        }

        /**
         * Стадия сделки, когда её может не быть.
         *
         * <p>Проверка ключа до обращения к карте — по той же причине, что
         * и у {@link #nameOf}: у закрытых сделок стадий нет вовсе, и карта
         * тогда приезжает неизменяемой пустой, а та на {@code get(null)}
         * бросает {@code NullPointerException}. Идентификатор пуст
         * у несохранённой сделки.
         */
        private static String stageOf(Long dealId, Map<Long, String> stages) {
            return dealId == null ? null : stages.get(dealId);
        }
    }

    /**
     * @param title  наименование запчасти. Без него строка сделки — это номер,
     *               а выбирать по номеру, что вернуть, продавец не станет
     * @param number порядковый номер позиции — тот, которым её называют вслух
     *               (задача 0168). «Фара Toyota Camry 2007» на живом складе —
     *               сотня одинаковых строк, и в составе сделки их надо
     *               различать: по этому номеру кладовщик идёт к полке. Пусто,
     *               если карточку удалили, — строка сделки переживает запчасть
     * @param condition состояние позиции кодом («USED», «CONTRACT»; задача 0318),
     *                  слово ставит экран ({@code conditionTitle}) — как у строки
     *                  выдачи продавца. Сотня «Фара Toyota Camry 2007» на складе
     *                  различается как раз им, а пометка «(б/у)» из наименования
     *                  уходит (0315, 0316). Пусто у удалённой карточки и у позиции
     *                  без состояния
     * @param primaryOem основной номер производителя в виде хранения
     *                   («84140-12530»; задача 0327) — экран ставит его за словом
     *                   состояния. Только {@code is_primary}: кросс-номер — номер
     *                   другой детали, и вместо основного он назвал бы не ту
     *                   позицию. Пусто — основного нет или карточку удалили
     */
    public record ItemView(Long id, Long partId, Long number, String title,
                           PartCondition condition, String primaryOem, BigDecimal quantity,
                           BigDecimal price, BigDecimal discount, Long warehouseId,
                           DealItemStatus status, BigDecimal returnableQuantity) {

        static ItemView of(DealItem item, Map<Long, String> titles, Map<Long, Long> numbers,
                           Map<Long, PartCondition> conditions, Map<Long, String> primaryOems,
                           Map<Long, BigDecimal> returnable) {
            BigDecimal remaining = returnable.getOrDefault(item.getId(), BigDecimal.ZERO);
            DealItemStatus status = remaining != null && remaining.signum() > 0 ? DealItemStatus.ISSUED : item.getStatus();
            return new ItemView(item.getId(), item.getPartId(),
                    numbers.get(item.getPartId()),
                    titles.get(item.getPartId()), conditions.get(item.getPartId()),
                    primaryOems.get(item.getPartId()),
                    item.getQuantity(),
                    item.getPrice(), item.getDiscount(), item.getWarehouseId(), status, remaining);
        }
    }

    public record ReturnView(Long id, Long number, Long dealId, Long warehouseId,
                             ReturnStatus status, BigDecimal amount, String reason,
                             Instant createdAt) {

        static ReturnView of(DealReturn dealReturn) {
            return new ReturnView(dealReturn.getId(), dealReturn.getNumber(),
                    dealReturn.getDealId(), dealReturn.getWarehouseId(), dealReturn.getStatus(),
                    dealReturn.getAmount(), dealReturn.getReason(), dealReturn.getCreatedAt());
        }
    }

    public record PaymentView(Long id, Long dealId, BigDecimal amount,
                              PaymentDirection direction, Instant paidAt) {

        static PaymentView of(Payment payment) {
            return new PaymentView(payment.getId(), payment.getDealId(), payment.getAmount(),
                    payment.getDirection(), payment.getPaidAt());
        }
    }

    /**
     * @param authorName пусто — действие сделала система (робот повторной
     *                   доставки, накат) либо сотрудника удалили. «Автор 3»
     *                   вместо этого не говорит ничего
     */
    public record HistoryView(String eventType, String message, Long authorId,
                              String authorName, Instant createdAt) {

        static HistoryView of(DocumentEvent event, Map<Long, String> names) {
            return new HistoryView(event.getEventType(), event.getMessage(),
                    event.getAuthorId(),
                    event.getAuthorId() == null ? null : names.get(event.getAuthorId()),
                    event.getCreatedAt());
        }
    }
}
