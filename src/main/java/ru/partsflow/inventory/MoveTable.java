package ru.partsflow.inventory;

import java.io.IOException;
import java.io.Writer;
import java.math.BigDecimal;
import java.text.NumberFormat;
import java.util.List;
import java.util.function.LongFunction;
import java.util.Locale;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** CSV выбранной вкладки открытой накладной, в порядке экрана. */
final class MoveTable {
    private static final Pattern INVISIBLE = Pattern.compile("[\\p{Cc}\\p{Cf}]");
    private static final Pattern FORMULA = Pattern.compile("^[\\s\\p{Z}]*[=+@＝＋＠－-]");
    private static final Pattern USED_MARK = Pattern.compile("(?iuU)(?:^|\\s)\\(б/у\\)(?:$|\\s)");

    private MoveTable() { }

    static final int PAGE_SIZE = 256;

    record Line(long id, long number, String title, String condition, String primaryOem,
                BigDecimal qty, List<Long> dealNumbers) { }

    static void write(Writer out, LongFunction<List<Line>> load) throws IOException {
        var numbers = NumberFormat.getNumberInstance(Locale.forLanguageTag("ru-RU"));
        long after = 0;
        out.write('\uFEFF');
        row(out, "Номер", "Наименование", "Номер производителя", "Сделка", "Кол-во в документе");
        while (true) {
            List<Line> page = load.apply(after);
            for (Line line : page) {
                String deals = line.dealNumbers().stream().map(numbers::format).collect(Collectors.joining(", "));
                var condition = line.condition() == null ? null : PartCondition.valueOf(line.condition());
                // Номер производителя у таблицы в собственной колонке.
                String title = condition == PartCondition.USED && USED_MARK.matcher(line.title()).find()
                        ? line.title() : PartNaming.format(line.title(), condition, null);
                row(out, numbers.format(line.number()), title, line.primaryOem(),
                        deals.isEmpty() ? "—" : deals, numbers.format(line.qty()));
            }
            out.flush();
            if (page.size() < PAGE_SIZE) {
                return;
            }
            after = page.getLast().id();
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
