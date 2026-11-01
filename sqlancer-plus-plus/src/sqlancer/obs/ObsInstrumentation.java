package sqlancer.obs;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.json.JSONObject;

import sqlancer.MainOptions;
import sqlancer.common.oracle.CompositeTestOracle;
import sqlancer.common.oracle.TestOracle;

/**
 * Records per-round raw counts, timestamps, oracle shape vectors and violation events as JSONL.
 * Codex task execution happens outside the fuzzer process and is recorded in its task/result files.
 * Every method is a no-op
 * unless --enable-obs-instrumentation is set, and instrumentation failures must never escape
 * into the fuzzing path.
 */
public final class ObsInstrumentation {

    private static volatile boolean enabled;
    private static Path outputDir;
    private static String runId = "";
    private static String segmentId = "";
    private static final AtomicInteger ROUND_SEQ = new AtomicInteger();
    private static final ThreadLocal<RoundContext> ROUND = new ThreadLocal<>();

    private ObsInstrumentation() {
    }

    private static final class RoundContext {
        final int roundId = ROUND_SEQ.incrementAndGet();
        static final ThreadLocal<Integer> DATABASES_ON_THREAD = ThreadLocal.withInitial(() -> 0);
        final String databaseName;
        final long startMs = System.currentTimeMillis();
        final Map<String, long[]> oracleChecks = new LinkedHashMap<>(); // name -> {attempted, executed, passed}
        long statementExecMs;
        long llmMs; // preserved in the metrics schema; offline Codex work is measured outside this process
        long statementsAttempted;
        long statementsSucceeded;
        int checkIndexInRound;
        final int databaseRoundInSegment;

        RoundContext(String databaseName) {
            this.databaseName = databaseName;
            DATABASES_ON_THREAD.set(DATABASES_ON_THREAD.get() + 1);
            this.databaseRoundInSegment = DATABASES_ON_THREAD.get();
        }

        long[] counters(String oracleName) {
            return oracleChecks.computeIfAbsent(oracleName, k -> new long[3]);
        }
    }

    public static void configure(MainOptions options) {
        enabled = options.enableObsInstrumentation();
        if (!enabled) {
            return;
        }
        outputDir = Paths.get(options.getObsOutputDir());
        try {
            Files.createDirectories(outputDir);
            runId = options.getObsRunId();
            segmentId = options.getObsSegmentId();
            JSONObject header = new JSONObject(new LinkedHashMap<String, Object>()).put("event", "run-start")
                    .put("start_ms", System.currentTimeMillis()).put("random_seed", options.getRandomSeed())
                    .put("num_queries", options.getNrQueries())
                    .put("max_generated_databases", options.getMaxGeneratedDatabases()).put("run_id", runId)
                    .put("segment_id", segmentId);
            append("obs-run.jsonl", header.toString());
            OfsTracker.configure(options);
            sqlancer.edge.EdgeTracker.configure(options);
            System.out.println("[obs] instrumentation enabled, output dir: " + outputDir.toAbsolutePath());
        } catch (Exception e) {
            System.err.println("[obs] failed to initialize output dir, instrumentation disabled: " + e.getMessage());
            enabled = false;
        }
    }

    public static boolean enabled() {
        return enabled;
    }

    public static int currentRoundId() {
        RoundContext ctx = ROUND.get();
        return ctx == null ? -1 : ctx.roundId;
    }

    public static void beginRound(String databaseName) {
        if (!enabled) {
            return;
        }
        ROUND.set(new RoundContext(databaseName));
    }

    public static void onStatement(long execMs, boolean success) {
        RoundContext ctx = ROUND.get();
        if (!enabled || ctx == null) {
            return;
        }
        ctx.statementExecMs += execMs;
        if (success) {
            ctx.statementsSucceeded++;
        }
        ctx.statementsAttempted++;
    }

    public static String oracleName(TestOracle<?> oracle) {
        if (oracle instanceof CompositeTestOracle) {
            return ((CompositeTestOracle<?>) oracle).obsNextOracleName();
        }
        return oracle.getClass().getSimpleName();
    }

    /** Counts the check attempt for an already-resolved oracle name (may throw the sanity hook). */
    public static void onOracleCheckAttempted(String oracleName) {
        RoundContext ctx = ROUND.get();
        if (!enabled || ctx == null) {
            return;
        }
        ctx.counters(oracleName)[0]++;
        ctx.checkIndexInRound++;
        throwIfTestViolationRequested(ctx);
    }

    public static void onOracleCheckExecuted(String oracleName) {
        RoundContext ctx = ROUND.get();
        if (!enabled || ctx == null) {
            return;
        }
        ctx.counters(oracleName)[1]++;
    }

    public static void onOracleCheckPassed(String oracleName) {
        RoundContext ctx = ROUND.get();
        if (!enabled || ctx == null) {
            return;
        }
        ctx.counters(oracleName)[2]++;
    }

    /**
     * Sanity-test hook (stage-1 item e): OBS_TEST_VIOLATION_AT_CHECK=<global check number> makes
     * exactly that check fail with an AssertionError so the violation-continuation path can be
     * exercised deterministically. The variable is unset in every real run; it never alters oracle
     * semantics, only injects a failure at the check-loop boundary for infrastructure validation.
     */
    private static final AtomicLong CHECK_SEQ_GLOBAL = new AtomicLong();

    private static void throwIfTestViolationRequested(RoundContext ctx) {
        String spec = System.getenv("OBS_TEST_VIOLATION_AT_CHECK");
        if (spec == null || spec.isBlank()) {
            return;
        }
        try {
            long target = Long.parseLong(spec.trim());
            if (CHECK_SEQ_GLOBAL.incrementAndGet() == target) {
                throw new AssertionError("[obs-test] synthetic violation for sanity item e)");
            }
        } catch (NumberFormatException ignored) {
            // malformed hook value: ignore
        }
    }


    public static void onShape(String oracle, Map<String, Object> shape) {
        if (!enabled) {
            return;
        }
        RoundContext ctx = ROUND.get();
        Map<String, Object> record = new LinkedHashMap<>();
        record.put("event", "shape");
        record.put("run_id", runId);
        record.put("segment_id", segmentId);
        record.put("database_round_id", ctx == null ? -1 : ctx.databaseRoundInSegment);
        record.put("oracle_check_index", ctx == null ? -1 : ctx.checkIndexInRound);
        record.put("query_id",
                ctx == null ? "none" : segmentId + "-r" + ctx.databaseRoundInSegment + "-c" + ctx.checkIndexInRound);
        record.put("oracle_type", oracle);
        record.put("shape_schema_version", 1);
        record.put("shape", shape);
        OfsTracker.recordShape(shape);
        append("obs-shapes.jsonl", new JSONObject(record).toString());
    }

    /** ofs1 events (graduation and derived steering diagnostics) → obs-ofs.jsonl. */
    public static void onOfsEvent(Map<String, Object> fields) {
        if (!enabled) {
            return;
        }
        append("obs-ofs.jsonl", new JSONObject(fields).toString());
    }

    public static String currentRunId() {
        return runId;
    }

    public static String currentSegmentId() {
        return segmentId;
    }

    /** Stage-2 state signal: per-round learned-state sizes (fragment pools + contract counts). */
    public static void onState(java.util.Map<String, Integer> stateCounts) {
        if (!enabled) {
            return;
        }
        RoundContext ctx = ROUND.get();
        java.util.Map<String, Object> record = new java.util.LinkedHashMap<>();
        record.put("event", "state");
        record.put("run_id", runId);
        record.put("segment_id", segmentId);
        record.put("round", ctx == null ? -1 : ctx.roundId);
        record.put("database_round_id", ctx == null ? -1 : ctx.databaseRoundInSegment);
        record.put("state", stateCounts);
        append("obs-state.jsonl", new JSONObject(record).toString());
    }

    public static void onViolation(String databaseName, String oracleName, String message, boolean continued) {
        if (!enabled) {
            return;
        }
        RoundContext ctx = ROUND.get();
        Map<String, Object> record = new LinkedHashMap<>();
        record.put("event", "violation");
        record.put("run_id", runId);
        record.put("segment_id", segmentId);
        record.put("round", ctx == null ? -1 : ctx.roundId);
        record.put("database", databaseName);
        record.put("oracle", oracleName);
        record.put("message", message);
        record.put("continued", continued);
        append("obs-violations.jsonl", new JSONObject(record).toString());
    }

    /**
     * Ends the current round on this thread and writes the A1/A2 record. Statement and query-pair
     * counts are read from the per-round generator table (GeneralGlobalState handler); per-oracle
     * check counters come from the instrumented check loop.
     */
    public static void endRound(Object stateObj, String status) {
        RoundContext ctx = ROUND.get();
        if (!enabled || ctx == null) {
            return;
        }
        ROUND.remove();
        long statementsAttempted = ctx.statementsAttempted;
        long statementsSucceeded = ctx.statementsSucceeded;
        long queryPairsAttempted = 0;
        long queryPairsSucceeded = 0;
        if (stateObj instanceof sqlancer.general.GeneralProvider.GeneralGlobalState) {
            for (sqlancer.general.GeneralErrorHandler.GeneratorInfo info : ((sqlancer.general.GeneralProvider.GeneralGlobalState) stateObj)
                    .getHandler().getRoundGeneratorEntries()) {
                if (info.isQuery()) {
                    queryPairsAttempted++;
                    if (info.getStatus()) {
                        queryPairsSucceeded++;
                    }
                } else {
                    statementsAttempted++;
                    if (info.getStatus()) {
                        statementsSucceeded++;
                    }
                }
            }
        }
        Map<String, Object> oracleChecks = new LinkedHashMap<>();
        for (Map.Entry<String, long[]> e : ctx.oracleChecks.entrySet()) {
            Map<String, Object> c = new LinkedHashMap<>();
            c.put("attempted", e.getValue()[0]);
            c.put("executed", e.getValue()[1]);
            c.put("passed", e.getValue()[2]);
            oracleChecks.put(e.getKey(), c);
        }
        Map<String, Object> record = new LinkedHashMap<>();
        record.put("event", "round");
        record.put("run_id", runId);
        record.put("segment_id", segmentId);
        record.put("round", ctx.roundId);
        record.put("database_round_id", ctx.databaseRoundInSegment);
        record.put("database", ctx.databaseName);
        record.put("status", status);
        record.put("start_ms", ctx.startMs);
        record.put("end_ms", System.currentTimeMillis());
        record.put("db_exec_ms", ctx.statementExecMs);
        record.put("llm_ms", ctx.llmMs);
        record.put("statements_attempted", statementsAttempted);
        record.put("statements_succeeded", statementsSucceeded);
        record.put("query_pairs_attempted", queryPairsAttempted);
        record.put("query_pairs_succeeded", queryPairsSucceeded);
        record.put("oracle_checks", oracleChecks);
        append("obs-metrics.jsonl", new JSONObject(record).toString());
    }

    public static synchronized void append(String fileName, String line) {
        try {
            Files.write(outputDir.resolve(fileName), (line + "\n").getBytes(StandardCharsets.UTF_8),
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            System.err.println("[obs] failed to write " + fileName + ": " + e.getMessage());
        }
    }
}
