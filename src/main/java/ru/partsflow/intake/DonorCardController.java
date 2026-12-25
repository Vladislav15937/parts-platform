package ru.partsflow.intake;

import com.fasterxml.jackson.annotation.JsonInclude;
import jakarta.validation.Valid;
import java.math.BigDecimal;
import ru.partsflow.platform.security.Permission;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import ru.partsflow.platform.security.CurrentUser;

/**
 * Карточка машины и её правка (задача 0364).
 *
 * <p>Читает тот же круг, что видит список машин и их затраты, — общим
 * правилом {@code /api/intake/**}; правит тот, кто заводит машину
 * ({@code intake.receive}, как у {@code POST /api/intake/donors}): ошибку
 * в годе исправляет тот, кто её сделал.
 */
@RestController
@RequestMapping("/api/intake")
public class DonorCardController {

    private final DonorEditService edits;
    private final DonorCostService costs;

    public DonorCardController(DonorEditService edits, DonorCostService costs) {
        this.edits = edits;
        this.costs = costs;
    }

    /** Карточка: плитка «N запчастей», строки машины словами и значения формы. */
    @GetMapping("/donors/{id}")
    public CardDetails card(@PathVariable long id) {
        var details = edits.detailsOf(id);
        return new CardDetails(details.card(), details.form(), purchaseCost(id), null);
    }

    /** Правка формой «карандаш»: те же поля, что при заведении. */
    @PutMapping("/donors/{id}")
    @PreAuthorize("hasAuthority('intake.receive')")
    public CardDetails update(@PathVariable long id,
                                              @Valid @RequestBody DonorEditService.DonorFields change) {
        var saved = edits.update(id, change, CurrentUser.memberId());
        return new CardDetails(saved.card(), saved.form(), purchaseCost(id), saved.renamed());
    }

    /** Руль, КПП и привод словами для выбора на форме машины. */
    @GetMapping("/donor-vocabulary")
    public DonorEditService.Vocabulary vocabulary() {
        return edits.vocabulary();
    }

    /**
     * Номер, который форма «Создание донора» подставит, — наибольший плюс
     * один (вписанные руками и пришедшие переносом последовательность
     * не двигают). Под тем же правом, что заведение: подставлять номер
     * тому, кто машину не заведёт, незачем.
     */
    @GetMapping("/donors/next-number")
    @PreAuthorize("hasAuthority('intake.receive')")
    public NextNumber nextNumber() {
        return new NextNumber(edits.nextNumber());
    }

    private BigDecimal purchaseCost(long id) {
        return CurrentUser.require().can(Permission.DONOR_COSTS) ? costs.purchaseTotal(id) : null;
    }

    public record CardDetails(DonorDirectory.Card card, DonorEditService.DonorFields form,
                              @JsonInclude(JsonInclude.Include.NON_NULL) BigDecimal purchaseCost,
                              @JsonInclude(JsonInclude.Include.NON_NULL) Integer renamed) {
    }

    public record NextNumber(long number) {
    }
}
