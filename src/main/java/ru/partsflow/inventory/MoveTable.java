package ru.partsflow.inventory;

import java.io.IOException;
import java.io.Writer;
import java.text.NumberFormat;
import java.util.Locale;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** CSV выбранной вкладки открытой накладной, в порядке экрана. */
final class MoveTable {
    private static final Pattern INVISIBLE = Pattern.compile("[\\p{Cc}\\p{Cf}]");
    private static final Pattern FORMULA = Pattern.compile("^[\\s\\p{Z}]*[=+@＝＋＠－-]");
    private static final Pattern USED_MARK = Pattern.compile("(?iuU)(?:^|\\s)\\(б/у\\)(?:$|\\s)");

    private MoveTable() { }

    static void write(Writer out, StagedMoves.Detail detail, boolean wheels) throws IOException {
        var numbers = NumberFormat.getNumberInstance(Locale.forLanguageTag("ru-RU"));
        out.write('\uFEFF');
        row(out, "Номер", "Наименование", "Номер производителя", "Сделка", "Кол-во в документе");
        for (var line : detail.lines()) {
            if (line.wheel() != wheels) {
                continue;
            }
            String deals = detail.requests().stream()
                    .filter(r -> r.partId() == line.partId())
                    .map(r -> numbers.format(r.dealNumber()))
                    .collect(Collectors.joining(", "));
            var condition = line.condition() == null ? null : PartCondition.valueOf(line.condition());
            String title = condition == PartCondition.USED && USED_MARK.matcher(line.title()).find()
                    ? line.title() : PartCondition.named(line.title(), condition);
            row(out, numbers.format(line.number()), title, line.primaryOem(),
                    deals.isEmpty() ? "—" : deals, numbers.format(line.qty()));
        }
    }

    private static void row(Writer out, String... values) throws IOException {
        for (int i = 0; i < values.length; i++) {
            if (i > 0) {
                out.write(';');
            }
            out.write(csvCell(values[i]));
        }
        out.write("\r\n");
    }

    // Кавычки защищают разделитель, но табличный редактор может выполнить
    // формулу даже в кавычках. Защищаем и начало после пробелов.
    static String csvCell(String value) {
        String clean = value == null ? "" : INVISIBLE.matcher(value).replaceAll(" ");
        String safe = FORMULA.matcher(clean).find() ? "'" + clean : clean;
        return "\"" + safe.replace("\"", "\"\"") + "\"";
    }
}
