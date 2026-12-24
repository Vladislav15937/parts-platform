package ru.partsflow.inventory;

import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.partsflow.catalog.BazonFitsResolver;
import ru.partsflow.platform.audit.AuditJournal;
import ru.partsflow.shared.NotFound;

import java.util.List;
import java.util.Map;

/** Выбор у строки применимости. Отсутствие таблиц после отката 111 означает пустой выбор. */
@Service
public class ApplicabilitySelection {
    private final JdbcTemplate jdbc;
    private final AuditJournal journal;

    public ApplicabilitySelection(JdbcTemplate jdbc, AuditJournal journal) {
        this.jdbc = jdbc;
        this.journal = journal;
    }

    public record Selection(List<Long> bodyIds, List<Long> motorIds, BazonFitsResolver.Choices choices) { }

    private boolean available() {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT to_regclass('part_applicability_body') IS NOT NULL
                   AND to_regclass('part_applicability_motor') IS NOT NULL""", Boolean.class));
    }

    private List<Long> ids(String table, String column, long id) {
        return jdbc.queryForList("SELECT " + column + " FROM " + table
                + " WHERE applicability_id = ? ORDER BY " + column, Long.class, id);
    }

    @Transactional(readOnly = true)
    public Selection read(long id, Long modelId, Long generationId, String label, Integer from, Integer to) {
        boolean exists = available();
        List<Long> bodies = exists ? ids("part_applicability_body", "bazon_body_id", id) : List.of();
        List<Long> motors = exists ? ids("part_applicability_motor", "bazon_motor_id", id) : List.of();
        var choices = choices(new BazonFitsResolver.Row(modelId, generationId, label, from, to, bodies, motors));
        return new Selection(bodies, motors, choices);
    }

    private BazonFitsResolver.Choices choices(BazonFitsResolver.Row row) {
        return jdbc.execute((ConnectionCallback<BazonFitsResolver.Choices>) connection ->
                new BazonFitsResolver(connection).choices(row));
    }

    /** null в запросе сохраняет выбор; пустой массив снимает его. */
    @Transactional
    public void write(long partId, long id, List<Long> bodyIds, List<Long> motorIds) {
        writeSelection(partId, id, bodyIds, motorIds, true);
    }

    private void writeSelection(long partId, long id, List<Long> bodyIds, List<Long> motorIds, boolean confirm) {
        if (bodyIds == null && motorIds == null) {
            return;
        }
        if (!available()) {
            if ((bodyIds != null && !bodyIds.isEmpty()) || (motorIds != null && !motorIds.isEmpty())) {
                throw new IllegalArgumentException("Выбор кузовов и двигателей временно недоступен");
            }
            return;
        }
        var rows = jdbc.query("""
                SELECT a.model_id, a.generation_id, a.generation_label, a.year_from, a.year_to,
                       p.engine_matters FROM part_applicability a JOIN part p ON p.id = a.part_id
                 WHERE a.id = ? AND a.part_id = ? FOR UPDATE OF p, a""",
                (rs, i) -> new BazonFitsResolver.Row((Long) rs.getObject("model_id"),
                        (Long) rs.getObject("generation_id"), rs.getString("generation_label"),
                        (Integer) rs.getObject("year_from"), (Integer) rs.getObject("year_to")), id, partId);
        if (rows.isEmpty()) {
            throw NotFound.PART.error(partId);
        }
        if ((bodyIds != null && bodyIds.stream().anyMatch(java.util.Objects::isNull)) || (motorIds != null && motorIds.stream().anyMatch(java.util.Objects::isNull))) {
            throw new IllegalArgumentException("Выберите кузов и двигатель из справочника");
        }
        var row = rows.get(0);
        var before = read(id, row.modelId(), row.generationId(), row.label(), row.yearFrom(), row.yearTo());
        List<Long> bodies = bodyIds == null ? before.bodyIds() : bodyIds.stream().distinct().sorted().toList();
        List<Long> motors = motorIds == null ? before.motorIds() : motorIds.stream().distinct().sorted().toList();
        var options = choices(new BazonFitsResolver.Row(row.modelId(), row.generationId(), row.label(),
                row.yearFrom(), row.yearTo(), bodies, motors));
        validate(bodies, options.bodies(), "catalog.bazon_body", "Кузов", "выбранному поколению");
        validate(motors, options.motors(), "catalog.bazon_motor", "Двигатель", "выбранным кузовам или поколению");
        if (!Boolean.TRUE.equals(jdbc.queryForObject("SELECT engine_matters FROM part WHERE id = ?",
                Boolean.class, partId))) {
            motors = List.of();
        }
        if (before.bodyIds().equals(bodies) && before.motorIds().equals(motors)) {
            return;
        }
        replace("part_applicability_body", "bazon_body_id", id, bodies);
        replace("part_applicability_motor", "bazon_motor_id", id, motors);
        if (confirm) {
            // Это ручной выбор, как прежнее добавление машины из карточки:
            // смена донора и повторный разбор не должны снять подтверждённую применимость.
            jdbc.update("UPDATE part_applicability SET is_verified = true WHERE id = ? AND NOT is_verified", id);
        }
        // Подписи храним в журнале снимком: переименование справочника историю не изменит.
        journal.changed("part_applicability", id,
                snapshot(partId, before.bodyIds(), before.motorIds()), snapshot(partId, bodies, motors));
    }

    private void validate(List<Long> ids, List<BazonFitsResolver.Option> options, String table,
                          String kind, String target) {
        for (Long id : ids) {
            if (options.stream().noneMatch(option -> option.id() == id)) {
                List<String> names = jdbc.queryForList("SELECT coalesce(name, 'Без названия') FROM " + table
                        + " WHERE id = ?", String.class, id);
                if (names.isEmpty()) {
                    throw NotFound.VEHICLE_RECORD.error(id);
                }
                throw new IllegalArgumentException(kind + " «" + names.get(0) + "» не относится к " + target);
            }
        }
    }

    private Map<String, ?> snapshot(long partId, List<Long> bodies, List<Long> motors) {
        return Map.of("part_id", partId, "bodies", names("catalog.bazon_body", bodies),
                "motors", names("catalog.bazon_motor", motors));
    }

    private String names(String table, List<Long> ids) {
        if (ids.isEmpty()) {
            return "не выбраны";
        }
        return String.join(", ", jdbc.queryForList("SELECT coalesce(name, 'Без названия') FROM " + table
                + " WHERE id IN (" + String.join(",", ids.stream().map(String::valueOf).toList())
                + ") ORDER BY name", String.class));
    }

    private void replace(String table, String column, long id, List<Long> ids) {
        jdbc.update("DELETE FROM " + table + " WHERE applicability_id = ?", id);
        for (Long value : ids) {
            jdbc.update("INSERT INTO " + table + " (applicability_id, " + column + ") VALUES (?, ?)", id, value);
        }
    }

    @Transactional
    public void clearMotors(long partId) {
        if (!available()) {
            return;
        }
        List<Long> rows = jdbc.queryForList("SELECT id FROM part_applicability WHERE part_id = ?",
                Long.class, partId);
        for (Long id : rows) {
            writeSelection(partId, id, null, List.of(), false);
        }
    }
}
