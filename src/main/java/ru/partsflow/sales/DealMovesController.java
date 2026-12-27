package ru.partsflow.sales;

import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/deals/{id}/moves")
@PreAuthorize("hasAuthority('deal.sell')")
public class DealMovesController {
    private final DealMoves moves;

    public DealMovesController(DealMoves moves) {
        this.moves = moves;
    }

    @GetMapping
    public DealMoves.State state(@PathVariable long id) {
        return moves.state(id);
    }

    @PostMapping
    public DealMoves.State request(@PathVariable long id) {
        return moves.request(id, false);
    }

    @PostMapping("/cancel")
    public DealMoves.State cancel(@PathVariable long id) {
        return moves.request(id, true);
    }
}
