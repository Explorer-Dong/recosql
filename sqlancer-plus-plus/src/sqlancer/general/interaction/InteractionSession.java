package sqlancer.general.interaction;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

import org.json.JSONArray;
import org.json.JSONObject;

import sqlancer.IgnoreMeException;
import sqlancer.general.GeneralOptions;
import sqlancer.general.GeneralProvider.GeneralGlobalState;

/**
 * Process-wide interaction session: deterministic case cursor, DDL/DML execution, witness probes and JSONL
 * recording. The rule pool is loaded once and is read-only for the whole run; nothing here inspects test
 * outcomes to pick rules (research plan §5 module 3, §8 pollution control).
 */
public final class InteractionSession {

    private static InteractionSession instance;

    private final List<InteractionRule> rules;
    private final String arm;
    private final long seed;
    private final String runId;
    private final InteractionRecorder recorder;
    private final int maxCases;
    private final String replayRuleId;
    private final int replayCaseIndex;
    private final InteractionRule replayRule;

    private int caseSeq = 0;
    private int consecutiveHardFailures = 0;
    private long ddlNanos;
    private long probeNanos;

    private InteractionSession(GeneralOptions options, long seed) throws IOException {
        this.rules = InteractionRule.loadDir(Paths.get(options.interactionRules));
        this.arm = options.interactionArm.toUpperCase();
        if (!arm.equals("B") && !arm.equals("C") && !arm.equals("D")) {
            throw new IOException("--interaction-arm must be B, C or D");
        }
        this.seed = seed;
        this.runId = options.interactionRunId.isBlank()
                ? "arm" + arm + "-seed" + seed
                : options.interactionRunId;
        this.recorder = new InteractionRecorder(runId, Paths.get(options.interactionOut));
        this.maxCases = options.interactionMaxCases;
        if (options.interactionReplayFile != null && !options.interactionReplayFile.isBlank()) {
            JSONObject o = new JSONObject(Files.readString(Path.of(options.interactionReplayFile),
                    StandardCharsets.UTF_8));
            this.replayRuleId = o.getString("rule_id");
            this.replayCaseIndex = o.getInt("case_index");
            this.replayRule = rules.stream().filter(r -> r.ruleId.equals(replayRuleId)).findFirst()
                    .orElseThrow(() -> new IOException("replay rule not found: " + replayRuleId));
        } else {
            this.replayRuleId = null;
            this.replayCaseIndex = -1;
            this.replayRule = null;
        }
    }

    public static synchronized InteractionSession get(GeneralGlobalState state) {
        GeneralOptions options = state.getDbmsSpecificOptions();
        if (options.interactionRules == null) {
            throw new IllegalStateException("--interaction-rules is not set");
        }
        if (instance == null) {
            try {
                instance = new InteractionSession(options, state.getOptions().getRandomSeed());
                System.out.println("[interaction] session " + instance.runId + ": " + instance.rules.size()
                        + " rules, arm " + instance.arm + ", seed " + instance.seed);
            } catch (IOException e) {
                throw new IllegalStateException("failed to init interaction session: " + e.getMessage(), e);
            }
        }
        return instance;
    }

    public synchronized InteractionCase nextCase(GeneralGlobalState state) throws SQLException {
        if (maxCases > 0 && caseSeq >= maxCases) {
            throw new IgnoreMeException();
        }
        boolean replay = replayRule != null;
        InteractionRule rule = replay ? replayRule : rules.get(caseSeq % rules.size());
        int caseIndex = replay ? replayCaseIndex : caseSeq;
        InteractionCase c = InteractionCaseFactory.instantiate(rule, arm, seed, caseIndex, caseSeq);
        // the cursor always advances: a failed DDL attempt is counted and never retried
        // with identical content (which would loop deterministically)
        caseSeq++;
        long t0 = System.nanoTime();
        try {
            executeStatements(state, c.ddl);
            executeStatements(state, c.dml);
            if (state.getDbmsSpecificOptions().getDatabaseEngineFactory().toString().equals("CRATE")) {
                // CrateDB eventual consistency: same refresh discipline as the framework's
                // refreshTables (4b) before the case's probes and oracle queries
                try (java.sql.Statement s = state.getConnection().createStatement()) {
                    s.execute("REFRESH TABLE " + c.rightTable.getName() + ", " + c.leftTable.getName());
                    state.getLogger().writeCurrent("REFRESH TABLE " + c.rightTable.getName() + ", "
                            + c.leftTable.getName() + ";");
                }
            }
        } catch (SQLException e) {
            ddlNanos = System.nanoTime() - t0;
            recordFailure(c, "ddl_error", e);
            throw handleCaseFailure(e, "DDL");
        }
        ddlNanos = System.nanoTime() - t0;
        state.setSchema(new ArrayList<>(List.of(c.leftTable, c.rightTable)));
        return c;
    }

    private IgnoreMeException handleCaseFailure(SQLException e, String phase) {
        if (isConnectionFailure(e)) {
            if (++consecutiveHardFailures >= 5) {
                SQLException hard = new SQLException("interaction: repeated connection failures during " + phase
                        + "; aborting run. Last error: " + e.getMessage(), e);
                // wrap in AssertionError so the run thread stops instead of skipping forever
                throw new RuntimeException(hard);
            }
        } else {
            consecutiveHardFailures = 0;
        }
        return new IgnoreMeException();
    }

    public synchronized void runProbes(InteractionCase c, GeneralGlobalState state) throws SQLException {
        long t0 = System.nanoTime();
        try {
            c.unmatchedCount = count(state, c.unmatchedProbeSql());
            List<String> truth = c.truthProbeSqls();
            c.trueCount = count(state, truth.get(0));
            c.falseCount = count(state, truth.get(1));
            c.unknownCount = count(state, truth.get(2));
            c.witnessEvaluated = true;
            LinkedHashSet<String> observed = new LinkedHashSet<>();
            if (c.trueCount > 0) {
                observed.add("TRUE");
            }
            if (c.falseCount > 0) {
                observed.add("FALSE");
            }
            if (c.unknownCount > 0) {
                observed.add("UNKNOWN");
            }
            c.witnessPass = c.unmatchedCount >= 1 && observed.containsAll(c.expectedTruthValues);
        } catch (SQLException e) {
            probeNanos = System.nanoTime() - t0;
            recordFailure(c, "probe_error", e);
            throw handleCaseFailure(e, "probe");
        }
        probeNanos = System.nanoTime() - t0;
    }

    public synchronized void recordOutcome(InteractionCase c, String oracleOutcome, Throwable t, long t0) {
        if (c.failureRecorded) {
            return; // the terminal failure record for this case already counted it in the denominator
        }
        JSONObject o = baseRecord(c);
        JSONObject w = new JSONObject();
        w.put("evaluated", c.witnessEvaluated);
        if (c.witnessEvaluated) {
            w.put("unmatched_count", c.unmatchedCount);
            w.put("true_count", c.trueCount);
            w.put("false_count", c.falseCount);
            w.put("unknown_count", c.unknownCount);
            w.put("expected", new JSONArray(c.expectedTruthValues));
            w.put("observed", new JSONArray(new ArrayList<>(observedOf(c))));
            w.put("pass", c.witnessPass);
        }
        o.put("witness", w);
        o.put("oracle", oracleOutcome);
        if (t != null) {
            o.put("error_class", t.getClass().getName());
            o.put("error_msg", String.valueOf(t.getMessage()));
        }
        o.put("durations_ms", timings(t0, oracleOutcome));
        o.put("ddl", new JSONArray(c.ddl));
        o.put("dml", new JSONArray(c.dml));
        JSONObject q = new JSONObject();
        q.put("original", c.originalQuery);
        q.put("p_true", c.trueQuery);
        q.put("p_false", c.falseQuery);
        q.put("p_null", c.nullQuery);
        q.put("four_query_consistent", c.fourQueryConsistent);
        o.put("queries", q);
        if (oracleOutcome.equals("violation")) {
            o.put("violation_sql_file",
                    recorder.dumpViolationSql(c, t == null ? "unknown" : String.valueOf(t.getMessage())));
        }
        recorder.record(o);
    }

    private List<String> observedOf(InteractionCase c) {
        List<String> observed = new ArrayList<>();
        if (c.trueCount != null && c.trueCount > 0) {
            observed.add("TRUE");
        }
        if (c.falseCount != null && c.falseCount > 0) {
            observed.add("FALSE");
        }
        if (c.unknownCount != null && c.unknownCount > 0) {
            observed.add("UNKNOWN");
        }
        return observed;
    }

    void recordFailure(InteractionCase c, String stateName, Throwable t) {
        c.failureRecorded = true;
        JSONObject o = baseRecord(c);
        o.put("oracle", stateName);
        o.put("error_class", t.getClass().getName());
        o.put("error_msg", String.valueOf(t.getMessage()));
        o.put("durations_ms", timings(-1, stateName));
        o.put("ddl", new JSONArray(c.ddl));
        o.put("dml", new JSONArray(c.dml));
        recorder.record(o);
    }

    private JSONObject baseRecord(InteractionCase c) {
        JSONObject o = new JSONObject();
        o.put("ts", InteractionRecorder.now());
        o.put("run_id", runId);
        o.put("arm", arm);
        o.put("seed", seed);
        o.put("case_index", c.caseIndex);
        o.put("case_id", c.caseId);
        o.put("rule_id", c.ruleId);
        o.put("c_inapplicable", c.cInapplicable);
        return o;
    }

    private JSONObject timings(long t0, String outcome) {
        JSONObject t = new JSONObject();
        t.put("ddl_ms", ddlNanos / 1_000_000);
        t.put("probe_ms", probeNanos / 1_000_000);
        t.put("oracle_ms", t0 < 0 ? JSONObject.NULL : (System.nanoTime() - t0) / 1_000_000);
        return t;
    }

    public String runId() {
        return runId;
    }

    public int caseSeq() {
        return caseSeq;
    }

    private static void executeStatements(GeneralGlobalState state, List<String> statements) throws SQLException {
        for (String sql : statements) {
            try (Statement s = state.getConnection().createStatement()) {
                s.execute(sql);
                state.getLogger().writeCurrent(sql + ";");
            }
        }
    }

    private static long count(GeneralGlobalState state, String sql) throws SQLException {
        try (Statement s = state.getConnection().createStatement(); ResultSet rs = s.executeQuery(sql)) {
            state.getLogger().writeCurrent(sql + ";");
            if (rs.next()) {
                return rs.getLong(1);
            }
            throw new SQLException("no row from probe: " + sql);
        }
    }

    static boolean isConnectionFailure(SQLException e) {
        String m = String.valueOf(e.getMessage()).toLowerCase();
        return m.contains("connection") || m.contains("i/o error") || m.contains("socket") || m.contains("eof")
                || m.contains("refused") || m.contains("closed");
    }
}
