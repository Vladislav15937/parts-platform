package ru.partsflow.schema;

import liquibase.Contexts;
import liquibase.LabelExpression;
import liquibase.Liquibase;
import liquibase.database.DatabaseFactory;
import liquibase.database.jvm.JdbcConnection;
import liquibase.resource.ClassLoaderResourceAccessor;
import liquibase.resource.DirectoryResourceAccessor;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import ru.partsflow.platform.tenant.SchemaGrants;
import ru.partsflow.support.PostgresTestBase;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class InventoryWarehouseSchemaTest extends PostgresTestBase {
    private static final String SINGLE = "t_000588";
    private static final String GLOBAL = "t_000589";
    private static final String STRAY = "t_000590";
    private static final String CHANGESET = "tenant-114-inventory-warehouses";
    private static final String ROLE = "inventory_warehouse_runtime_589";

    @BeforeAll
    static void provision() throws Exception {
        // Модель прежнего артефакта: те же неизменённые changeset'ы, без нового114.
        // Тогда009 уже принят, как при реальном incremental update, а rollback(1)
        // проверяет именно атомарный114, не обещая атомарность цепочки changeset'ов.
        Path scratch = Path.of(".scratch");
        Files.createDirectories(scratch);
        Path prior = Files.createTempDirectory(scratch, "inventory-before114-");
        try {
            Path source = Path.of("db", "changelog");
            try (var files = Files.walk(source)) {
                for (Path file : files.toList()) {
                    Path target = prior.resolve(file);
                    if (Files.isDirectory(file)) {
                        Files.createDirectories(target);
                    } else {
                        Files.copy(file, target);
                    }
                }
            }
            Path manifest = prior.resolve("db/changelog/db.changelog-tenant.xml");
            Files.writeString(manifest, Files.readString(manifest).replaceAll(
                    "(?m)^.*<include file=\"tenant/114-inventory-warehouses.sql\".*\\R", ""));
            for (String schema : new String[]{SINGLE, GLOBAL, STRAY}) {
                try (Connection connection = connection()) {
                    execute(connection, "CREATE SCHEMA " + schema);
                    connection.commit();
                }
                try (Liquibase liquibase = liquibase(schema,
                        new DirectoryResourceAccessor(prior.toAbsolutePath()))) {
                    liquibase.update(new Contexts(), new LabelExpression());
                }
                update(schema);
            }
        } finally {
            try (var files = Files.walk(prior)) {
                for (Path file : files.sorted(Comparator.reverseOrder()).toList()) {
                    Files.delete(file);
                }
            }
        }
    }

    @Test
    void filledLegacyInventoryAndItsUniqueSurviveUpgradeRollbackAndReapply() throws Exception {
        assertNewSchema(SINGLE);
        int count = rollbackCount(SINGLE);
        rollback(SINGLE, count);
        Fixture fixture;
        String headerBefore;
        String linesBefore;
        String oldDefinition;
        try (Connection connection = connection()) {
            fixture = fixture(connection, SINGLE);
            headerBefore = rows(connection, SINGLE, "inventory_session");
            linesBefore = rows(connection, SINGLE, "inventory_line");
            oldDefinition = oldUnique(connection, SINGLE);
            connection.commit();
        }
        try {
            update(SINGLE);
            try (Connection connection = connection()) {
                assertThat(rows(connection, SINGLE, "inventory_session")).isEqualTo(headerBefore);
                assertThat(rows(connection, SINGLE, "inventory_line")).isEqualTo(linesBefore);
                assertThat(oldUnique(connection, SINGLE)).isEqualTo(oldDefinition);
                assertThat(text(connection, "SELECT count(*) FROM " + SINGLE
                        + ".inventory_warehouse_line")).isEqualTo("0");
            }
            assertRejected("INSERT INTO " + SINGLE
                    + ".inventory_line (session_id, part_id, qty_expected) VALUES ("
                    + fixture.session() + ", " + fixture.part() + ", 1)", "23505");

            rollback(SINGLE, count);
            try (Connection connection = connection()) {
                assertThat(text(connection, "SELECT to_regclass('" + SINGLE
                        + ".inventory_warehouse_line')")).isNull();
                assertThat(nullable(connection, SINGLE)).isEqualTo("NO");
                assertThat(rows(connection, SINGLE, "inventory_session")).isEqualTo(headerBefore);
                assertThat(rows(connection, SINGLE, "inventory_line")).isEqualTo(linesBefore);
                assertThat(oldUnique(connection, SINGLE)).isEqualTo(oldDefinition);
                // INSERT прежнего образа не знает ни нового режима, ни новой таблицы.
                long another = insert(connection, "INSERT INTO " + SINGLE
                        + ".inventory_session (warehouse_id) VALUES (" + fixture.warehouseA()
                        + ") RETURNING id");
                execute(connection, "INSERT INTO " + SINGLE
                        + ".inventory_line (session_id, part_id, qty_expected) VALUES ("
                        + another + ", " + fixture.part() + ", 7.250)");
                connection.commit();
            }
            update(SINGLE);
            update(SINGLE);
            assertNewSchema(SINGLE);
        } finally {
            update(SINGLE);
        }
    }

    @Test
    void oneGlobalHeaderKeepsBothWarehousesAndRefusesRollbackEvenWhenEmpty() throws Exception {
        assertNewSchema(GLOBAL);
        Fixture fixture;
        long global;
        try (Connection connection = connection()) {
            fixture = fixture(connection, GLOBAL);
            global = insert(connection, "INSERT INTO " + GLOBAL
                    + ".inventory_session (warehouse_id, selection, note) VALUES (NULL, "
                    + "'{\"mode\":\"LOCATION\",\"description\":\"Все склады\"}'::jsonb, "
                    + "'Общий пересчёт') RETURNING id");
            execute(connection, child(GLOBAL, global, fixture.part(), fixture.warehouseA(), "5", "4"));
            execute(connection, child(GLOBAL, global, fixture.part(), fixture.warehouseB(), "7", "9"));
            connection.commit();
        }
        assertRejected(child(GLOBAL, global, fixture.part(), fixture.warehouseA(), "1", "1"), "23505");
        assertRejected(child(GLOBAL, global, fixture.part(), 999999999L, "1", "1"), "23503");
        assertRejected("INSERT INTO " + GLOBAL
                + ".inventory_warehouse_line (session_id, part_id, qty_expected) VALUES ("
                + global + ", " + fixture.part() + ", 1)", "23502");

        // Настоящий штатный выдающий права код, а не копия его GRANT в тесте.
        try (Connection connection = connection()) {
            execute(connection, "CREATE ROLE " + ROLE + " NOLOGIN");
            connection.commit();
        }
        try {
            var dataSource = new DriverManagerDataSource(
                    POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
            new SchemaGrants(dataSource, ROLE).apply(GLOBAL);
            try (Connection connection = connection()) {
                execute(connection, "SET LOCAL ROLE " + ROLE);
                assertThat(text(connection, "SELECT count(*) FROM " + GLOBAL
                        + ".inventory_warehouse_line WHERE session_id = " + global)).isEqualTo("2");
                execute(connection, "UPDATE " + GLOBAL
                        + ".inventory_warehouse_line SET counted_at = now() WHERE session_id = " + global);
                assertThat(text(connection, "SELECT has_table_privilege(current_user, '" + GLOBAL
                        + ".stock_movement', 'UPDATE')")).isEqualTo("f");
                connection.commit();
            }
            assertRollbackRefusedWithoutChanges(GLOBAL, "23502");
            try (Connection connection = connection()) {
                execute(connection, "DELETE FROM " + GLOBAL
                        + ".inventory_warehouse_line WHERE session_id = " + global);
                connection.commit();
            }
            assertRollbackRefusedWithoutChanges(GLOBAL, "23502");
        } finally {
            try (Connection connection = connection()) {
                execute(connection, "DROP OWNED BY " + ROLE);
                execute(connection, "DROP ROLE " + ROLE);
                connection.commit();
            }
        }
    }

    @Test
    void strayNewLineUnderSingleHeaderAlsoPreventsDestructiveRollback() throws Exception {
        assertNewSchema(STRAY);
        try (Connection connection = connection()) {
            Fixture fixture = fixture(connection, STRAY);
            // Сервис не должен так писать; откат всё равно не вправе потерять строку.
            execute(connection, child(STRAY, fixture.session(), fixture.part(), fixture.warehouseA(), "2", "3"));
            connection.commit();
        }
        assertRollbackRefusedWithoutChanges(STRAY, "23514");
    }

    private static void assertRollbackRefusedWithoutChanges(String schema, String state) throws Exception {
        String before;
        int count = rollbackCount(schema);
        assertThat(count).as("реальный incremental update оставляет114 последним").isEqualTo(1);
        try (Connection connection = connection()) {
            before = inventorySnapshot(connection, schema);
        }
        assertThatThrownBy(() -> rollback(schema, count))
                .as("отказ rollback обязан сохранить данные и структуру: %s", schema)
                .satisfies(error -> assertThat(sqlState(error)).isEqualTo(state));
        try (Connection connection = connection()) {
            assertThat(inventorySnapshot(connection, schema)).isEqualTo(before);
            assertThat(nullable(connection, schema)).isEqualTo("YES");
            assertThat(text(connection, "SELECT count(*) FROM " + schema
                    + ".databasechangelog WHERE id = '" + CHANGESET + "'")).isEqualTo("1");
        }
    }

    private static String inventorySnapshot(Connection connection, String schema) throws SQLException {
        return rows(connection, schema, "warehouse")
                + rows(connection, schema, "inventory_session") + rows(connection, schema, "inventory_line")
                + rows(connection, schema, "inventory_warehouse_line")
                + text(connection, "SELECT string_agg(conname || ':' || pg_get_constraintdef(oid), ';' "
                + "ORDER BY conname) FROM pg_constraint WHERE connamespace = '" + schema
                + "'::regnamespace AND conrelid IN ('" + schema + ".inventory_session'::regclass, '"
                + schema + ".inventory_line'::regclass, '" + schema + ".inventory_warehouse_line'::regclass)");
    }

    private static void assertNewSchema(String schema) throws SQLException {
        try (Connection connection = connection()) {
            assertThat(nullable(connection, schema))
                    .as("один общий документ допускает NULL в складе заголовка").isEqualTo("YES");
            assertThat(text(connection, "SELECT to_regclass('" + schema + ".inventory_warehouse_line')"))
                    .as("строки общего документа живут отдельно от прежней inventory_line").isNotNull();
        }
    }

    private static Fixture fixture(Connection connection, String schema) throws SQLException {
        long branch = insert(connection, "INSERT INTO " + schema
                + ".branch (name) VALUES ('Филиал проверки складов') RETURNING id");
        long a = insert(connection, "INSERT INTO " + schema
                + ".warehouse (branch_id, name) VALUES (" + branch + ", 'Склад А') RETURNING id");
        long b = insert(connection, "INSERT INTO " + schema
                + ".warehouse (branch_id, name) VALUES (" + branch + ", 'Склад Б') RETURNING id");
        long part = insert(connection, "INSERT INTO " + schema
                + ".part (title) VALUES ('Одна фара на двух складах') RETURNING id");
        long session = insert(connection, "INSERT INTO " + schema
                + ".inventory_session (warehouse_id, note, counter_note, selection) VALUES (" + a
                + ", 'У ворот', 'Пересчитано вручную', '{\"description\":\"Склад А\"}'::jsonb) RETURNING id");
        execute(connection, "INSERT INTO " + schema
                + ".inventory_line (session_id, part_id, qty_expected, qty_counted, counted_at, applied_at) VALUES ("
                + session + ", " + part + ", 5.125, 4.250, now(), now())");
        return new Fixture(session, part, a, b);
    }

    private static String child(String schema, long session, long part, long warehouse,
                                String expected, String counted) {
        return "INSERT INTO " + schema + ".inventory_warehouse_line "
                + "(session_id, part_id, warehouse_id, qty_expected, qty_counted) VALUES ("
                + session + ", " + part + ", " + warehouse + ", " + expected + ", " + counted + ")";
    }

    private static void assertRejected(String sql, String state) throws SQLException {
        try (Connection connection = connection()) {
            assertThatThrownBy(() -> execute(connection, sql)).isInstanceOf(SQLException.class)
                    .satisfies(error -> assertThat(((SQLException) error).getSQLState()).isEqualTo(state));
        }
    }

    private static String sqlState(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sql) {
                return sql.getSQLState();
            }
        }
        return null;
    }

    private static String rows(Connection connection, String schema, String table) throws SQLException {
        return text(connection, "SELECT coalesce(jsonb_agg(to_jsonb(r) ORDER BY id), '[]'::jsonb)::text FROM "
                + schema + "." + table + " r");
    }

    private static String oldUnique(Connection connection, String schema) throws SQLException {
        return text(connection, "SELECT pg_get_constraintdef(oid) FROM pg_constraint WHERE conrelid = '"
                + schema + ".inventory_line'::regclass AND conname = 'inventory_line_uk'");
    }

    private static String nullable(Connection connection, String schema) throws SQLException {
        return text(connection, "SELECT is_nullable FROM information_schema.columns WHERE table_schema = '"
                + schema + "' AND table_name = 'inventory_session' AND column_name = 'warehouse_id'");
    }

    private static int rollbackCount(String schema) throws SQLException {
        try (Connection connection = connection()) {
            return Integer.parseInt(text(connection, "SELECT count(*) FROM " + schema
                    + ".databasechangelog WHERE orderexecuted >= (SELECT orderexecuted FROM " + schema
                    + ".databasechangelog WHERE id = '" + CHANGESET + "')"));
        }
    }

    private static void rollback(String schema, int count) throws Exception {
        try (Liquibase liquibase = liquibase(schema)) {
            liquibase.rollback(count, new Contexts(), new LabelExpression());
        }
    }

    private static void update(String schema) throws Exception {
        try (Liquibase liquibase = liquibase(schema)) {
            liquibase.update(new Contexts(), new LabelExpression());
        }
    }

    private static Liquibase liquibase(String schema) throws Exception {
        return liquibase(schema, new ClassLoaderResourceAccessor());
    }

    private static Liquibase liquibase(String schema, liquibase.resource.ResourceAccessor accessor) throws Exception {
        var database = DatabaseFactory.getInstance()
                .findCorrectDatabaseImplementation(new JdbcConnection(connection()));
        database.setDefaultSchemaName(schema);
        database.setLiquibaseSchemaName(schema);
        var liquibase = new Liquibase("db/changelog/db.changelog-tenant.xml",
                accessor, database);
        liquibase.setChangeLogParameter("tenant.schema", schema);
        return liquibase;
    }

    private static Connection connection() throws SQLException {
        Connection connection = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        connection.setAutoCommit(false);
        return connection;
    }

    private static void execute(Connection connection, String sql) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private static long insert(Connection connection, String sql) throws SQLException {
        return Long.parseLong(text(connection, sql));
    }

    private static String text(Connection connection, String sql) throws SQLException {
        try (Statement statement = connection.createStatement(); ResultSet result = statement.executeQuery(sql)) {
            return result.next() ? result.getString(1) : null;
        }
    }

    private record Fixture(long session, long part, long warehouseA, long warehouseB) {}
}
