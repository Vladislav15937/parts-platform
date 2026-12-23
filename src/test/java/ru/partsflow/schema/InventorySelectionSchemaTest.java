package ru.partsflow.schema;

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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class InventorySelectionSchemaTest extends PostgresTestBase {

    private static final String SCHEMA = "t_000587";
    private static final String RUNTIME_ROLE = "inventory_selection_runtime_587";
    private static final String CHANGESET = "tenant-113-inventory-selection";
    private static final String SELECTION = """
            {"version":1,"mode":"PARTS","partNameId":42,
             "sideFr":"FRONT","description":"Склад А · Бампер · перед."}
            """;

    @BeforeAll
    static void provision() {
        provisionTenants(SCHEMA);
    }

    @Test
    void selectionIsAnOptionalSnapshotAndRollbackKeepsTheInventory() throws Exception {
        try (Connection connection = connection()) {
            assertThat(text(connection, """
                    SELECT data_type || ':' || is_nullable
                      FROM information_schema.columns
                     WHERE table_schema = 't_000587'
                       AND table_name = 'inventory_session' AND column_name = 'selection'
                    """))
                    .as("схема пересчёта хранит исходную выборку, не выдумывая её для старых документов")
                    .isEqualTo("jsonb:YES");
            assertThat(text(connection, """
                    SELECT column_default FROM information_schema.columns
                     WHERE table_schema = 't_000587'
                       AND table_name = 'inventory_session' AND column_name = 'selection'
                    """)).isNull();
        }

        int rollbackCount = rollbackCount();
        rollback(rollbackCount);
        Fixture fixture;
        try (Connection connection = connection()) {
            long branch = insert(connection, "INSERT INTO " + SCHEMA
                    + ".branch (name) VALUES ('Филиал проверки выборки') RETURNING id");
            long warehouse = insert(connection, "INSERT INTO " + SCHEMA
                    + ".warehouse (branch_id, name) VALUES (" + branch + ", 'Склад А') RETURNING id");
            long part = insert(connection, "INSERT INTO " + SCHEMA
                    + ".part (title) VALUES ('Бампер передний') RETURNING id");
            long session = insert(connection, "INSERT INTO " + SCHEMA
                    + ".inventory_session (warehouse_id, note, counter_note) VALUES (" + warehouse
                    + ", 'Участок у ворот', 'Пересчитано вручную') RETURNING id");
            long line = insert(connection, "INSERT INTO " + SCHEMA
                    + ".inventory_line (session_id, part_id, qty_expected, qty_counted) VALUES ("
                    + session + ", " + part + ", 3, 2) RETURNING id");
            fixture = new Fixture(session, line, snapshot(connection, "inventory_session", session),
                    snapshot(connection, "inventory_line", line));
            // Права выданы до ADD COLUMN: новой колонке не нужны отдельные GRANT.
            // Имя роли своё, чтобы не менять partsflow_app соседних тестов общей базы.
            try (Statement statement = connection.createStatement()) {
                statement.execute("CREATE ROLE " + RUNTIME_ROLE + " NOLOGIN");
                statement.execute("GRANT USAGE ON SCHEMA " + SCHEMA + " TO " + RUNTIME_ROLE);
                statement.execute("GRANT SELECT, INSERT, UPDATE ON " + SCHEMA
                        + ".inventory_session TO " + RUNTIME_ROLE);
                statement.execute("GRANT SELECT ON " + SCHEMA + ".inventory_line TO " + RUNTIME_ROLE);
                statement.execute("GRANT USAGE, SELECT ON ALL SEQUENCES IN SCHEMA " + SCHEMA
                        + " TO " + RUNTIME_ROLE);
            }
            connection.commit();
        }

        try {
            update();
            try (Connection connection = connection()) {
                assertThat(text(connection, "SELECT selection FROM " + SCHEMA
                        + ".inventory_session WHERE id = " + fixture.session())).isNull();
                assertUnchanged(connection, fixture);

                try (Statement statement = connection.createStatement()) {
                    statement.execute("SET LOCAL ROLE " + RUNTIME_ROLE);
                }

                // Прежний INSERT не знает новой колонки и по-прежнему получает SQL NULL.
                long legacyInsert = insert(connection, "INSERT INTO " + SCHEMA
                        + ".inventory_session (warehouse_id) SELECT warehouse_id FROM " + SCHEMA
                        + ".inventory_session WHERE id = " + fixture.session() + " RETURNING id");
                assertThat(text(connection, "SELECT selection FROM " + SCHEMA
                        + ".inventory_session WHERE id = " + legacyInsert)).isNull();

                try (var statement = connection.prepareStatement("UPDATE " + SCHEMA
                        + ".inventory_session SET selection = ?::jsonb WHERE id = ?")) {
                    statement.setString(1, SELECTION);
                    statement.setLong(2, fixture.session());
                    assertThat(statement.executeUpdate()).isEqualTo(1);
                }
                assertThat(text(connection, "SELECT selection ->> 'description' FROM " + SCHEMA
                        + ".inventory_session WHERE id = " + fixture.session()))
                        .isEqualTo("Склад А · Бампер · перед.");
                assertUnchanged(connection, fixture);
                connection.commit();
            }
            for (String invalid : new String[]{"[]", "\"строка\"", "null", "1", "true"}) {
                try (Connection connection = connection();
                     var statement = connection.prepareStatement("UPDATE " + SCHEMA
                             + ".inventory_session SET selection = ?::jsonb WHERE id = ?")) {
                    statement.setString(1, invalid);
                    statement.setLong(2, fixture.session());
                    assertThatThrownBy(statement::executeUpdate)
                            .as("выборка — объект, а не JSON-скаляр или массив: %s", invalid)
                            .isInstanceOf(SQLException.class)
                            .hasMessageContaining("inventory_session_selection_ck");
                }
            }

            rollback(rollbackCount);
            try (Connection connection = connection()) {
                assertThat(text(connection, """
                        SELECT column_name FROM information_schema.columns
                         WHERE table_schema = 't_000587' AND table_name = 'inventory_session'
                           AND column_name = 'selection'
                        """)).as("откат снимает только сохранённый отбор").isNull();
                assertUnchanged(connection, fixture);
            }
            update();
            update();
            try (Connection connection = connection()) {
                assertThat(text(connection, "SELECT selection FROM " + SCHEMA
                        + ".inventory_session WHERE id = " + fixture.session()))
                        .as("повторный накат не выдумывает потерянные при откате условия")
                        .isNull();
                assertUnchanged(connection, fixture);
            }
        } finally {
            // Соседние проверки получают актуальную схему и после красного утверждения.
            update();
            try (Connection connection = connection(); Statement statement = connection.createStatement()) {
                statement.execute("DROP OWNED BY " + RUNTIME_ROLE);
                statement.execute("DROP ROLE " + RUNTIME_ROLE);
                connection.commit();
            }
        }
    }

    private static void assertUnchanged(Connection connection, Fixture fixture) throws SQLException {
        assertThat(snapshot(connection, "inventory_session", fixture.session()))
                .as("заголовок и оба комментария пересчёта сохранены")
                .isEqualTo(fixture.sessionSnapshot());
        assertThat(snapshot(connection, "inventory_line", fixture.line()))
                .as("строка, ожидаемое и пересчитанное количество сохранены")
                .isEqualTo(fixture.lineSnapshot());
    }

    private static String snapshot(Connection connection, String table, long id) throws SQLException {
        return text(connection, "SELECT (to_jsonb(snapshot_row) - 'selection')::text FROM " + SCHEMA
                + "." + table + " snapshot_row WHERE id = " + id);
    }

    private static long insert(Connection connection, String sql) throws SQLException {
        return Long.parseLong(text(connection, sql));
    }

    private static String text(Connection connection, String sql) throws SQLException {
        try (Statement statement = connection.createStatement(); ResultSet result = statement.executeQuery(sql)) {
            return result.next() ? result.getString(1) : null;
        }
    }

    private static int rollbackCount() throws SQLException {
        try (Connection connection = connection()) {
            return Integer.parseInt(text(connection, "SELECT count(*) FROM " + SCHEMA
                    + ".databasechangelog WHERE orderexecuted >= (SELECT orderexecuted FROM " + SCHEMA
                    + ".databasechangelog WHERE id = '" + CHANGESET + "')"));
        }
    }

    private static void rollback(int count) throws Exception {
        try (Liquibase liquibase = liquibase()) {
            liquibase.rollback(count, new Contexts(), new LabelExpression());
        }
    }

    private static void update() throws Exception {
        try (Liquibase liquibase = liquibase()) {
            liquibase.update(new Contexts(), new LabelExpression());
        }
    }

    private static Liquibase liquibase() throws Exception {
        var database = DatabaseFactory.getInstance()
                .findCorrectDatabaseImplementation(new JdbcConnection(connection()));
        database.setDefaultSchemaName(SCHEMA);
        database.setLiquibaseSchemaName(SCHEMA);
        var liquibase = new Liquibase("db/changelog/db.changelog-tenant.xml",
                new ClassLoaderResourceAccessor(), database);
        liquibase.setChangeLogParameter("tenant.schema", SCHEMA);
        return liquibase;
    }

    private static Connection connection() throws SQLException {
        Connection connection = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        connection.setAutoCommit(false);
        return connection;
    }

    private record Fixture(long session, long line, String sessionSnapshot, String lineSnapshot) {}
}
