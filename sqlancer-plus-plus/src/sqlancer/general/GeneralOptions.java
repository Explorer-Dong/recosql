package sqlancer.general;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import com.beust.jcommander.Parameter;
import com.beust.jcommander.Parameters;

import sqlancer.DBMSSpecificOptions;
import sqlancer.DatabaseEngineFactory;
import sqlancer.OracleFactory;
import sqlancer.common.oracle.CompositeTestOracle;
import sqlancer.common.oracle.TestOracle;
import sqlancer.general.GeneralProvider.GeneralGlobalState;
import sqlancer.general.GeneralSchema.GeneralTable;
import sqlancer.general.stateful.StatefulContractOracle;
import sqlancer.general.oracle.GeneralFuzzingOracle;
import sqlancer.general.oracle.GeneralNoRECOracle;
import sqlancer.general.oracle.GeneralQueryPartitioningWhere;

@Parameters(commandDescription = "General")
public class GeneralOptions implements DBMSSpecificOptions<GeneralOptions.GeneralOracleFactory> {

    @Parameter(names = "--test-not-null", description = "Allow generating NOT NULL constraints in tables", arity = 1)
    public boolean testNotNullConstraints = true;

    @Parameter(names = "--test-int-constants", description = "Allow generating INTEGER constants", arity = 1)
    public boolean testIntConstants = true;

    @Parameter(names = "--test-varchar-constants", description = "Allow generating VARCHAR constants", arity = 1)
    public boolean testStringConstants = true;

    @Parameter(names = "--test-boolean-constants", description = "Allow generating boolean constants", arity = 1)
    public boolean testBooleanConstants = true;

    @Parameter(names = "--test-indexes", description = "Allow explicit (i.e. CREATE INDEX) and implicit (i.e., UNIQUE and PRIMARY KEY) indexes", arity = 1)
    public boolean testIndexes = true;

    @Parameter(names = "--test-random-commands", description = "The maximum number of random commands that are issued for a database", arity = 1)
    public boolean testRandomCommands;

    @Parameter(names = "--max-num-views", description = "The maximum number of views that can be generated for a database", arity = 1)
    public int maxNumViews = 1;

    @Parameter(names = "--max-num-updates", description = "The maximum number of UPDATE statements that are issued for a database", arity = 1)
    public int maxNumUpdates = 5;

    @Parameter(names = "--enable-error-handling", description = "Enable error handling", arity = 1)
    public boolean enableErrorHandling = true;

    @Parameter(names = "--oracle")
    public List<GeneralOracleFactory> oracles = Arrays.asList(GeneralOracleFactory.WHERE);

    @Parameter(names = "--enable-feedback", description = "Enable feedback for generator", arity = 1)
    public boolean enableFeedback = true;

    @Parameter(names = "--untype-expr", description = "Allow untyped expressions", arity = 1)
    public boolean untypeExpr;

    @Parameter(names = "--norec-exclude-not", description = "In MonetDB NoREC, resample predicates containing NOT to avoid a known bug signature", arity = 1)
    public boolean norecExcludeNot;

    @Parameter(names = "--database-table-delim", description = "The delimiter for database tables", arity = 1)
    public String dbTableDelim = "_";

    @Parameter(names = "--use-deduplicator", description = "Use the deduplicator")
    public boolean useDeduplicator;

    @Parameter(names = "--compatible-with", description = "The popupar DBMS to be compatible with")
    public String compatibleWith = "";

    @Parameter(names = "--use-retrieval-augmentation", description = "Enable The retrieval augmentation", arity = 1)
    public boolean useRetrievalAugmentation = true;

    @Parameter(names = "--enable-statement-learning", description = "Enable learning statement-level features", arity = 1)
    public boolean enableStatementLearning = true;

    @Parameter(names = "--enable-datatype-learning", description = "Enable learning data types", arity = 1)
    public boolean enableDatatypeLearning = true;

    @Parameter(names = "--enable-expression-learning", description = "Enable learning functions and operators", arity = 1)
    public boolean enableExpressionLearning = true;

    @Parameter(names = "--enable-clause-learning", description = "Enable learning clause-level features", arity = 1)
    public boolean enableClauseLearning = true;

    @Parameter(names = "--enable-direct-validation", description = "Validate newly learned fragments on the target DBMS", arity = 1)
    public boolean enableDirectValidation;

    @Parameter(names = "--enable-fragment-repair", description = "Feed rejected validation fragments back into the next learning prompt", arity = 1)
    public boolean enableFragmentRepair;

    @Parameter(names = "--enable-repair-advice", description = "Summarize validation failures and add structured positive repair advice to repair prompts", arity = 1)
    public boolean enableRepairAdvice;

    @Parameter(names = "--enable-sketch-triage", description = "Stop learning fragment classes whose sketch head is rejected by the DBMS parser", arity = 1)
    public boolean enableSketchTriage;

    @Parameter(names = "--enable-signature-filter", description = "Skip learned function fragments whose name or name/arity pair already failed signature validation", arity = 1)
    public boolean enableSignatureFilter;

    @Parameter(names = "--enable-contract-summary", description = "Inject compact learned dialect contracts into subsequent learning prompts", arity = 1)
    public boolean enableContractSummary;

    @Parameter(names = "--enable-contract-arity-summary", description = "Include rejected function name/arity pairs in the compact contract prompt summary", arity = 1)
    public boolean enableContractAritySummary;

    @Parameter(names = "--contract-bank", description = "Directory of persistent dialect contract banks; loaded before the first learning round and appended when new contracts are learned", arity = 1)
    public String contractBank;

    @Parameter(names = "--enable-positive-contracts", description = "Track functions that passed validation and inject them as a known_working_functions whitelist", arity = 1)
    public boolean enablePositiveContracts;

    @Parameter(names = "--whitelist-explore-quota", description = "When injecting the function whitelist, require this many candidates outside the list to preserve exploration", arity = 1)
    public int whitelistExploreQuota = 0;

    @Parameter(names = "--expr-early-stop-percent", description = "Percent chance that an expression node terminates early as a leaf; 10 is the baseline distribution", arity = 1)
    public int exprEarlyStopPercent = 10;

    @Parameter(names = "--expr-compose-percent", description = "Percent chance per level of choosing a composite node (FUNC/CAST/CASE/BINOP); 10 is the baseline distribution", arity = 1)
    public int exprComposePercent = 10;

    @Parameter(names = "--initial-expression-depth", description = "Warm-start lower bound for the per-run expression depth schedule; 0 keeps the baseline schedule that starts at 1", arity = 1)
    public int initialExpressionDepth = 0;

    @Parameter(names = "--enable-adaptive-depth", description = "Evolve expr-compose/early-stop knobs per database round from recent query-pair executability (thermostat between baseline and pilot-deep bounds)", arity = 1)
    public boolean enableAdaptiveDepth;

    @Parameter(names = "--random-clause-fragments", description = "Randomly omit learned CREATE TABLE clause fragments", arity = 1)
    public boolean randomClauseFragments;

    @Parameter(names = "--learning-interval-seconds", description = "Minimum interval between offline Codex task requests")
    public int learningIntervalSeconds = 60;

    @Parameter(names = "--interaction-rules", description = "Directory of frozen interaction rule JSON files; enables interaction mode when set (research plan: feature interaction)")
    public String interactionRules;

    @Parameter(names = "--interaction-arm", description = "Interaction arm: B (random data), C (fixed heuristic data), D (rule witness constraints)")
    public String interactionArm = "D";

    @Parameter(names = "--interaction-out", description = "Output directory for interaction case JSONL records")
    public String interactionOut;

    @Parameter(names = "--interaction-run-id", description = "Run identifier recorded in every case record")
    public String interactionRunId = "";

    @Parameter(names = "--interaction-max-cases", description = "Maximum number of interaction cases per process; -1 is unbounded", arity = 1)
    public int interactionMaxCases = -1;

    @Parameter(names = "--interaction-replay-file", description = "Replay a single recorded case (JSON with rule_id, arm, seed, case_index)")
    public String interactionReplayFile;

    @Parameter(names = "--stateful-contract-file", description = "Replay one SHA-pinned finite stateful transition contract")
    public String statefulContractFile;

    @Parameter(names = "--stateful-contract-case", description = "SC-03 mapping and DML variant, for example state-A:update")
    public String statefulContractCase = "state-A:update";

    @Parameter(names = "--stateful-contract-out", description = "JSONL output path for the single stateful contract replay")
    public String statefulContractOut;

    public boolean isStatefulContractEnabled() {
        return statefulContractFile != null && !statefulContractFile.isBlank();
    }

    public boolean isLearningEnabled(GeneralLearningManager.SQLFeature feature) {
        switch (feature) {
        case COMMAND:
            // Statement fragments have no isolated DBMS validation query yet. Do
            // not spend Codex tasks on candidates that direct validation must reject.
            return enableStatementLearning && !enableDirectValidation;
        case DATATYPE:
            return enableDatatypeLearning;
        case FUNCTION:
        case OPERATOR:
            return enableExpressionLearning;
        case CLAUSE:
            return enableClauseLearning;
        default:
            throw new AssertionError(feature);
        }
    }

    public enum GeneralOracleFactory implements OracleFactory<GeneralGlobalState> {
        NOREC {

            @Override
            public TestOracle<GeneralGlobalState> create(GeneralGlobalState globalState) throws SQLException {
                rejectStatefulContractMode(globalState);
                return new GeneralNoRECOracle(globalState);
            }

        },
        WHERE {
            @Override
            public TestOracle<GeneralGlobalState> create(GeneralGlobalState globalState) throws SQLException {
                if (globalState.getDbmsSpecificOptions().isStatefulContractEnabled()) {
                    if (globalState.getDbmsSpecificOptions().interactionRules != null) {
                        throw new IllegalArgumentException("SC-03 replay cannot be combined with interaction mode");
                    }
                    return new StatefulContractOracle(globalState);
                }
                if (globalState.getDbmsSpecificOptions().interactionRules != null) {
                    return new sqlancer.general.interaction.InteractionQueryPartitioningWhere(globalState);
                }
                return new GeneralQueryPartitioningWhere(globalState);
            }
        },
        QUERY_PARTITIONING {
            @Override
            public TestOracle<GeneralGlobalState> create(GeneralGlobalState globalState) throws SQLException {
                rejectStatefulContractMode(globalState);
                List<TestOracle<GeneralGlobalState>> oracles = new ArrayList<>();
                oracles.add(new GeneralQueryPartitioningWhere(globalState));
                return new CompositeTestOracle<GeneralGlobalState>(oracles, globalState);
            }
        },
        FUZZING {
            @Override
            public TestOracle<GeneralGlobalState> create(GeneralGlobalState globalState) throws SQLException {
                rejectStatefulContractMode(globalState);
                return new GeneralFuzzingOracle(globalState);
            }
        };

        private static void rejectStatefulContractMode(GeneralGlobalState state) {
            if (state.getDbmsSpecificOptions().isStatefulContractEnabled()) {
                throw new IllegalArgumentException("SC-03 replay requires the single WHERE oracle");
            }
        }

    };

    @Parameter(names = "--database-engine")
    public GeneralDatabaseEngineFactory databaseEngine = GeneralDatabaseEngineFactory.CRATE;

    public enum GeneralDatabaseEngineFactory implements DatabaseEngineFactory<GeneralGlobalState> {
        CRATE {
            @Override
            public void syncData(GeneralGlobalState globalState) throws SQLException {
                for (GeneralTable table : globalState.getSchema().getDatabaseTablesWithoutViews()) {
                    try (Statement s = globalState.getConnection().createStatement()) {
                        s.execute(String.format("REFRESH TABLE %s", table.getName()));
                        globalState.getState().logStatement(String.format("REFRESH TABLE %s", table.getName()));
                    } catch (SQLException e) {
                        // ignore
                    }
                }
            }
        },
        FIREBIRD,
        MYSQL,
        DOLT,
        RISINGWAVE {
            @Override
            public Connection cleanOrSetUpDatabase(GeneralGlobalState globalState, String databaseName)
                    throws SQLException {
                Connection conn = DriverManager.getConnection(getJDBCString(globalState));
                setIsNewSchema(false);
                for (int i = 0; i < 100; i++) {
                    try (Statement s = conn.createStatement()) {
                        s.execute(String.format("DROP TABLE %s_t%d", databaseName, i));
                    } catch (SQLException e1) {
                    }
                    globalState.getState().logStatement(String.format("DROP TABLE %s_t%d", databaseName, i));
                    try (Statement s = conn.createStatement()) {
                        s.execute(String.format("DROP VIEW %s_v%d", databaseName, i));
                    } catch (SQLException e1) {
                    }
                    globalState.getState().logStatement(String.format("DROP VIEW %s_v%d", databaseName, i));
                }
                try (Statement s = conn.createStatement()) {
                    s.execute("set query_mode to local;");
                    globalState.getState().logStatement("set query_mode to local;");
                }
                return conn;
            }

            @Override
            public void syncData(GeneralGlobalState globalState) throws SQLException {
                try (Statement s = globalState.getConnection().createStatement()) {
                    s.execute(String.format("FLUSH;"));
                    globalState.getState().logStatement(String.format("FLUSH;"));
                } catch (SQLException e) {
                    // ignore
                }
            }
        },
        // Special case: file-based database with system property support
        DUCKDB {
            @Override
            public String getJDBCString(GeneralGlobalState globalState) {
                // Allow system property override for database file path
                String dbFile = System.getProperty("duckdb.database.file");
                if (dbFile != null) {
                    return "jdbc:duckdb:" + dbFile;
                }
                return GeneralJdbcConfigLoader.getProperty(name(), "url");
            }

            @Override
            public Connection cleanOrSetUpDatabase(GeneralGlobalState globalState, String databaseName)
                    throws SQLException {
                return DriverManager.getConnection(getJDBCString(globalState));
            }
        },
        POSTGRESQL {
            @Override
            public Connection cleanOrSetUpDatabase(GeneralGlobalState globalState, String databaseName)
                    throws SQLException {
                Connection conn = DriverManager.getConnection(getJDBCString(globalState));
                setIsNewSchema(false);
                for (int i = 0; i < 100; i++) {
                    try (Statement s = conn.createStatement()) {
                        s.execute(String.format("DROP TABLE %s_t%d", databaseName, i));
                    } catch (SQLException e1) {
                    }
                    try (Statement s = conn.createStatement()) {
                        s.execute(String.format("DROP VIEW %s_v%d", databaseName, i));
                    } catch (SQLException e1) {
                    }
                }
                try (Statement s = conn.createStatement()) {
                    s.execute("set statement_timeout to 5000;");
                    globalState.getState().logStatement("set statement_timeout to 5000;");
                }
                return conn;
            }
        },
        MATERIALIZE,
        COCKROACHDB {
            @Override
            public Connection cleanOrSetUpDatabase(GeneralGlobalState globalState, String databaseName)
                    throws SQLException {
                Connection conn = DriverManager.getConnection(getJDBCString(globalState));
                Statement s = conn.createStatement();
                s.execute("DROP DATABASE IF EXISTS " + databaseName);
                globalState.getState().logStatement("DROP DATABASE IF EXISTS " + databaseName);
                s.execute("CREATE DATABASE " + databaseName);
                globalState.getState().logStatement("CREATE DATABASE " + databaseName);
                s.execute("USE " + databaseName);
                globalState.getState().logStatement("USE " + databaseName);
                setIsNewSchema(true);
                s.execute("SET CLUSTER SETTING debug.panic_on_failed_assertions = true;");
                globalState.getState().logStatement("SET CLUSTER SETTING debug.panic_on_failed_assertions = true;");
                s.execute("SET CLUSTER SETTING diagnostics.reporting.enabled    = false;");
                globalState.getState().logStatement("SET CLUSTER SETTING diagnostics.reporting.enabled    = false;");
                s.execute("SET CLUSTER SETTING diagnostics.reporting.send_crash_reports = false;");
                globalState.getState()
                        .logStatement("SET CLUSTER SETTING diagnostics.reporting.send_crash_reports = false;");
                // table-churn fuzzing workload: automatic statistics thrash on dropped tables
                // (matching the DBMS's own CI practice for test clusters)
                s.execute("SET CLUSTER SETTING sql.stats.automatic_collection.enabled = false;");
                globalState.getState()
                        .logStatement("SET CLUSTER SETTING sql.stats.automatic_collection.enabled = false;");
                s.execute("SET CLUSTER SETTING sql.stats.forecasts.enabled = false;");
                globalState.getState().logStatement("SET CLUSTER SETTING sql.stats.forecasts.enabled = false;");
                return conn;
            }
        },
        TIDB,
        // Special case: file-based in-memory database with dynamic database name
        SQLITE {
            @Override
            public String getJDBCString(GeneralGlobalState globalState) {
                return GeneralJdbcConfigLoader.getProperty(name(), "url")
                        .replace("{dbname}", globalState.getDatabaseName());
            }

            @Override
            public Connection cleanOrSetUpDatabase(GeneralGlobalState globalState, String databaseName)
                    throws SQLException {
                return DriverManager.getConnection(getJDBCString(globalState));
            }
        },
        UMBRA {
            @Override
            public Connection cleanOrSetUpDatabase(GeneralGlobalState globalState, String databaseName)
                    throws SQLException {
                Connection conn = DriverManager.getConnection(getJDBCString(globalState));
                setIsNewSchema(false);
                for (int i = 0; i < 100; i++) {
                    try (Statement s = conn.createStatement()) {
                        s.execute(String.format("DROP TABLE %s_t%d", databaseName, i));
                    } catch (SQLException e1) {
                    }
                    try (Statement s = conn.createStatement()) {
                        s.execute(String.format("DROP VIEW %s_v%d", databaseName, i));
                    } catch (SQLException e1) {
                    }
                }
                try (Statement s = conn.createStatement()) {
                    s.execute("set debug.storage = 'P';");
                    globalState.getState().logStatement("set debug.storage = 'P';");
                }
                return conn;
            }
        },
        MARIADB,
        IMMUDB,
        QUESTDB,
        PERCONA,
        VIRTUOSO,
        MONETDB {
            @Override
            public Connection cleanOrSetUpDatabase(GeneralGlobalState globalState, String databaseName)
                    throws SQLException {
                Connection conn = DriverManager.getConnection(getJDBCString(globalState));
                setIsNewSchema(false);
                for (int i = 0; i < 100; i++) {
                    try (Statement s = conn.createStatement()) {
                        s.execute(String.format("DROP TABLE %s_t%d CASCADE", databaseName, i));
                    } catch (SQLException e1) {
                    }
                    try (Statement s = conn.createStatement()) {
                        s.execute(String.format("DROP VIEW %s_v%d CASCADE", databaseName, i));
                    } catch (SQLException e1) {
                    }
                }
                return conn;
            }
        },
        // Special case: file-based database with dynamic database name
        H2 {
            @Override
            public String getJDBCString(GeneralGlobalState globalState) {
                return GeneralJdbcConfigLoader.getProperty(name(), "url")
                        .replace("{dbname}", globalState.getDatabaseName());
            }

            @Override
            public Connection cleanOrSetUpDatabase(GeneralGlobalState globalState, String databaseName)
                    throws SQLException {
                Connection conn = DriverManager.getConnection(getJDBCString(globalState));
                conn.createStatement().execute("DROP ALL OBJECTS DELETE FILES");
                conn.close();
                conn = DriverManager.getConnection(getJDBCString(globalState));
                return conn;
            }
        },
        CLICKHOUSE {
            @Override
            public Connection cleanOrSetUpDatabase(GeneralGlobalState globalState, String databaseName)
                    throws SQLException {
                Connection conn = DriverManager.getConnection(getJDBCString(globalState));
                setIsNewSchema(false);
                String dbTableDelim = globalState.getDbmsSpecificOptions().dbTableDelim;
                for (int i = 0; i < 100; i++) {
                    try (Statement s = conn.createStatement()) {
                        s.execute(String.format("DROP TABLE %s%st%d", databaseName, dbTableDelim, i));
                    } catch (SQLException e1) {
                    }
                    try (Statement s = conn.createStatement()) {
                        s.execute(String.format("DROP VIEW %s%sv%d", databaseName, dbTableDelim, i));
                    } catch (SQLException e1) {
                    }
                }
                return conn;
            }
        },
        VITESS {
            @Override
            public Connection cleanOrSetUpDatabase(GeneralGlobalState globalState, String databaseName)
                    throws SQLException {
                Connection conn = DriverManager.getConnection(getJDBCString(globalState));
                setIsNewSchema(false);
                // since vitess create database requires a lot of time
                try (Statement s = conn.createStatement()) {
                    s.execute("CREATE DATABASE IF NOT EXISTS " + databaseName);
                    globalState.getState().logStatement("CREATE DATABASE IF NOT EXISTS " + databaseName);
                    s.execute("USE " + databaseName);
                    globalState.getState().logStatement("USE " + databaseName);
                } catch (Exception e) {
                    // TODO: handle exception
                }
                for (int i = 0; i < 100; i++) {
                    try (Statement s = conn.createStatement()) {
                        s.execute(String.format("DROP TABLE %s_t%d CASCADE", databaseName, i));
                    } catch (SQLException e1) {
                    }
                    try (Statement s = conn.createStatement()) {
                        s.execute(String.format("DROP VIEW %s_v%d CASCADE", databaseName, i));
                    } catch (SQLException e1) {
                    }
                }
                return conn;
            }
        },
        PRESTO {
            @Override
            public Connection cleanOrSetUpDatabase(GeneralGlobalState globalState, String databaseName)
                    throws SQLException {
                Connection conn = DriverManager.getConnection(getJDBCString(globalState));
                for (int i = 0; i < 100; i++) {
                    try (Statement s = conn.createStatement()) {
                        s.execute(String.format("DROP TABLE IF EXISTS MEMORY.%s.t%d", databaseName, i));
                    } catch (SQLException e1) {
                    }
                    try (Statement s = conn.createStatement()) {
                        s.execute(String.format("DROP VIEW IF EXISTS MEMORY.%s.v%d", databaseName, i));
                    } catch (SQLException e1) {
                    }
                }
                try (Statement s = conn.createStatement()) {
                    s.execute("DROP SCHEMA IF EXISTS MEMORY." + databaseName);
                    globalState.getState().logStatement("DROP SCHEMA IF EXISTS MEMORY." + databaseName);
                    s.execute("CREATE SCHEMA MEMORY." + databaseName);
                    globalState.getState().logStatement("CREATE SCHEMA MEMORY." + databaseName);
                    s.execute("USE MEMORY." + databaseName);
                    globalState.getState().logStatement("USE MEMORY." + databaseName);
                    setIsNewSchema(true);
                } catch (SQLException e) {
                    setIsNewSchema(false);
                    e.printStackTrace();
                }
                return conn;
            }
        },
        ORACLE,
        CEDARDB {
            @Override
            public Connection cleanOrSetUpDatabase(GeneralGlobalState globalState, String databaseName)
                    throws SQLException {
                Connection conn = DriverManager.getConnection(getJDBCString(globalState));
                setIsNewSchema(false);
                for (int i = 0; i < 100; i++) {
                    try (Statement s = conn.createStatement()) {
                        s.execute(String.format("DROP TABLE %s_t%d CASCADE", databaseName, i));
                    } catch (SQLException e1) {
                    }
                    try (Statement s = conn.createStatement()) {
                        s.execute(String.format("DROP VIEW %s_v%d CASCADE", databaseName, i));
                    } catch (SQLException e1) {
                    }
                }
                try (Statement s = conn.createStatement()) {
                    s.execute("SET implicit_cross_products = ON;");
                    globalState.getState().logStatement("SET implicit_cross_products = ON;");
                }
                return conn;
            }
        },
        OCEANBASE;

        private boolean isNewSchema = true;

        /**
         * Default implementation that builds JDBC URL from configuration file.
         * Special cases (SQLITE, DUCKDB, H2) should override this method.
         */
        @Override
        public String getJDBCString(GeneralGlobalState globalState) {
            String url = GeneralJdbcConfigLoader.buildJdbcUrl(name(), globalState.getOptions());
            if (globalState.getOptions().debugLogs()) {
                System.out.println("Connecting to " + url);
            }
            return url;
        }

        @Override
        public boolean isNewSchema() {
            return isNewSchema;
        }

        public void setIsNewSchema(boolean isNewSchema) {
            this.isNewSchema = isNewSchema;
        }

        public String getDropTableStatement(String tableName) {
            return String.format("DROP TABLE %s", tableName);
        }

        @Override
        public Connection cleanOrSetUpDatabase(GeneralGlobalState globalState, String databaseName)
                throws SQLException {
            Connection conn = DriverManager.getConnection(getJDBCString(globalState));
            try (Statement s = conn.createStatement()) {
                s.execute("DROP DATABASE IF EXISTS " + databaseName);
                globalState.getState().logStatement("DROP DATABASE IF EXISTS " + databaseName);
                s.execute("CREATE DATABASE " + databaseName);
                globalState.getState().logStatement("CREATE DATABASE " + databaseName);
                s.execute("USE " + databaseName);
                globalState.getState().logStatement("USE " + databaseName);
                isNewSchema = true;
            } catch (SQLException e) {
                isNewSchema = false;
                String dbTableDelim = globalState.getDbmsSpecificOptions().dbTableDelim;
                for (int i = 0; i < 100; i++) {
                    try (Statement s = conn.createStatement()) {
                        s.execute(String.format("DROP TABLE %s%st%d", databaseName, dbTableDelim, i));
                    } catch (SQLException e1) {
                    }
                    try (Statement s = conn.createStatement()) {
                        s.execute(String.format("DROP VIEW %s%sv%d", databaseName, dbTableDelim, i));
                    } catch (SQLException e1) {
                    }
                }
            }
            return conn;
        }

        @Override
        public void syncData(GeneralGlobalState globalState) throws SQLException {
        }

    }

    @Override
    public List<GeneralOracleFactory> getTestOracleFactory() {
        return oracles;
    }

    public GeneralDatabaseEngineFactory getDatabaseEngineFactory() {
        return databaseEngine;
    }

}
