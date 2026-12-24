package ru.partsflow.intake;

import liquibase.Contexts;
import liquibase.LabelExpression;
import liquibase.Liquibase;
import liquibase.database.DatabaseFactory;
import liquibase.database.jvm.JdbcConnection;
import liquibase.resource.ClassLoaderResourceAccessor;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import ru.partsflow.support.PostgresTestBase;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class DonorLegacyStatusBackfillTest extends PostgresTestBase {

    private static final String SCHEMA = "t_003880";
    private static final String EMPTY_SCHEMA = "t_003881";
    private static final String CHANGESET = "tenant-115-donor-legacy-status-backfill";

    @BeforeAll
    static void provision() {
        provisionTenants(SCHEMA, EMPTY_SCHEMA);
    }

    @Test
    void restoresLegacyStatusesWithoutReplacingClientChoicesAndRollsBackPrecisely() throws Exception {
        int count = rollbackCount(SCHEMA, CHANGESET);
        rollback(SCHEMA, count);
        List<Long> donors = new ArrayList<>();
        List<String> snapshots;
        long moscow;
        long clientChoice;
        try (Connection c = connection(SCHEMA)) {
            moscow = insert(c, "INSERT INTO donor_status(name, sort_order) VALUES ('В МОСКВЕ', 20) RETURNING id");
            clientChoice = insert(c, "INSERT INTO donor_status(name, sort_order) VALUES ('Проверена', 19) RETURNING id");
            donors.add(donor(c, "101", "В Японии", "PURCHASED", "Куплена"));
            donors.add(donor(c, "102", "в японии ", "DISMANTLED", "Разобрана"));
            donors.add(donor(c, "103", " В Москве ", "DISMANTLING", "В разборе"));
            donors.add(donor(c, "104", "  ", "WRITTEN_OFF", "Списана"));
            donors.add(donor(c, "105", null, "PURCHASED", "Куплена"));
            donors.add(donor(c, "106", "В Японии", "PURCHASED", "Проверена"));
            donors.add(donor(c, "107", "В Японии", "PURCHASED", null));
            donors.add(donor(c, null, "Своя площадка", "PURCHASED", "Куплена"));
            donors.add(donor(c, "108", "На судне", "WRITTEN_OFF", "Списана"));
            donors.add(donor(c, "109", "В МОСКВЕ", "DISMANTLED", "В МОСКВЕ"));
            // Созданное только ради уже исправленной машины тоже должно уйти при откате.
            donors.add(donor(c, "110", "В Находке", "PURCHASED", "Проверена"));
            snapshots = snapshots(c);
            c.commit();
        }

        update(SCHEMA);
        try (Connection c = connection(SCHEMA)) {
            assertThat(statuses(c)).as("старый перенос стал статусом, выбор клиента и пустое сохранены")
                    .containsExactly("В Японии", "В Японии", "В МОСКВЕ", "Списана", "Куплена",
                            "Проверена", null, "Куплена", "На судне", "В МОСКВЕ", "Проверена");
            assertThat(names(c)).as("регистр и пробелы не заводят дублей; новые — по первому donor.id")
                    .containsExactly("Куплена", "В разборе", "Разобрана", "Списана", "Проверена",
                            "В МОСКВЕ", "В Японии", "На судне", "В Находке");
            assertThat(text(c, "SELECT status_id FROM donor WHERE id = " + donors.get(2)))
                    .as("прежний пункт списка переиспользован").isEqualTo(Long.toString(moscow));
            assertThat(snapshots(c)).as("номер, место, состояние приёмки и прочие поля не меняются")
                    .isEqualTo(snapshots);
        }

        update(SCHEMA);
        // Повтор тела (а не только no-op Liquibase) не размножает след и не меняет исправленное.
        try (Connection c = connection(SCHEMA); Statement s = c.createStatement()) {
            s.executeUpdate("UPDATE donor SET status_id = " + clientChoice + " WHERE id = " + donors.get(0));
            c.commit();
        }
        replayBody(SCHEMA);
        try (Connection c = connection(SCHEMA)) {
            assertThat(text(c, "SELECT status_id FROM donor WHERE id = " + donors.get(0)))
                    .as("повтор не отменяет правку после наката").isEqualTo(Long.toString(clientChoice));
            assertThat(names(c)).hasSize(9);
        }

        // Исходный пункт приёмки может быть удалён после переноса всех его машин.
        // Откат обязан вернуть его, иначе статус молча останется чужим или пустым.
        try (Connection c = connection(SCHEMA); Statement s = c.createStatement()) {
            s.executeUpdate("UPDATE donor SET status_id = NULL WHERE id = " + donors.get(3));
            s.executeUpdate("DELETE FROM donor_status WHERE name = 'Списана'");
            s.executeUpdate("UPDATE donor SET status_id = (SELECT id FROM donor_status WHERE name = 'В Японии') WHERE id = " + donors.get(7));
            // Новый пункт клиент успел переименовать — откат его не удаляет.
            s.executeUpdate("UPDATE donor_status SET name = 'В порту' WHERE name = 'В Находке'");
            c.commit();
        }
        rollback(SCHEMA, count);
        try (Connection c = connection(SCHEMA)) {
            assertThat(statuses(c)).as("откат возвращает только свои изменения; правки человека остаются")
                    .containsExactly("Проверена", "Разобрана", "В разборе", null, "Куплена",
                            "Проверена", null, "В Японии", "Списана", "В МОСКВЕ", "Проверена");
            assertThat(names(c)).contains("В МОСКВЕ", "Проверена", "В порту", "Списана", "В Японии")
                    .doesNotContain("На судне");
            assertThat(snapshots(c)).isEqualTo(snapshots);
            assertThat(text(c, "SELECT to_regclass('" + SCHEMA + ".donor_legacy_status_restore')"))
                    .as("откат снял и технический след").isNull();
        }
        update(SCHEMA);
        update(SCHEMA);
        try (Connection c = connection(SCHEMA)) {
            assertThat(statuses(c)).containsExactly("Проверена", "В Японии", "В МОСКВЕ", null, "Куплена",
                    "Проверена", null, "В Японии", "На судне", "В МОСКВЕ", "Проверена");
        }
    }

    @Test
    void emptyTenantIsSafeAndExistingNumberBackfillStillKeepsBazonNumbers() throws Exception {
        int count = rollbackCount(EMPTY_SCHEMA, "tenant-108-donor-number");
        rollback(EMPTY_SCHEMA, count);
        try (Connection c = connection(EMPTY_SCHEMA)) {
            insert(c, "INSERT INTO donor(legacy_code, location, status) VALUES ('077', 'В Японии', 'DISMANTLED') RETURNING id");
            insert(c, "INSERT INTO donor(legacy_code, location, status) VALUES ('77', 'В Японии', 'DISMANTLED') RETURNING id");
            insert(c, "INSERT INTO donor(legacy_code, status) VALUES ('A12', 'PURCHASED') RETURNING id");
            c.commit();
        }
        update(EMPTY_SCHEMA);
        try (Connection c = connection(EMPTY_SCHEMA)) {
            assertThat(texts(c, "SELECT number::text FROM donor ORDER BY id"))
                    .as("108 сохраняет номер Bazon; совпавший и нечисловой получают следующие")
                    .containsExactly("77", "78", "79");
            assertThat(statuses(c)).containsExactly("В Японии", "В Японии", "Куплена");
            assertThat(texts(c, "SELECT legacy_code FROM donor ORDER BY id")).containsExactly("077", "77", "A12");
            try (Statement s = c.createStatement()) {
                s.executeUpdate("DELETE FROM donor");
            }
            c.commit();
        }
        int ownCount = rollbackCount(EMPTY_SCHEMA, CHANGESET);
        rollback(EMPTY_SCHEMA, ownCount);
        update(EMPTY_SCHEMA);
        update(EMPTY_SCHEMA);
        try (Connection c = connection(EMPTY_SCHEMA)) {
            assertThat(text(c, "SELECT count(*) FROM donor")).isEqualTo("0");
            assertThat(text(c, "SELECT count(*) FROM donor_legacy_status_restore")).isEqualTo("0");
        }
    }

    private static long donor(Connection c, String legacy, String location, String stage, String selected) throws SQLException {
        try (var s = c.prepareStatement("""
                INSERT INTO donor(legacy_code, location, status, status_id)
                VALUES (?, ?, ?, (SELECT id FROM donor_status WHERE name = ?)) RETURNING id
                """)) {
            s.setString(1, legacy);
            s.setString(2, location);
            s.setString(3, stage);
            s.setString(4, selected);
            try (ResultSet r = s.executeQuery()) {
                r.next();
                return r.getLong(1);
            }
        }
    }

    private static List<String> statuses(Connection c) throws SQLException {
        return texts(c, "SELECT s.name FROM donor d LEFT JOIN donor_status s ON s.id = d.status_id ORDER BY d.id");
    }

    private static List<String> names(Connection c) throws SQLException {
        return texts(c, "SELECT name FROM donor_status ORDER BY sort_order, id");
    }

    private static List<String> snapshots(Connection c) throws SQLException {
        return texts(c, "SELECT (to_jsonb(d) - 'status_id')::text FROM donor d ORDER BY id");
    }

    private static List<String> texts(Connection c, String sql) throws SQLException {
        List<String> values = new ArrayList<>();
        try (Statement s = c.createStatement(); ResultSet r = s.executeQuery(sql)) {
            while (r.next()) {
                values.add(r.getString(1));
            }
        }
        return values;
    }

    private static String text(Connection c, String sql) throws SQLException {
        var values = texts(c, sql);
        return values.isEmpty() ? null : values.getFirst();
    }

    private static long insert(Connection c, String sql) throws SQLException {
        return Long.parseLong(text(c, sql));
    }

    private static int rollbackCount(String schema, String id) throws SQLException {
        try (Connection c = connection(schema)) {
            String count = text(c, "SELECT count(*) FROM databasechangelog WHERE orderexecuted >= "
                    + "(SELECT orderexecuted FROM databasechangelog WHERE id = '" + id + "')");
            assertThat(Integer.parseInt(count)).as("набор содержит миграцию " + id).isPositive();
            return Integer.parseInt(count);
        }
    }

    private static void replayBody(String schema) throws Exception {
        String sql = java.nio.file.Files.readString(java.nio.file.Path.of(
                "db/changelog/tenant/115-donor-legacy-status-backfill.sql"));
        sql = sql.substring(0, sql.indexOf("--rollback-теряет")).replace("${tenant.schema}", schema);
        try (Connection c = connection(schema); Statement s = c.createStatement()) {
            s.execute(sql);
            c.commit();
        }
    }

    private static void rollback(String schema, int count) throws Exception {
        try (Liquibase lb = liquibase(schema)) {
            lb.rollback(count, new Contexts(), new LabelExpression());
        }
    }

    private static void update(String schema) throws Exception {
        try (Liquibase lb = liquibase(schema)) {
            lb.update(new Contexts(), new LabelExpression());
        }
    }

    private static Liquibase liquibase(String schema) throws Exception {
        var db = DatabaseFactory.getInstance().findCorrectDatabaseImplementation(new JdbcConnection(connection(schema)));
        db.setDefaultSchemaName(schema);
        db.setLiquibaseSchemaName(schema);
        var lb = new Liquibase("db/changelog/db.changelog-tenant.xml", new ClassLoaderResourceAccessor(), db);
        lb.setChangeLogParameter("tenant.schema", schema);
        return lb;
    }

    private static Connection connection(String schema) throws SQLException {
        Connection c = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        c.setAutoCommit(false);
        try (Statement s = c.createStatement()) {
            s.execute("SET LOCAL search_path TO " + schema + ", catalog, public");
        }
        return c;
    }
}
