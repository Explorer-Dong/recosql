package sqlancer.general.stateful;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import org.json.JSONArray;
import org.json.JSONObject;

import sqlancer.IgnoreMeException;
import sqlancer.common.ast.newast.ColumnReferenceNode;
import sqlancer.common.ast.newast.NewBinaryOperatorNode;
import sqlancer.common.ast.newast.Node;
import sqlancer.general.GeneralOptions;
import sqlancer.general.GeneralProvider.GeneralGlobalState;
import sqlancer.general.GeneralSchema.GeneralColumn;
import sqlancer.general.GeneralSchema.GeneralDataType;
import sqlancer.general.GeneralSchema.GeneralTable;
import sqlancer.general.GeneralSchema.GeneralTables;
import sqlancer.general.GeneralToStringVisitor;
import sqlancer.general.ast.GeneralBinaryComparisonOperator;
import sqlancer.general.ast.GeneralExpression;
import sqlancer.general.ast.GeneralIndexHintTableReference;
import sqlancer.general.ast.GeneralSelect;
import sqlancer.general.gen.GeneralTypedExpressionGenerator;
import sqlancer.general.oracle.GeneralQueryPartitioningWhere;

/** Executes one deterministic SC-03 transition and leaves the verdict to the stock WHERE/TLP oracle. */
public final class StatefulContractOracle extends GeneralQueryPartitioningWhere {

    private static final AtomicBoolean SEQUENCE_CLAIMED = new AtomicBoolean();
    private static final String TARGET_TABLE = StatefulTransitionContract.TABLE_NAME;
    private static final String TARGET_INDEX = StatefulTransitionContract.INDEX_NAME;

    private final StatefulTransitionContract contract;
    private final StatefulTransitionContract.StateMapping mapping;
    private final StatefulTransitionContract.DmlVariant variant;
    private final Path outputPath;
    private GeneralTable contractTable;
    private GeneralColumn keyColumn;
    private GeneralColumn valueColumn;
    private QuerySet lastQuerySet;

    public StatefulContractOracle(GeneralGlobalState state) {
        super(state);
        GeneralOptions options = state.getDbmsSpecificOptions();
        try {
            this.contract = StatefulTransitionContract.load(Paths.get(options.statefulContractFile));
            String[] selection = options.statefulContractCase.split(":", -1);
            if (selection.length != 2 || selection[0].isBlank()) {
                throw new IOException("--stateful-contract-case must be <state-A|state-B|state-C>:<update|delete>");
            }
            this.mapping = contract.requireState(selection[0]);
            this.variant = StatefulTransitionContract.DmlVariant.parse(selection[1]);
            if (options.statefulContractOut == null || options.statefulContractOut.isBlank()) {
                throw new IOException("--stateful-contract-out is required with --stateful-contract-file");
            }
            this.outputPath = Paths.get(options.statefulContractOut);
            if (Files.exists(outputPath)) {
                throw new IOException("SC-03 output already exists; use a new immutable run path: " + outputPath);
            }
        } catch (IOException | IllegalArgumentException e) {
            throw new IllegalArgumentException("cannot initialize SC-03 replay: " + e.getMessage(), e);
        }
    }

    @Override
    public void check() throws SQLException {
        if (!SEQUENCE_CLAIMED.compareAndSet(false, true)) {
            throw new IgnoreMeException();
        }
        JSONObject record = new JSONObject();
        record.put("candidate_id", StatefulTransitionContract.CANDIDATE_ID);
        record.put("candidate_sha256", StatefulTransitionContract.CANDIDATE_SHA256);
        record.put("state_id", mapping.seedId);
        record.put("threshold", mapping.threshold);
        record.put("dml_variant", variant.name());
        record.put("dbms", state.getDbmsSpecificOptions().databaseEngine.toString());
        record.put("frozen_initial_rows", rowsJson(mapping.initialRows));
        record.put("stages", new JSONArray());
        record.put("statements", new JSONArray());
        activeRecord = record;
        try {
            runSequence(record);
            record.put("status", "completed");
            record.put("oracle", "GeneralQueryPartitioningWhere.check_pass");
            appendRecord(record);
        } catch (SQLException e) {
            record.put("status", "incomplete");
            record.put("failure_kind", "sql_or_contract_witness");
            record.put("error_class", e.getClass().getName());
            record.put("error_message", String.valueOf(e.getMessage()));
            appendRecord(record);
            throw e;
        } catch (AssertionError e) {
            record.put("status", "oracle_assertion");
            record.put("error_class", e.getClass().getName());
            record.put("error_message", String.valueOf(e.getMessage()));
            appendRecord(record);
            throw e;
        } catch (RuntimeException e) {
            record.put("status", "replay_error");
            record.put("error_class", e.getClass().getName());
            record.put("error_message", String.valueOf(e.getMessage()));
            appendRecord(record);
            throw e;
        }
    }

    private void runSequence(JSONObject record) throws SQLException {
        if (!"COCKROACHDB".equals(state.getDbmsSpecificOptions().databaseEngine.name())) {
            throw new SQLException("SC-03 replay requires the CockroachDB engine");
        }
        String jdbcProduct = state.getConnection().getMetaData().getDatabaseProductName();
        String jdbcVersion = state.getConnection().getMetaData().getDatabaseProductVersion();
        record.put("jdbc_product", jdbcProduct);
        record.put("jdbc_version", jdbcVersion);
        // CockroachDB speaks the PostgreSQL wire protocol; the JDBC driver identifies its product as PostgreSQL.
        String serverVersion;
        try (Statement versionStatement = state.getConnection().createStatement();
                ResultSet versionResult = versionStatement.executeQuery("SELECT version()")) {
            if (!versionResult.next()) {
                throw new SQLException("SC-03 server version probe returned no rows");
            }
            serverVersion = versionResult.getString(1);
        }
        if (serverVersion == null || !serverVersion.contains("CockroachDB")) {
            throw new SQLException("SC-03 server is not CockroachDB: " + serverVersion);
        }
        record.put("server_version", serverVersion);
        JSONArray steps = record.getJSONArray("stages");

        execute("DROP TABLE IF EXISTS " + TARGET_TABLE, "drop_previous_target");
        execute("CREATE TABLE " + TARGET_TABLE + " (k INT PRIMARY KEY, v INT NULL)", "create_target");
        String insert = insertSql(mapping.initialRows);
        execute(insert, "insert_frozen_rows");
        List<StatefulTransitionContract.Row> beforeIndex = readRows("SELECT k, v FROM target ORDER BY k");
        requireRows(mapping.initialRows, beforeIndex, "pre-index row witness");
        JSONObject beforeIndexStage = new JSONObject();
        beforeIndexStage.put("stage", "before_index");
        beforeIndexStage.put("primary_rows", rowsJson(beforeIndex));
        steps.put(beforeIndexStage);

        execute("CREATE INDEX " + TARGET_INDEX + " ON target (v, k)", "create_index");
        JSONArray catalog = readIndexCatalog();
        validateIndexCatalog(catalog);
        initializeTableAst();
        QuerySet beforeDmlQueries = renderQuerySet();
        JSONObject afterIndex = new JSONObject();
        afterIndex.put("stage", "after_create_index");
        afterIndex.put("show_index_sql", "SHOW INDEX FROM target");
        afterIndex.put("show_index_rows", catalog);
        List<StatefulTransitionContract.Row> primaryRows = readRows("SELECT k, v FROM target ORDER BY k");
        requireRows(mapping.initialRows, primaryRows, "post-index primary row witness");
        afterIndex.put("primary_rows", rowsJson(primaryRows));
        String forcedSnapshotSql = "SELECT k, v FROM target@" + TARGET_INDEX + " ORDER BY k";
        List<StatefulTransitionContract.Row> forcedRows = readRows(forcedSnapshotSql);
        requireRows(mapping.initialRows, forcedRows, "post-index forced-index row witness");
        afterIndex.put("forced_index_snapshot_sql", forcedSnapshotSql);
        afterIndex.put("forced_index_rows", rowsJson(forcedRows));
        afterIndex.put("query_evidence", collectQueryEvidence(beforeDmlQueries, mapping.initialRows,
                "after_create_index"));
        steps.put(afterIndex);
        runStockOracle(afterIndex, beforeDmlQueries);

        StatefulTransitionContract.Row mutationResult = executeDml();
        List<StatefulTransitionContract.Row> expectedPostRows = mapping.rowsAfter(variant);
        List<StatefulTransitionContract.Row> primaryAfterDml = readRows("SELECT k, v FROM target ORDER BY k");
        requireRows(expectedPostRows, primaryAfterDml, "post-DML primary row witness");
        List<StatefulTransitionContract.Row> indexedAfterDml = readRows(forcedSnapshotSql);
        requireRows(expectedPostRows, indexedAfterDml, "post-DML forced-index row witness");
        initializeTableAst();
        QuerySet afterDmlQueries = renderQuerySet();
        JSONObject afterDml = new JSONObject();
        afterDml.put("stage", "after_dml");
        afterDml.put("dml_returning_rows", rowsJson(List.of(mutationResult)));
        afterDml.put("primary_rows", rowsJson(primaryAfterDml));
        afterDml.put("forced_index_snapshot_sql", forcedSnapshotSql);
        afterDml.put("forced_index_rows", rowsJson(indexedAfterDml));
        afterDml.put("query_evidence", collectQueryEvidence(afterDmlQueries, expectedPostRows, "after_dml"));
        steps.put(afterDml);
        runStockOracle(afterDml, afterDmlQueries);
    }

    private void runStockOracle(JSONObject stage, QuerySet witnessedQueries) throws SQLException {
        state.setSchema(new ArrayList<>(List.of(contractTable)));
        lastQuerySet = witnessedQueries;
        stage.put("oracle", "GeneralQueryPartitioningWhere.check()");
        stage.put("oracle_four_queries", new JSONArray(witnessedQueries.fourQueries));
        try {
            super.check(); // This is the sole oracle verdict; row and plan probes are witnesses only.
        } catch (AssertionError e) {
            stage.put("oracle_outcome", "assertion");
            throw e;
        }
        if (!lastQuerySet.fourQueries.equals(witnessedQueries.fourQueries)) {
            throw new IllegalStateException("WHERE/TLP oracle did not render the witnessed SC-03 query family");
        }
        stage.put("oracle_outcome", "pass");
    }

    private StatefulTransitionContract.Row executeDml() throws SQLException {
        String sql;
        StatefulTransitionContract.Row expected;
        if (variant == StatefulTransitionContract.DmlVariant.UPDATE_INDEXED_KEY) {
            int newValue = mapping.deterministicUpdateValue();
            sql = "UPDATE target SET v = " + newValue + " WHERE k = " + mapping.updateKey + " RETURNING k, v";
            expected = new StatefulTransitionContract.Row(mapping.updateKey, newValue);
        } else {
            sql = "DELETE FROM target WHERE k = " + mapping.deleteKey + " RETURNING k, v";
            expected = new StatefulTransitionContract.Row(mapping.deleteKey, mapping.deleteValue);
        }
        List<StatefulTransitionContract.Row> returned;
        try (Statement statement = state.getConnection().createStatement(); ResultSet result = statement.executeQuery(sql)) {
            returned = readRows(result);
        }
        log(sql, "RETURNING " + rowsJson(returned));
        requireRows(List.of(expected), returned, "DML RETURNING witness");
        return returned.get(0);
    }

    private JSONArray collectQueryEvidence(QuerySet queries, List<StatefulTransitionContract.Row> expectedRows,
            String stageName) throws SQLException {
        List<Long> all = new ArrayList<>();
        List<Long> trueKeys = new ArrayList<>();
        List<Long> falseKeys = new ArrayList<>();
        List<Long> unknownKeys = new ArrayList<>();
        for (StatefulTransitionContract.Row row : expectedRows) {
            all.add((long) row.key);
            if (row.value == null) {
                unknownKeys.add((long) row.key);
            } else if (row.value > mapping.threshold) {
                trueKeys.add((long) row.key);
            } else {
                falseKeys.add((long) row.key);
            }
        }
        Map<String, List<Long>> expected = new LinkedHashMap<>();
        expected.put("original", all);
        expected.put("true", trueKeys);
        expected.put("false", falseKeys);
        expected.put("unknown", unknownKeys);
        JSONArray evidence = new JSONArray();
        for (Map.Entry<String, String> query : queries.named.entrySet()) {
            List<Long> actual = readKeys(query.getValue());
            requireMultiset(expected.get(query.getKey()), actual,
                    stageName + " " + query.getKey() + " SELECT witness");
            String explainSql = "EXPLAIN " + query.getValue();
            List<String> planRows = readSingleColumn(explainSql);
            String planText = String.join("\n", planRows).toLowerCase(Locale.ROOT);
            if (!planText.contains(TARGET_INDEX.toLowerCase(Locale.ROOT))) {
                throw new SQLException(stageName + " " + query.getKey() + " EXPLAIN did not use " + TARGET_INDEX);
            }
            JSONObject item = new JSONObject();
            item.put("stage", stageName);
            item.put("label", query.getKey());
            item.put("sql", query.getValue());
            item.put("rows", longsJson(actual));
            item.put("explain_sql", explainSql);
            item.put("plan_rows", new JSONArray(planRows));
            evidence.put(item);
        }
        return evidence;
    }

    private JSONArray readIndexCatalog() throws SQLException {
        JSONArray rows = new JSONArray();
        try (Statement statement = state.getConnection().createStatement();
                ResultSet result = statement.executeQuery("SHOW INDEX FROM target")) {
            ResultSetMetaData metadata = result.getMetaData();
            while (result.next()) {
                JSONObject row = new JSONObject();
                for (int i = 1; i <= metadata.getColumnCount(); i++) {
                    String value = result.getString(i);
                    row.put(metadata.getColumnLabel(i).toLowerCase(Locale.ROOT),
                            value == null ? JSONObject.NULL : value);
                }
                rows.put(row);
            }
        }
        log("SHOW INDEX FROM target", rows);
        return rows;
    }

    private void validateIndexCatalog(JSONArray rows) throws SQLException {
        List<JSONObject> indexRows = new ArrayList<>();
        List<String> secondaryIndexNames = new ArrayList<>();
        for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.getJSONObject(i);
            String name = row.optString("index_name");
            if (TARGET_INDEX.equals(name)) {
                indexRows.add(row);
            }
            if (!name.isBlank() && !"target_pkey".equals(name) && !secondaryIndexNames.contains(name)) {
                secondaryIndexNames.add(name);
            }
        }
        if (!secondaryIndexNames.equals(List.of(TARGET_INDEX))) {
            throw new SQLException("SHOW INDEX reported unexpected secondary indexes: " + secondaryIndexNames);
        }
        indexRows.sort(Comparator.comparingInt(row -> Integer.parseInt(row.getString("seq_in_index"))));
        if (indexRows.size() != 2 || !"v".equals(indexRows.get(0).getString("column_name"))
                || !"k".equals(indexRows.get(1).getString("column_name"))) {
            throw new SQLException("SHOW INDEX did not report ordinary t_v_k_idx keys in order (v, k)");
        }
        for (JSONObject row : indexRows) {
            if (!truthy(row.optString("non_unique")) || !truthy(row.optString("visible"))) {
                throw new SQLException("SHOW INDEX reports t_v_k_idx as unique or invisible");
            }
        }
    }

    private void initializeTableAst() {
        keyColumn = new GeneralColumn("k", GeneralDataType.INT.get(), true, false);
        valueColumn = new GeneralColumn("v", GeneralDataType.INT.get(), false, true);
        contractTable = new GeneralTable(TARGET_TABLE, List.of(keyColumn, valueColumn), false);
        keyColumn.setTable(contractTable);
        valueColumn.setTable(contractTable);
        state.setSchema(List.of(contractTable));
    }

    private QuerySet renderQuerySet() {
        s = state.getSchema();
        targetTables = new GeneralTables(List.of(contractTable));
        gen = new GeneralTypedExpressionGenerator(state).setColumns(targetTables.getColumns());
        select = new GeneralSelect();
        select.setFetchColumns(List.of(new ColumnReferenceNode<>(keyColumn)));
        select.setJoinList(new ArrayList<>());
        select.setFromList(new ArrayList<>(List.of(new GeneralIndexHintTableReference(contractTable, TARGET_INDEX))));
        select.setWhereClause(null);
        initializeTernaryPredicateVariants();

        String original = GeneralToStringVisitor.asString(select);
        select.setWhereClause(predicate);
        String trueQuery = GeneralToStringVisitor.asString(select);
        select.setWhereClause(negatedPredicate);
        String falseQuery = GeneralToStringVisitor.asString(select);
        select.setWhereClause(isNullPredicate);
        String unknownQuery = GeneralToStringVisitor.asString(select);
        select.setWhereClause(null);
        return new QuerySet(original, trueQuery, falseQuery, unknownQuery);
    }

    @Override
    protected void prepareSelectAndPredicate() {
        QuerySet rendered = renderQuerySet();
        if (lastQuerySet != null && !lastQuerySet.fourQueries.equals(rendered.fourQueries)) {
            throw new IllegalStateException("SC-03 query rendering changed between witness and stock oracle");
        }
        lastQuerySet = rendered;
    }

    @Override
    protected Node<GeneralExpression> generatePredicate() {
        return new NewBinaryOperatorNode<>(new ColumnReferenceNode<>(valueColumn),
                StatefulTransitionContractConstant.of(mapping.threshold), GeneralBinaryComparisonOperator.GREATER);
    }

    @Override
    protected boolean decideOrderBy() {
        return false;
    }

    private String insertSql(List<StatefulTransitionContract.Row> rows) {
        StringBuilder sql = new StringBuilder("INSERT INTO target (k, v) VALUES ");
        for (int i = 0; i < rows.size(); i++) {
            if (i > 0) {
                sql.append(", ");
            }
            StatefulTransitionContract.Row row = rows.get(i);
            sql.append('(').append(row.key).append(", ").append(row.value == null ? "NULL" : row.value).append(')');
        }
        return sql.toString();
    }

    private void execute(String sql, String label) throws SQLException {
        try (Statement statement = state.getConnection().createStatement()) {
            boolean hasResult = statement.execute(sql);
            log(sql, label + ": execute returned " + hasResult);
        }
    }

    private List<StatefulTransitionContract.Row> readRows(String sql) throws SQLException {
        try (Statement statement = state.getConnection().createStatement(); ResultSet result = statement.executeQuery(sql)) {
            List<StatefulTransitionContract.Row> rows = readRows(result);
            log(sql, rowsJson(rows));
            return rows;
        }
    }

    private List<StatefulTransitionContract.Row> readRows(ResultSet result) throws SQLException {
        List<StatefulTransitionContract.Row> rows = new ArrayList<>();
        while (result.next()) {
            int key = result.getInt(1);
            int value = result.getInt(2);
            rows.add(new StatefulTransitionContract.Row(key, result.wasNull() ? null : value));
        }
        rows.sort(Comparator.comparingInt(row -> row.key));
        return rows;
    }

    private List<Long> readKeys(String sql) throws SQLException {
        List<Long> keys = new ArrayList<>();
        try (Statement statement = state.getConnection().createStatement(); ResultSet result = statement.executeQuery(sql)) {
            while (result.next()) {
                keys.add(result.getLong(1));
            }
        }
        log(sql, longsJson(keys));
        return keys;
    }

    private List<String> readSingleColumn(String sql) throws SQLException {
        List<String> rows = new ArrayList<>();
        try (Statement statement = state.getConnection().createStatement(); ResultSet result = statement.executeQuery(sql)) {
            while (result.next()) {
                rows.add(result.getString(1));
            }
        }
        log(sql, new JSONArray(rows));
        return rows;
    }

    private void log(String sql, Object response) {
        state.getLogger().writeCurrent(sql + ";");
        JSONObject item = new JSONObject();
        item.put("sql", sql);
        item.put("response", response instanceof JSONArray || response instanceof JSONObject ? response
                : String.valueOf(response));
        // Main record owns the statements array; attach through a thread-local-free field populated in check().
        if (activeRecord != null) {
            activeRecord.getJSONArray("statements").put(item);
        }
    }

    private JSONObject activeRecord;

    private void appendRecord(JSONObject record) {
        activeRecord = record;
        try {
            Path parent = outputPath.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            synchronized (SEQUENCE_CLAIMED) {
                Files.writeString(outputPath, record.toString() + System.lineSeparator(), StandardCharsets.UTF_8,
                        java.nio.file.StandardOpenOption.CREATE_NEW, java.nio.file.StandardOpenOption.WRITE);
            }
        } catch (IOException e) {
            throw new IllegalStateException("cannot append SC-03 replay record to " + outputPath + ": " + e.getMessage(),
                    e);
        } finally {
            activeRecord = null;
        }
    }

    private static boolean truthy(String value) {
        return "t".equalsIgnoreCase(value) || "true".equalsIgnoreCase(value) || "1".equals(value);
    }

    private static void requireRows(List<StatefulTransitionContract.Row> expected,
            List<StatefulTransitionContract.Row> actual, String label) throws SQLException {
        if (!expected.equals(actual)) {
            throw new SQLException(label + " differs: expected " + expected + ", actual " + actual);
        }
    }

    private static void requireMultiset(List<Long> expected, List<Long> actual, String label) throws SQLException {
        Map<Long, Integer> expectedCounts = counts(expected);
        Map<Long, Integer> actualCounts = counts(actual);
        if (!expectedCounts.equals(actualCounts)) {
            throw new SQLException(label + " differs: expected " + expectedCounts + ", actual " + actualCounts);
        }
    }

    private static Map<Long, Integer> counts(List<Long> values) {
        Map<Long, Integer> out = new HashMap<>();
        for (long value : values) {
            out.merge(value, 1, Integer::sum);
        }
        return out;
    }

    private static JSONArray rowsJson(List<StatefulTransitionContract.Row> rows) {
        JSONArray array = new JSONArray();
        for (StatefulTransitionContract.Row row : rows) {
            JSONArray pair = new JSONArray();
            pair.put(row.key);
            pair.put(row.value == null ? JSONObject.NULL : row.value);
            array.put(pair);
        }
        return array;
    }

    private static JSONArray longsJson(List<Long> values) {
        List<Long> sorted = new ArrayList<>(values);
        Collections.sort(sorted);
        return new JSONArray(sorted);
    }

    private static final class QuerySet {
        private final List<String> fourQueries;
        private final Map<String, String> named;

        QuerySet(String original, String trueQuery, String falseQuery, String unknownQuery) {
            fourQueries = List.of(original, trueQuery, falseQuery, unknownQuery);
            named = new LinkedHashMap<>();
            named.put("original", original);
            named.put("true", trueQuery);
            named.put("false", falseQuery);
            named.put("unknown", unknownQuery);
        }
    }

    /** Keeps the predicate threshold as a typed INT expression node. */
    private static final class StatefulTransitionContractConstant {
        static Node<GeneralExpression> of(int value) {
            return sqlancer.general.ast.GeneralConstant.createIntConstant(value);
        }
    }
}
