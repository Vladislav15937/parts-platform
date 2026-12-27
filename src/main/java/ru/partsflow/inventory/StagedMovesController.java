package ru.partsflow.inventory;

import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import org.springframework.http.ContentDisposition;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;

@RestController
@RequestMapping("/api/stock/transfers")
@PreAuthorize("hasAuthority('stock.move')")
public class StagedMovesController {
    private final StagedMoves moves;

    public StagedMovesController(StagedMoves moves) {
        this.moves = moves;
    }

    @GetMapping("/queue")
    public List<StagedMoves.QueueRow> queue() { return moves.queue(); }

    @GetMapping
    public List<StagedMoves.Header> list() { return moves.list(); }

    @GetMapping("/{id}")
    public StagedMoves.Detail detail(@PathVariable long id) { return moves.detail(id); }

    // Аннотация метода замещает право класса. Общее право на CSV
    // проверяет контроллер, доступ к накладной — StagedMoves.detail.
    @GetMapping("/{id}/export")
    @PreAuthorize(TableExport.ALLOWED)
    public void export(@PathVariable long id, @RequestParam boolean wheels,
                       HttpServletResponse response) throws IOException {
        var detail = moves.detail(id);
        String filename = "Перемещение-" + detail.header().number()
                + (wheels ? "-колёса.csv" : "-запчасти.csv");
        response.setContentType("text/csv");
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setHeader("Content-Disposition", ContentDisposition.attachment()
                .filename(filename, StandardCharsets.UTF_8).build().toString());
        MoveTable.write(response.getWriter(), detail, wheels);
    }

    @PostMapping
    public StagedMoves.Result create(@Valid @RequestBody StagedMoves.Create input) { return moves.create(input); }

    @PostMapping("/{id}/ready")
    public StagedMoves.Result ready(@PathVariable long id) { return moves.advance(id,"READY"); }

    @PostMapping("/{id}/send")
    public StagedMoves.Result send(@PathVariable long id) { return moves.advance(id,"IN_TRANSIT"); }

    @PostMapping("/{id}/receive")
    public StagedMoves.Result receive(@PathVariable long id) { return moves.advance(id,"DONE"); }

    @PostMapping("/{id}/cancel")
    public StagedMoves.Result cancel(@PathVariable long id) { return moves.advance(id,"CANCELLED"); }
}
