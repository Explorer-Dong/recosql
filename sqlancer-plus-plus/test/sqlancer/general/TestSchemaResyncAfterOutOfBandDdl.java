package sqlancer.general;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Statement;
import java.util.List;
import java.util.stream.Collectors;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import sqlancer.IgnoreMeException;
import sqlancer.Main;
import sqlancer.MainOptions;
import sqlancer.Randomly;
import sqlancer.SQLConnection;
import sqlancer.general.GeneralProvider.GeneralGlobalState;
import sqlancer.general.GeneralSchema.GeneralColumn;
import sqlancer.general.GeneralSchema.GeneralCompositeDataType;
import sqlancer.general.GeneralSchema.GeneralDataType;
import sqlancer.general.GeneralSchema.GeneralTable;

/**
 * Regression tests for the schema resync in GeneralProvider.checkViewsAreValid:
 * statements executed behind the in-memory schema's back (e.g. a learned RENAME
 * TABLE) must not let the oracle build queries on relations that only exist
 * framework-side, and a round whose tables all vanished must be skipped instead
 * of crashing the run.
 */
public class TestSchemaResyncAfterOutOfBandDdl {

    private Path databaseFile;
    private GeneralProvider provider;
    private GeneralGlobalState state;

    private void setUpWithTables(String... tableDefinitions) throws Exception {
        databaseFile = Files.createTempFile("sqlancer-resync-test", ".duckdb");
        // DuckDB refuses to open a pre-created empty file as a database
        Files.deleteIfExists(databaseFile);
        System.setProperty("duckdb.database.file", databaseFile.toString());

        provider = new GeneralProvider();
        MainOptions options = new MainOptions();
        state = provider.getGlobalStateClass().getDeclaredConstructor().newInstance();
        state.setState(provider.getStateToReproduce("database0"));
        state.setRandomly(new Randomly(42));
        state.setDatabaseName("database0");
        state.setMainOptions(options);
        GeneralOptions dbmsOptions = new GeneralOptions();
        dbmsOptions.databaseEngine = GeneralOptions.GeneralDatabaseEngineFactory.DUCKDB;
        state.setDbmsSpecificOptions(dbmsOptions);
        SQLConnection connection = provider.createDatabase(state);
        state.setConnection(connection);
        state.setStateLogger(new Main.StateLogger("database0", provider, options));
        state.setManager(new Main.QueryManager<>(state));

        try (Statement s = state.getConnection().createStatement()) {
            for (String definition : tableDefinitions) {
                s.execute(definition);
            }
        }
    }

    @AfterEach
    public void tearDown() throws Exception {
        if (state != null && state.getConnection() != null) {
            state.getConnection().close();
        }
        System.clearProperty("duckdb.database.file");
        if (databaseFile != null) {
            Files.deleteIfExists(databaseFile);
            Files.deleteIfExists(Path.of(databaseFile + ".wal"));
        }
    }

    private static GeneralTable table(String name, boolean isView) {
        GeneralCompositeDataType type = new GeneralCompositeDataType(GeneralDataType.INT, 0);
        return new GeneralTable(name, List.of(new GeneralColumn("c0", type, false, true)), isView);
    }

    @Test
    public void staleTableIsDroppedAndSurvivingTablesStay() throws Exception {
        setUpWithTables("CREATE TABLE t0(c0 INT)", "CREATE TABLE t1(c0 INT)", "CREATE VIEW v0 AS SELECT c0 FROM t0");
        state.setSchema(List.of(table("t0", false), table("t1", false), table("v0", true)));

        // Out-of-band DDL, as a learned RENAME TABLE does: the database loses t1
        // while the in-memory schema still lists it.
        try (Statement s = state.getConnection().createStatement()) {
            s.execute("DROP TABLE t1");
        }

        provider.checkViewsAreValid(state);

        List<String> remaining = state.getSchema().getDatabaseTables().stream().map(GeneralTable::getName).sorted()
                .collect(Collectors.toList());
        assertEquals(List.of("t0", "v0"), remaining);
    }

    @Test
    public void roundIsSkippedWhenNoTableSurvives() throws Exception {
        setUpWithTables("CREATE TABLE t0(c0 INT)", "CREATE TABLE t1(c0 INT)");
        state.setSchema(List.of(table("t0", false), table("t1", false)));

        try (Statement s = state.getConnection().createStatement()) {
            s.execute("DROP TABLE t0");
            s.execute("DROP TABLE t1");
        }

        assertThrows(IgnoreMeException.class, () -> provider.checkViewsAreValid(state));
    }

    @Test
    public void intactSchemaIsUntouched() throws Exception {
        setUpWithTables("CREATE TABLE t0(c0 INT)");
        state.setSchema(List.of(table("t0", false)));

        provider.checkViewsAreValid(state);

        List<String> remaining = state.getSchema().getDatabaseTables().stream().map(GeneralTable::getName)
                .collect(Collectors.toList());
        assertEquals(List.of("t0"), remaining);
    }
}
