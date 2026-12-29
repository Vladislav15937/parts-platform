package ru.partsflow.intake;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import ru.partsflow.inventory.LateralSide;
import ru.partsflow.inventory.LongitudinalSide;
import ru.partsflow.inventory.Part;
import ru.partsflow.inventory.QualityGrade;
import ru.partsflow.inventory.VerticalSide;
import ru.partsflow.platform.security.CurrentUser;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/**
 * REST приёмки. Арендатор берётся из контекста (см. {@code TenantFilter}),
 * в путях и телах его нет — иначе рано или поздно кто-то подставит чужой.
 *
 * <p>Приёмка партией, а не по одной детали: с одного донора снимают десятки
 * позиций подряд, и телефон в ангаре теряет связь между запросами. Один запрос
 * на партию — это одна повторяемая операция вместо тридцати незавершённых.
 */
@RestController
@RequestMapping("/api/intake")
public class IntakeController {

    /**
     * Заводит ожидаемый товар и двигает ожидаемую дату только владелец
     * (решение владельца продукта 30.09.2026): предзаказ по контейнеру в
     * пути — кабинетная работа и обещание покупателю, а не приёмка стоя у
     * стеллажа. С задачи 0044 это своё право «Ожидаемые позиции поставки»:
     * при переносе его не получила ни одна роль, раздаёт его владелец.
     * Остальные пути приёмки — право «Принимать товар» ({@code intake.receive}),
     * до 0044 их закрывал от «Просмотра» общий запрет по методам
     * в {@code SecurityConfig}.
     */
    private static final String EXPECTS = "hasAuthority('supply.expected')";

    private final IntakeService intake;
    private final IntakeReferenceService reference;
    private final DonorCostService costs;
    private final DonorDirectory donorDirectory;
    private final SupplySummaryService supplySummary;

    public IntakeController(IntakeService intake, IntakeReferenceService reference,
                            DonorCostService costs,
                            DonorDirectory donorDirectory,
                            SupplySummaryService supplySummary) {
        this.intake = intake;
        this.reference = reference;
        this.costs = costs;
        this.donorDirectory = donorDirectory;
        this.supplySummary = supplySummary;
    }

    /**
     * Справочники для работы без связи: склады с ячейками, поставки, машины
     * в разборе, наименования для подсказок.
     *
     * <p>Один запрос, а не пять: телефон забирает это перед выходом к стеллажам,
     * и пять запросов по плохой связи означают пять шансов оборваться и пять
     * частично заполненных кэшей, из которых непонятно, можно ли работать.
     */
    @GetMapping("/reference")
    public IntakeReferenceService.Reference reference() {
        return reference.load();
    }

    // ---------- поставки ----------

    @PostMapping("/supplies")
    @PreAuthorize("hasAuthority('intake.receive')")
    public ResponseEntity<SupplyView> registerSupply(@Valid @RequestBody SupplyRequest request) {
        Supply supply = intake.registerSupply(
                request.kind(), request.number(), request.supplierName(), request.note(),
                CurrentUser.memberId());
        return ResponseEntity.status(HttpStatus.CREATED).body(SupplyView.of(supply));
    }

    /**
     * Позиции, заведённые по ожидаемой поставке: что обещано, сколько уже
     * принято и сколько отложено под клиентов.
     */
    @GetMapping("/supplies/{id}/expected-parts")
    @PreAuthorize(EXPECTS)
    public List<IntakeService.ExpectedPart> expectedParts(@PathVariable Long id) {
        return intake.expectedPartsOf(id);
    }

    /**
     * Заводит товар, которого ещё нет на складе: вид детали, машина, цена,
     * количество. Остальное — после прихода, приёмкой.
     */
    @PostMapping("/supplies/{id}/expected-parts")
    @PreAuthorize(EXPECTS)
    public ResponseEntity<List<IntakeService.ExpectedPart>> addExpectedPart(
            @PathVariable Long id, @Valid @RequestBody ExpectedPartRequest request) {
        try {
            intake.registerExpectedPart(id, request.rawName(), request.donorId(),
                    request.quantity(), request.price(), request.condition(),
                    CurrentUser.memberId(), request.requestId());
        } catch (org.springframework.dao.DataIntegrityViolationException conflict) {
            // Одновременный повтор: первый запрос успел вставить позицию,
            // второй упёрся в part_client_request_uk. Заведение при этом
            // прошло, и человеку нужен его результат, а не поломка сервера.
            if (intake.replayExpectedAfterConflict(id, request.requestId()) == null) {
                throw conflict;
            }
        }
        // Отвечает весь список поставки, а не одну строку: экран после
        // заведения показывает его целиком, и второй запрос был бы ожиданием
        // ровно в тот момент, когда владелец набирает следующую позицию.
        return ResponseEntity.status(HttpStatus.CREATED).body(intake.expectedPartsOf(id));
    }

    /**
     * Ожидаемая дата поставки. Сдвигает срок резерва предзаказов и оставляет
     * продавцам пометку на сделках.
     */
    @PutMapping("/supplies/{id}/expected-on")
    @PreAuthorize(EXPECTS)
    public SupplyView setExpectedOn(@PathVariable Long id,
                                    @Valid @RequestBody ExpectedOnRequest request) {
        return SupplyView.of(intake.setExpectedOn(id, request.expectedOn(), CurrentUser.memberId()));
    }

    @PostMapping("/supplies/{id}/arrived")
    @PreAuthorize("hasAuthority('intake.receive')")
    public SupplyView markArrived(@PathVariable Long id,
                                  @RequestParam(required = false) LocalDate on) {
        return SupplyView.of(intake.markSupplyArrived(id, on));
    }

    // ---------- доноры ----------

    @PostMapping("/donors")
    @PreAuthorize("hasAuthority('intake.receive')")
    public ResponseEntity<DonorView> registerDonor(@Valid @RequestBody DonorRequest request) {
        // «Стоимость» — запись в журнал затрат, а его ведёт право «Записывать
        // затраты по машине»; заводить машину может и тот, у кого его нет.
        // Без этой проверки форма стала бы вторым входом в журнал затрат
        // мимо права, которым закрыт первый (POST /donors/{id}/costs).
        if (request.cost() != null
                && !CurrentUser.require().can(ru.partsflow.platform.security.Permission.DONOR_COSTS)) {
            throw new ru.partsflow.platform.security.RightsRefusal(
                    "Стоимость машины записывается в её затраты, а записывать затраты"
                            + " у вас нет права — оставьте «Стоимость» пустой");
        }
        Donor donor = new Donor(request.brandId());
        donor.setModelId(request.modelId());
        donor.setGenerationId(request.generationId());
        donor.setModificationId(request.modificationId());
        donor.setVin(request.vin());
        donor.setYear(request.year());
        donor.setColor(request.color());
        donor.setColorCode(request.colorCode());
        donor.setBodyCode(request.bodyCode());
        donor.setEngineCode(request.engineCode());
        donor.setMileageKm(request.mileageKm());
        donor.setSteering(request.steering());
        donor.setDriveType(request.driveType());
        donor.setTransmissionType(request.transmissionType());
        donor.setTransmissionModel(request.transmissionModel());
        donor.setEquipmentCode(request.equipmentCode());
        donor.setNote(request.note());
        donor.setNumber(request.number());
        donor.setRestyling(request.restyling());
        donor.setClientDescription(request.clientDescription());
        donor.setVideoUrl(request.videoUrl());
        donor.setStatusId(request.statusId());

        Donor saved = intake.registerDonor(donor, request.supplyId(), request.cost(), request.restylingContext(),
                CurrentUser.memberId());
        return ResponseEntity.status(HttpStatus.CREATED).body(DonorView.of(saved));
    }

    /**
     * Все машины, включая ещё не поставленные в разбор.
     *
     * <p>Справочник приёмки отдаёт только те, что в разборе, — и правильно
     * делает. Но заведённая машина должна быть видна тому, кто её завёл:
     * иначе она пропадает из системы до тех пор, пока кто-то не догадается
     * поставить её в разбор запросом к API.
     */
    @GetMapping("/donors")
    public List<DonorDirectory.Entry> donors() {
        return donorDirectory.all();
    }

    /**
     * Затраты по машине: сколько в неё вложено и из чего это сложилось.
     *
     * <p>Отсюда считает отчёт окупаемости. Пока писать сюда было нечем,
     * он честно показывал «вложено 0 ₽» — ему нечего было читать.
     */
    @GetMapping("/donors/{id}/costs")
    public List<DonorCostService.Cost> costs(@PathVariable Long id) {
        return costs.of(id);
    }

    @PostMapping("/donors/{id}/costs")
    @PreAuthorize("hasAuthority('donor.costs')")
    public List<DonorCostService.Cost> addCost(@PathVariable Long id,
                                               @Valid @RequestBody CostRequest request) {
        return costs.add(id, request.type(), request.amount(), request.incurredOn(),
                request.note(), CurrentUser.memberId());
    }

    @DeleteMapping("/donors/{id}/costs/{costId}")
    @PreAuthorize("hasAuthority('donor.costs')")
    public List<DonorCostService.Cost> removeCost(@PathVariable Long id,
                                                  @PathVariable Long costId) {
        return costs.remove(id, costId);
    }

    /** @param incurredOn пусто — сегодня */
    public record CostRequest(@jakarta.validation.constraints.NotBlank String type,
                              @jakarta.validation.constraints.NotNull java.math.BigDecimal amount,
                              java.time.LocalDate incurredOn,
                              String note) {
    }

    /** Локация в логистической цепочке. Стадию разбора не двигает. */
    @PostMapping("/donors/{id}/location")
    @PreAuthorize("hasAuthority('intake.receive')")
    public DonorView moveDonor(@PathVariable Long id, @RequestParam String location) {
        return DonorView.of(intake.moveDonor(id, location));
    }

    @PostMapping("/donors/{id}/dismantling")
    @PreAuthorize("hasAuthority('intake.receive')")
    public DonorView startDismantling(@PathVariable Long id) {
        return DonorView.of(intake.startDismantling(id));
    }

    // ---------- приёмка деталей ----------

    @PostMapping("/receipts")
    @PreAuthorize("hasAuthority('intake.receive')")
    public ResponseEntity<ReceiptView> receive(@Valid @RequestBody ReceiptRequest request) {
        List<IntakeService.ItemRequest> items = request.items().stream()
                .map(ItemRequest::toService)
                .toList();

        IntakeService.Receipt receipt;
        try {
            receipt = intake.receive(
                    request.warehouseId(), request.supplyId(), request.donorId(),
                    items, CurrentUser.memberId(), request.requestId());
        } catch (org.springframework.dao.DataIntegrityViolationException conflict) {
            // Одновременный повтор: первый запрос успел вставить документ,
            // второй упёрся в уникальный ключ. Приёмка при этом прошла,
            // и очередь ждёт результат — иначе она уведёт запись
            // в «требует внимания», а приёмщик заведёт деталь второй раз.
            IntakeService.Receipt done = intake.replayAfterConflict(request.requestId());
            if (done == null) {
                throw conflict;
            }
            receipt = done;
        }

        return ResponseEntity.status(HttpStatus.CREATED).body(ReceiptView.of(receipt));
    }

    /**
     * Машины, пришедшие этой партией.
     *
     * <p>Отдаёт тот же список, что и экран машин, а не {@code DonorView}:
     * тот несёт внутренний код, которого владелец никогда не видел.
     */
    @GetMapping("/supplies/{id}/donors")
    public List<DonorDirectory.Entry> donorsOfSupply(@PathVariable Long id) {
        return donorDirectory.ofSupply(id);
    }

    /**
     * Итоги поставки: поступления по статусам, товары штуками, машины
     * и их затраты (задача 0375). Читает тот же круг, что видит список
     * машин партии и их затраты, — общим правилом {@code /api/intake/**}.
     */
    @GetMapping("/supplies/{id}/summary")
    public SupplySummaryService.Summary supplySummary(@PathVariable Long id) {
        return supplySummary.of(id);
    }

    // ---------- запросы ----------

    /**
     * @param note описание — окно «Новая поставка» документа поступления
     *             (задача 0360: «Название» и «Описание»); необязательно
     */
    public record SupplyRequest(Supply.SupplyKind kind,
                                @NotBlank String number,
                                String supplierName,
                                String note) {
    }

    /**
     * @param rawName вид детали — написание, как у приёмки
     * @param donorId машина; необязательна (ответ владельца 9 октября 2026:
     *                контрактные агрегаты возят партиями без машин) — заголовок
     *                тогда собирается из одного вида детали
     * @param condition состояние кодом ({@code USED}, {@code CONTRACT}…); пусто
     *                  или нет ключа — «Не указано», позиция заводится без
     *                  состояния (задача 0322, решение владельца 18.10.2026).
     *                  Строкой, а не перечислением: незнакомое слово отбивается
     *                  словами сервиса, а не «Запрос не разобран»
     * @param requestId ключ запроса: форма заводит его на каждую новую
     *                  позицию и не меняет при повторе (задача 0170)
     */
    public record ExpectedPartRequest(@NotBlank String rawName,
                                      Long donorId,
                                      @NotNull @Positive BigDecimal quantity,
                                      /* Необязательна, пусто — 0 (задача 0362, ответ владельца
                                         19.10.2026 «как у Bazon»: цену ставят позже). */
                                      @PositiveOrZero BigDecimal price,
                                      String condition,
                                      String requestId) {
    }

    public record ExpectedOnRequest(@NotNull LocalDate expectedOn) {
    }

    public record DonorRequest(@NotNull Long brandId,
                               Long modelId,
                               Long generationId,
                               Long modificationId,
                               String vin,
                               Short year,
                               String color,
                               String colorCode,
                               /* Как написано в документах: «ACV40», «2AZ-FE».
                                  По ним подбирают деталь по телефону, и они
                                  же уходят в прайс отдельными тегами. */
                               String bodyCode,
                               String engineCode,
                               Integer mileageKm,
                               Donor.Steering steering,
                               Donor.DriveType driveType,
                               Donor.TransmissionType transmissionType,
                               String transmissionModel,
                               /* Комплектация машины: «500000», «G». Колонка была,
                                  а заполнить её заводя машину было нечем (задача 0364):
                                  поле молча отбрасывалось, и позиции наследовали пустоту. */
                               String equipmentCode,
                               String note,
                               Long supplyId,
                               /* Задача 0364: пусто — сервер выдаёт следующий
                                  за наибольшим; вписанный — если свободен. */
                               Long number,
                               String restyling,
                               RestylingContext restylingContext,
                               String clientDescription,
                               String videoUrl,
                               Long statusId,
                               /* «Стоимость» формы: закупка в журнал затрат машины
                                  (ответ владельца 31.10.2026, задача 0364). Пусто — нет. */
                               BigDecimal cost) {
    }

    public record ReceiptRequest(
            // Склад обязателен: без него приход некуда положить, а остаток
            // по складам — то, на что продавец смотрит в первую очередь.
            @NotNull Long warehouseId,
            Long supplyId,
            /* Донор необязателен: контрактные детали приходят контейнером напрямую. */
            Long donorId,
            @NotEmpty List<@Valid ItemRequest> items,
            /* Ключ запроса от клиента: повтор офлайн-очереди не должен создать
               вторую партию. Генерируется при постановке в очередь и не меняется
               при повторах. */
            @NotBlank String requestId) {
    }

    /**
     * Позиция приёмки. Наименования карточки здесь нет намеренно — его собирает
     * {@code PartTitleGenerator} из вида детали, машины и сторон.
     */
    public record ItemRequest(@NotBlank String rawName,
                              BigDecimal quantity,
                              /* Необязательна, пусто — 0 (задача 0362): разборщики сначала
                                 размечают, что снимать, а цену ставят позже. Отрицательная —
                                 отказ словами, а не «items[0].price: должно быть больше 0». */
                              @PositiveOrZero BigDecimal price,
                              BigDecimal costPrice,
                              Long cellId,
                              LateralSide sideLr,
                              LongitudinalSide sideFr,
                              VerticalSide sideUd,
                              /* Состояние кодом. Строкой, а не перечислением (задача
                                 0326): пустое из выбора «Не указано» Jackson
                                 в перечисление не переводит, а незнакомое слово
                                 уходило «Запрос не разобран» вместо слов. Пусто —
                                 у новой позиции умолчание «б/у», у принимаемой
                                 ожидаемой — «не трогать». */
                              String condition,
                              QualityGrade qualityGrade,
                              String manufacturer,
                              String oemNumber,
                              String marking,
                              String note,
                              /* «Комментарий (для клиентов)» — выводится в объявлении (0362). */
                              String description,
                              String color,
                              /* Кросс-номера через запятую; основной номер — в oemNumber (0362). */
                              String crossNumbers,
                              /* Принять заведённую заранее (ожидаемую) позицию, а не
                                 создавать новую. Пусто — обычная приёмка. */
                              Long partId,
                              /* Машина из общего справочника (задача 0377): ссылки на марку,
                                 модель, кузов, двигатель. Необязательна; согласованность
                                 проверяет сервис до записи. */
                              ru.partsflow.catalog.BazonVehicles.Selection bazonVehicle) {

        IntakeService.ItemRequest toService() {
            return new IntakeService.ItemRequest(
                    rawName,
                    quantity == null ? BigDecimal.ONE : quantity,
                    price, costPrice, cellId,
                    sideLr, sideFr, sideUd, IntakeService.conditionOf(condition), qualityGrade,
                    manufacturer, oemNumber, marking, note, description, color, crossNumbers, partId, bazonVehicle);
        }
    }

    // ---------- ответы ----------

    public record SupplyView(Long id, Supply.SupplyKind kind, String number,
                             Supply.SupplyStatus status, LocalDate arrivedOn,
                             LocalDate expectedOn) {

        static SupplyView of(Supply supply) {
            return new SupplyView(supply.getId(), supply.getKind(), supply.getNumber(),
                    supply.getStatus(), supply.getArrivedOn(), supply.getExpectedOn());
        }
    }

    /**
     * @param number номер донора — им машину зовут на экранах; внутренний
     *               {@code public_code} наружу не отдаётся (задача 0364, п. 6):
     *               «Машина заведена: 7584A8FEAE3D» владелец прочитать не мог
     */
    public record DonorView(Long id, Long number, Donor.DonorStatus status,
                            String location, Long supplyId) {

        static DonorView of(Donor donor) {
            return new DonorView(donor.getId(), donor.getNumber(), donor.getStatus(),
                    donor.getLocation(), donor.getSupplyId());
        }
    }

    /**
     * @param deleted поступление этой партии с тех пор удалено (задача 0367):
     *                повтор офлайн-очереди получает ответ первого раза и не
     *                заводит партию заново, но и не делает вид, что она на складе
     */
    public record ReceiptView(Long documentId, Long documentNumber, List<PartView> parts,
                              boolean deleted) {

        static ReceiptView of(IntakeService.Receipt receipt) {
            return new ReceiptView(
                    receipt.document().getId(),
                    receipt.document().getNumber(),
                    receipt.parts().stream().map(PartView::of).toList(),
                    receipt.document().isDeleted());
        }
    }

    /**
     * Ответ намеренно несёт собранный заголовок и признак сопоставления:
     * приёмщик должен видеть, что система поняла из его написания, и что
     * наименование ушло в нераспознанные.
     */
    public record PartView(Long id, String publicCode, String title, BigDecimal price,
                           boolean nameMatched) {

        static PartView of(Part part) {
            return new PartView(part.getId(), part.getPublicCode(), part.getTitle(),
                    part.getPrice(), part.getCategoryId() != null);
        }
    }
}
