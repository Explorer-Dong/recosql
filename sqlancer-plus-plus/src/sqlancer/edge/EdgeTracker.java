package sqlancer.edge;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import org.json.JSONObject;

import sqlancer.Randomly;
import sqlancer.MainOptions;
import sqlancer.obs.ObsInstrumentation;
import sqlancer.obs.OfsTracker;

/**
 * edge1 (stage 5): semantic-edge value sampling and per-class auditing.
 *
 * Two modes, both gated on flags so that an unconfigured process takes the original code path
 * without consuming any randomness (bit-identical to the pre-edge1 build):
 *
 * - sampling (--edge1-config, lines "class=weight"): at the constant factories the requested
 *   primitive is drawn from an active edge class with the configured gate probability.
 * - audit (--edge1-audit, or implied by sampling): classifies every generated constant against
 *   the F0 catalog and flushes per-round per-class hit counts to obs-edges.jsonl. The frozen
 *   baseline report (F1 premise) uses audit-only mode; sampling runs audit too so that F1's
 *   "edge1 >= 30%" is measured, not assumed.
 *
 * Dialect-typed (VARTYPE) constants come from the learner fragment pool and are NOT handled
 * here; their channel is the fragment pool itself (D1 receipt, point A5).
 */
public final class EdgeTracker {

    private static volatile boolean samplingConfigured;
    private static volatile boolean auditEnabled;
    private static final Map<String, Double> activeClasses = new LinkedHashMap<>();
    private static int gatePercent = 30; // default per-class gate; directive gate=<pct>

    // F0 catalog (dialect-agnostic). String edge classes enter the catalog unconditionally;
    // which of them may be *claimed* in F1 is decided by the measured baseline report
    // (e.g. empty strings and unicode already occur at high rates under SOPHISTICATED).
    private static final List<EdgeClass> CATALOG = List.of(
            EdgeClass.ofInt("int_boundary", () -> Randomly.fromOptions(-1L, 0L, 1L, (long) Integer.MAX_VALUE,
                    (long) Integer.MIN_VALUE, Long.MAX_VALUE, Long.MIN_VALUE), v -> v == -1 || v == 0 || v == 1
                    || v == Integer.MAX_VALUE || v == Integer.MIN_VALUE || v == Long.MAX_VALUE || v == Long.MIN_VALUE,
                    List.of("-1", "0", "1", String.valueOf(Integer.MAX_VALUE), String.valueOf(Integer.MIN_VALUE),
                            String.valueOf(Long.MAX_VALUE), String.valueOf(Long.MIN_VALUE))),
            EdgeClass.ofString("string_overlong", EdgeTracker::overlongString, s -> s.length() > 100),
            EdgeClass.ofString("string_quote", () -> quoteString(), s -> s.indexOf('\'') >= 0 || s.indexOf('"') >= 0,
                    List.of("'", "''", "''''", "\"")),
            EdgeClass.ofString("string_special_pool",
                    () -> Randomly.fromOptions("0.0", "-0.0", "1e500", "-1e500", "TRUE", "FALSE", "Infinity",
                            "-Infinity", "NaN"),
                    s -> List.of("0.0", "-0.0", "1e500", "-1e500", "TRUE", "FALSE", "Infinity", "-Infinity",
                            "NaN").contains(s),
                    List.of("0.0", "-0.0", "1e500", "-1e500", "TRUE", "FALSE", "Infinity", "-Infinity", "NaN")));

    // per-round counters (single fuzzing thread per segment, mirroring OfsTracker)
    private static final Map<String, long[]> roundHits = new TreeMap<>();
    private static long roundIntTotal;
    private static long roundStringTotal;
    private static long roundBooleanTotal;

    // D3: per-class accounting across evaluation windows + pre-registered eviction.
    // Window = 5 rounds. Rule (frozen in stage5_proposal.md section 4.4): a class with zero
    // new candidates AND zero new coverage in 3 consecutive windows gets its sampling weight
    // zeroed; the eviction event is appended to obs-edges.jsonl. "New coverage" proxy: the
    // class hit at least one round it had never hit before in this run (round-level proxy; per-table attribution deferred).
    private static final int WINDOW_ROUNDS = 5;
    private static final int EVICT_WINDOWS = 3;
    private static final long O_MIN_PER_WINDOW = 20; // primitive constants generated in window
    private static final Map<String, long[]> windowHits = new TreeMap<>();
    private static final Map<String, Set<String>> coveredTargets = new TreeMap<>();
    private static final Map<String, Integer> barrenWindows = new TreeMap<>();
    private static final Map<String, Long> windowPrimitiveTotals = new TreeMap<>();
    private static volatile boolean edgeGraduated;
    private static final Set<String> evicted = new TreeSet<>();
    private static int roundsInWindow;
    private static int expectedRounds;
    private static int currentRound;

    private EdgeTracker() {
    }

    public static synchronized void configure(MainOptions options) {
        samplingConfigured = false;
        auditEnabled = false;
        activeClasses.clear();
        roundHits.clear();
        roundIntTotal = roundStringTotal = roundBooleanTotal = 0;
        windowHits.clear();
        coveredTargets.clear();
        barrenWindows.clear();
        evicted.clear();
        roundsInWindow = 0;
        windowPrimitiveTotals.clear();
        dynamic.clear();
        edgeGraduated = false;
        currentRound = 0;
        String path = options.getEdge1Config();
        boolean auditFlag = options.edge1Audit();
        if ((path == null || path.isBlank()) && !auditFlag) {
            return;
        }
        if (!options.enableObsInstrumentation()) {
            System.err.println("[edge1] requires --enable-obs-instrumentation; disabled");
            return;
        }
        auditEnabled = auditFlag || (path != null && !path.isBlank());
        try {
            expectedRounds = options.getMaxGeneratedDatabases();
        } catch (Exception e) {
            expectedRounds = 0;
        }
        try {
            if (path != null && !path.isBlank()) {
                for (String raw : Files.readAllLines(Paths.get(path), StandardCharsets.UTF_8)) {
                    String line = raw.trim();
                    if (line.isEmpty() || line.startsWith("#")) {
                        continue;
                    }
                    int eq = line.indexOf('=');
                    if (eq <= 0) {
                        continue;
                    }
                    String k = line.substring(0, eq).trim();
                    double v = Double.parseDouble(line.substring(eq + 1).trim());
                    if (k.equals("gate")) {
                        gatePercent = (int) v;
                    } else if (v > 0) {
                        activeClasses.put(k, v);
                    }
                }
                if (!activeClasses.isEmpty()) {
                    samplingConfigured = true;
                }
            }
        } catch (Exception e) {
            System.err.println("[edge1] failed to parse " + path + ": " + e.getMessage() + "; sampling disabled");
            samplingConfigured = false;
        }
        System.out.println("[edge1] audit=" + auditEnabled + " sampling=" + samplingConfigured + " classes="
                + activeClasses.keySet() + " gate=" + gatePercent + "%");
    }

    public static boolean anyActive() {
        return samplingConfigured || auditEnabled;
    }

    /** D4: edge1 graduation (learning phase bounded; utilization runs $0 afterwards). */
    public static boolean edgeGraduated() {
        return edgeGraduated;
    }

    public static synchronized void graduateEdge(String reason) {
        if (edgeGraduated) {
            return;
        }
        edgeGraduated = true;
        Map<String, Object> ev = new LinkedHashMap<>();
        ev.put("event", "edge-graduation");
        ev.put("run_id", ObsInstrumentation.currentRunId());
        ev.put("reason", reason);
        ev.put("dynamic_classes", dynamic.size());
        ObsInstrumentation.append("obs-edges.jsonl", new JSONObject(ev).toString());
        // bound the fragment learner too, so the utilization phase is LLM-free
        OfsTracker.suppressLearningForEdge1();
    }

    /** Sampling hook for typed/untyped INT constants; null = take the original path. */
    public static Long trySampleInt() {
        if (!samplingConfigured) {
            return null;
        }
        EdgeClass cls = pick("INT");
        if (cls == null) {
            return null;
        }
        long v = cls.longSupplier.getAsLong();
        auditInt(v);
        return v;
    }

    /** Sampling hook for STRING constants; null = take the original path. */
    public static String trySampleString() {
        if (!samplingConfigured) {
            return null;
        }
        EdgeClass cls = pick("STRING");
        if (cls == null) {
            return null;
        }
        String s = cls.stringSupplier.get();
        auditString(s);
        return s;
    }

    /** CAST inner-type bias: with the gate probability force the coercion pair STRING->numeric. */
    public static boolean castInnerStringBias() {
        return samplingConfigured && activeClasses.containsKey("cast_inner_string")
                && Randomly.getBooleanWithPercent(gatePercent);
    }

    public static void auditInt(long v) {
        auditInt(v, "untyped");
    }

    public static void auditInt(long v, String typeCtx) {
        if (!anyActive()) {
            return;
        }
        roundIntTotal++;
        windowPrimitiveTotals.merge("INT", 1L, Long::sum);
        for (EdgeClass cls : allClasses()) {
            if (cls.primitive.equals("INT") && cls.longPredicate.test(v)) {
                hit(cls.id, Long.toString(v) + "x" + typeCtx);
            }
        }
    }

    public static void auditString(String str) {
        auditString(str, "untyped");
    }

    public static void auditString(String str, String typeCtx) {
        if (!anyActive()) {
            return;
        }
        roundStringTotal++;
        windowPrimitiveTotals.merge("STRING", 1L, Long::sum);
        for (EdgeClass cls : allClasses()) {
            if (cls.primitive.equals("STRING") && cls.stringPredicate.test(str)) {
                hit(cls.id, str + "x" + typeCtx);
            }
        }
    }

    public static void auditBoolean(boolean v) {
        if (!anyActive()) {
            return;
        }
        roundBooleanTotal++;
        // BOOLEAN has only two values: no constant-level edge class; NULL-side three-valued
        // logic edges are covered by the existing NULL branch at the factory entry.
    }

    /** Per-round flush: per-class hits + per-primitive totals -> obs-edges.jsonl. */
    public static synchronized void endRound(MainOptions options, long seed, int roundId) {
        if (!anyActive()) {
            return;
        }
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("event", "edge-round");
        event.put("run_id", ObsInstrumentation.currentRunId());
        event.put("segment_id", ObsInstrumentation.currentSegmentId());
        event.put("round", roundId);
        event.put("mode", samplingConfigured ? "sample" : "audit");
        Map<String, Object> hits = new TreeMap<>();
        Map<String, Object> windowCoverage = new TreeMap<>();
        for (Map.Entry<String, long[]> e : windowHits.entrySet()) {
            hits.put(e.getKey(), roundHits.getOrDefault(e.getKey(), new long[1])[0]);
            windowCoverage.put(e.getKey(), e.getValue()[1]);
        }
        event.put("hits", hits);
        event.put("window_new_coverage", windowCoverage);
        event.put("graduated", edgeGraduated);
        currentRound = roundId;
        Map<String, Object> totals = new TreeMap<>();
        totals.put("INT", roundIntTotal);
        totals.put("STRING", roundStringTotal);
        totals.put("BOOLEAN", roundBooleanTotal);
        event.put("totals", totals);
        event.put("evicted", new ArrayList<>(evicted));
        ObsInstrumentation.append("obs-edges.jsonl", new JSONObject(event).toString());
        advanceWindow(totals);
        roundHits.clear();
        roundIntTotal = roundStringTotal = roundBooleanTotal = 0;
    }

    /** Rounds still expected in this run; drives the late-acceptance cutoff. */
    public static int roundsRemaining() {
        return Math.max(0, expectedRounds - currentRound);
    }

    private static void advanceWindow(Map<String, Object> lastRoundTotals) {
        roundsInWindow++;
        Object i = lastRoundTotals == null ? null : lastRoundTotals.get("INT");
        Object st = lastRoundTotals == null ? null : lastRoundTotals.get("STRING");
        if (i instanceof Number) {
            windowPrimitiveTotals.merge("INT", ((Number) i).longValue(), Long::sum);
        }
        if (st instanceof Number) {
            windowPrimitiveTotals.merge("STRING", ((Number) st).longValue(), Long::sum);
        }
        if (roundsInWindow < WINDOW_ROUNDS) {
            return;
        }
        roundsInWindow = 0;
        for (Map.Entry<String, long[]> e : windowHits.entrySet()) {
            String id = e.getKey();
            if (evicted.contains(id) || !activeClasses.containsKey(id) || !isDynamic(id)) {
                continue; // F0 seed classes are the baseline capability, never evicted
            }
            long wHits = e.getValue()[0];
            long wTargets = e.getValue()[1];
            long opportunity = windowPrimitiveTotals.getOrDefault(primitiveOf(id), 0L);
            if (wHits > 0 && wTargets == 0 && opportunity >= O_MIN_PER_WINDOW) {
                int barren = barrenWindows.merge(id, 1, Integer::sum);
                if (barren >= EVICT_WINDOWS) {
                    activeClasses.put(id, 0.0);
                    evicted.add(id);
                    Map<String, Object> ev = new LinkedHashMap<>();
                    ev.put("event", "edge-eviction");
                    ev.put("run_id", ObsInstrumentation.currentRunId());
                    ev.put("class", id);
                    ev.put("barren_windows", barren);
                    ObsInstrumentation.append("obs-edges.jsonl", new JSONObject(ev).toString());
                }
            } else {
                barrenWindows.put(id, 0);
            }
        }
        windowHits.clear();
        windowPrimitiveTotals.clear();
    }

    private static String primitiveOf(String id) {
        for (EdgeClass c : allClasses()) {
            if (c.id.equals(id)) {
                return c.primitive;
            }
        }
        return "STRING";
    }

    private static EdgeClass pick(String primitive) {
        List<EdgeClass> candidates = new ArrayList<>();
        double weightSum = 0;
        for (EdgeClass cls : allClasses()) {
            Double w = activeClasses.get(cls.id);
            if (cls.primitive.equals(primitive) && w != null) {
                candidates.add(cls);
                weightSum += w;
            }
        }
        if (candidates.isEmpty() || weightSum <= 0) {
            return null;
        }
        // gate: overall sampling probability, then class choice proportional to weight
        double maxWeight = 1.0; // weights are relative; gate=<pct> directive scales frequency
        if (!Randomly.getBooleanWithPercent(
                (int) Math.max(1, Math.min(100, gatePercent * (weightSum / (candidates.size() * maxWeight)))))) {
            return null;
        }
        double r = Randomly.getNotCachedInteger(0, 1_000_000) / 1_000_000.0 * weightSum;
        double acc = 0;
        for (EdgeClass cls : candidates) {
            acc += activeClasses.get(cls.id);
            if (r <= acc) {
                return cls;
            }
        }
        return candidates.get(candidates.size() - 1);
    }

    /** D3-4: dynamic classes proposed by the LLM channel; sandboxed by the eviction rule. */
    private static final List<EdgeClass> dynamic = new ArrayList<>();
    private static double proposalWeight = 0.5;

    private static final double JACCARD_MAX = 0.8; // Kimi ruling 5-③ admission gate
    private static final int ACCEPT_PER_CALL_MAX = 8;
    private static final int DYNAMIC_PER_RUN_MAX = 40;
    private static int acceptedThisCall;
    private static String lastAcceptCallKey = "";

    public static synchronized boolean admissionGate(String id, String primitive, List<String> values,
            String callKey) {
        if (!callKey.equals(lastAcceptCallKey)) {
            lastAcceptCallKey = callKey;
            acceptedThisCall = 0;
        }
        if (acceptedThisCall >= ACCEPT_PER_CALL_MAX || dynamic.size() >= DYNAMIC_PER_RUN_MAX) {
            return false; // caps: per call <=8, per run <=40
        }
        if (expectedRounds > 0 && roundsRemaining() < 15) {
            return false; // late cutoff: too few rounds left to sample fairly
        }
        Set<String> nv = new TreeSet<>();
        for (String v : values) {
            nv.add(v.trim().toLowerCase());
        }
        for (EdgeClass c : allClasses()) {
            Set<String> ov = valueSetOf(c);
            if (ov.isEmpty()) {
                continue;
            }
            Set<String> inter = new TreeSet<>(nv);
            inter.retainAll(ov);
            Set<String> union = new TreeSet<>(nv);
            union.addAll(ov);
            if (!union.isEmpty() && (double) inter.size() / union.size() >= JACCARD_MAX) {
                return false; // not semantically novel
            }
        }
        return true;
    }

    private static Set<String> valueSetOf(EdgeClass c) {
        Set<String> out = new TreeSet<>();
        // F0 classes: reconstruct from their suppliers/predicates is not possible generically;
        // seed classes are few and stable - approximate with their known canonical sets
        switch (c.id) {
        case "int_boundary":
            for (long v : new long[] { -1, 0, 1, Integer.MAX_VALUE, Integer.MIN_VALUE, Long.MAX_VALUE,
                    Long.MIN_VALUE }) {
                out.add(Long.toString(v));
            }
            break;
        case "string_special_pool":
            out.addAll(List.of("0.0", "-0.0", "1e500", "-1e500", "true", "false", "infinity", "-infinity", "nan"));
            break;
        default:
            break; // overlong/quote have unbounded sets: Jaccard against them is structurally low
        }
        return out;
    }

    public static synchronized boolean registerDynamicClass(String id, String primitive, List<String> values) {
        if (values.isEmpty() || values.stream().anyMatch(v -> v == null || v.isBlank())) {
            return false;
        }
        boolean duplicate = false;
        for (EdgeClass c : allClasses()) {
            if (c.id.equals(id)) {
                duplicate = true;
                break;
            }
        }
        if (duplicate) {
            return false;
        }
        if (id.matches("^([a-z]+_)?\\d+$")) {
            return false; // sem05/106-style non-descriptive ids
        }
        if (dynamic.size() >= 40) {
            Map<String, Object> cap = new LinkedHashMap<>();
            cap.put("event", "edge-proposal-cap");
            cap.put("run_id", ObsInstrumentation.currentRunId());
            cap.put("reason", "run-cap-40");
            ObsInstrumentation.append("obs-edges.jsonl", new JSONObject(cap).toString());
            return false;
        }
        for (EdgeClass c : allClasses()) { // Jaccard admission: reject near-duplicate value sets
            if (c.primitive.equals(primitive)) {
                double jac = jaccard(values, c.representativeValues());
                if (jac >= 0.8) {
                    return false;
                }
            }
        }
        if (primitive.equals("INT")) {
            List<Long> longs = new ArrayList<>();
            try {
                for (String v : values) {
                    longs.add(Long.parseLong(v.trim()));
                }
            } catch (NumberFormatException e) {
                return false;
            }
            List<String> repr = new ArrayList<>();
            for (Long lv : longs) {
                repr.add(Long.toString(lv));
            }
            dynamic.add(EdgeClass.ofInt(id, () -> longs.get((int) Randomly.getNotCachedInteger(0, longs.size())),
                    v -> longs.contains(v), repr));
        } else {
            List<String> pool = new ArrayList<>(values);
            dynamic.add(EdgeClass.ofString(id, () -> pool.get((int) Randomly.getNotCachedInteger(0, pool.size())),
                    pool::contains, pool));
        }
        activeClasses.put(id, proposalWeight);
        acceptedThisCall++;
        // F0 weight floor (Kimi ruling 5-③): once dynamic classes exist, seed classes keep a
        // dominant share so preregistered per-class lines are not diluted below measurability
        for (EdgeClass c : CATALOG) {
            Double w = activeClasses.get(c.id);
            if (w != null && w < 3.0) {
                activeClasses.put(c.id, 3.0);
            }
        }
        return true;
    }

    private static double jaccard(List<String> a, List<String> b) {
        if (a.isEmpty() || b.isEmpty()) {
            return 0.0;
        }
        Set<String> sa = new TreeSet<>(a);
        Set<String> sb = new TreeSet<>(b);
        long inter = sa.stream().filter(sb::contains).count();
        long union = sa.size() + sb.size() - inter;
        return union == 0 ? 0.0 : (double) inter / union;
    }


    private static boolean isDynamic(String id) {
        for (EdgeClass c : dynamic) {
            if (c.id.equals(id)) {
                return true;
            }
        }
        return false;
    }

    public static List<String> catalogIds() {
        List<String> ids = new ArrayList<>();
        for (EdgeClass c : allClasses()) {
            ids.add(c.id);
        }
        return ids;
    }

    private static List<EdgeClass> allClasses() {
        List<EdgeClass> all = new ArrayList<>(CATALOG);
        all.addAll(dynamic);
        return all;
    }

    /** Ring buffer of recent validation/oracle error messages feeding the proposal prompt. */
    private static final ArrayDeque<String> recentErrors = new ArrayDeque<>();
    private static final int ERROR_BUFFER = 20;

    public static void noteError(String message) {
        if (message == null) {
            return;
        }
        synchronized (recentErrors) {
            String firstLine = message.lines().findFirst().orElse("");
            recentErrors.addLast(firstLine.substring(0, Math.min(160, firstLine.length())));
            while (recentErrors.size() > ERROR_BUFFER) {
                recentErrors.pollFirst();
            }
        }
    }

    public static List<String> recentErrors() {
        synchronized (recentErrors) {
            return new ArrayList<>(recentErrors);
        }
    }

    private static void hit(String id, String coverageTarget) {
        roundHits.computeIfAbsent(id, k -> new long[1])[0]++;
        windowHits.computeIfAbsent(id, k -> new long[2])[0]++;
        if (coveredTargets.computeIfAbsent(id, k -> new TreeSet<>()).add(coverageTarget)) {
            windowHits.get(id)[1]++; // new (value x type) coverage within this window
        }
    }


    private static String overlongString() {
        int len = 120 + (int) Randomly.getNotCachedInteger(0, 800);
        StringBuilder sb = new StringBuilder(len);
        for (int i = 0; i < len; i++) {
            sb.append((char) ('a' + (int) Randomly.getNotCachedInteger(0, 26)));
        }
        return sb.toString();
    }

    private static String quoteString() {
        int len = 1 + (int) Randomly.getNotCachedInteger(0, 8);
        StringBuilder sb = new StringBuilder(len + 2);
        sb.append('\'');
        for (int i = 0; i < len; i++) {
            sb.append(Randomly.getBoolean() ? '\'' : '"');
        }
        sb.append('\'');
        return sb.toString();
    }

    private static final class EdgeClass {
        final String id;
        final String primitive;
        final LongSupplier longSupplier; // INT
        final Supplier<String> stringSupplier; // STRING
        final java.util.function.LongPredicate longPredicate; // INT audit
        final java.util.function.Predicate<String> stringPredicate; // STRING audit

        private EdgeClass(String id, String primitive, LongSupplier longSupplier, Supplier<String> stringSupplier,
                java.util.function.LongPredicate longPredicate, java.util.function.Predicate<String> stringPredicate,
                List<String> representative) {
            this.id = id;
            this.primitive = primitive;
            this.longSupplier = longSupplier;
            this.stringSupplier = stringSupplier;
            this.longPredicate = longPredicate;
            this.stringPredicate = stringPredicate;
            this.representative = representative;
        }

        private final List<String> representative;

        static EdgeClass ofInt(String id, LongSupplier supplier, java.util.function.LongPredicate predicate,
                List<String> representative) {
            return new EdgeClass(id, "INT", supplier, null, predicate, null, representative);
        }

        static EdgeClass ofString(String id, Supplier<String> supplier,
                java.util.function.Predicate<String> predicate) {
            return new EdgeClass(id, "STRING", null, supplier, null, predicate, null);
        }

        static EdgeClass ofString(String id, Supplier<String> supplier,
                java.util.function.Predicate<String> predicate, List<String> representative) {
            return new EdgeClass(id, "STRING", null, supplier, null, predicate, representative);
        }

        List<String> representativeValues() {
            if (representative != null) {
                return representative;
            }
            return List.of();
        }
    }
}
