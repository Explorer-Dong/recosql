package sqlancer.obs;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import sqlancer.MainOptions;

/**
 * ofs1 shape steering (stage 4). Declares target oracle-shape classes, biases the structural
 * generation gates toward them, measures the realized per-round target share from obs shapes,
 * and fires a pre-registered graduation event (share >= mult x baseline, or plateau) that
 * suppresses further LLM learning for the rest of the process. All thresholds are fixed by
 * the stage-4 proposal v2 (C2 pre-registration); do not tune them post hoc.
 *
 * Requires --enable-obs-instrumentation (shape measurement is the feedback signal). No-op
 * unless --ofs-targets points at a target file with lines {@code class=weight} plus optional
 * {@code mult=}, {@code plateau=}, {@code warmup=} directives; {@code --ofs-exclusions}
 * optionally points at the known-family exclusion table injected verbatim into LLM prompts.
 */
public final class OfsTracker {

    private static volatile boolean configured;
    private static volatile boolean learningSuppressed;
    private static Map<String, Double> targets = new LinkedHashMap<>();
    private static String exclusionsText = "";
    private static double graduationMult = 3.0;
    private static int plateauRounds = 5;
    private static int warmupRounds = 3;

    // per-run share tracking (single fuzzing thread per segment: threads=1 in the protocol)
    private static long roundTargetHits;
    private static long roundTotalShapes;
    private static Double baselineShare;
    private static final List<Double> shareHistory = new ArrayList<>();
    private static String gradReason = "";
    private static int plateauStreak;

    private OfsTracker() {
    }

    public static synchronized void configure(MainOptions options) {
        String path = options.getOfsTargets();
        configured = false;
        learningSuppressed = false;
        targets = new LinkedHashMap<>();
        if (path == null || path.isBlank()) {
            return;
        }
        if (!options.enableObsInstrumentation()) {
            System.err.println("[ofs] --ofs-targets requires --enable-obs-instrumentation; steering disabled");
            return;
        }
        try {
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
                switch (k) {
                case "mult":
                    graduationMult = v;
                    break;
                case "plateau":
                    plateauRounds = (int) v;
                    break;
                case "warmup":
                    warmupRounds = (int) v;
                    break;
                default:
                    targets.put(k, v);
                }
            }
            String ex = options.getOfsExclusions();
            if (ex != null && !ex.isBlank()) {
                exclusionsText = new String(Files.readAllBytes(Paths.get(ex)), StandardCharsets.UTF_8);
            }
            if (!targets.isEmpty()) {
                configured = true;
                System.out.println("[ofs] steering enabled: targets=" + targets + " mult=" + graduationMult
                        + " plateau=" + plateauRounds + " warmup=" + warmupRounds
                        + (exclusionsText.isEmpty() ? "" : " exclusions=loaded"));
            }
        } catch (Exception e) {
            System.err.println("[ofs] failed to parse " + path + ": " + e.getMessage() + "; steering disabled");
        }
    }

    public static boolean configured() {
        return configured;
    }

    /** True once graduation fired: the LLM branch in updateHandler must stop paying for calls. */
    public static boolean learningSuppressed() {
        return learningSuppressed;
    }

    /** edge1 graduation bounds this learner too (utilization phase is LLM-free). */
    public static synchronized void suppressLearningForEdge1() {
        learningSuppressed = true;
    }

    public static Map<String, Double> targets() {
        return targets;
    }

    /** Prompt section for the learner: target classes plus the verbatim exclusion table (C3). */
    public static String promptSection() {
        if (!configured) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        sb.append("Targeted shape classes (bias your templates toward producing these):\n");
        for (Map.Entry<String, Double> e : targets.entrySet()) {
            sb.append(String.format("- %s (weight %.2f)%n", e.getKey(), e.getValue()));
        }
        if (!exclusionsText.isEmpty()) {
            sb.append("\nForbidden shape signatures (known-bug families; NEVER produce or target these):\n");
            sb.append(exclusionsText);
        }
        return sb.toString();
    }

    /**
     * Structural gate bias for the query synthesizer. Gate names map to the measured shape
     * classes that should boost them: "order_by" <- order_by; "where" <- pk_predicate /
     * deep_predicate; anything else maps to itself. A declared target raises the gate's base
     * percent by the target weight (capped at 90); untargeted gates keep the base.
     */
    public static int gatePercent(String gate, int basePercent) {
        if (!configured) {
            return basePercent;
        }
        double mult = 1.0;
        switch (gate) {
        case "order_by":
            mult = weightOf("order_by");
            break;
        case "where":
            mult = Math.max(weightOf("pk_predicate"), weightOf("deep_predicate"));
            break;
        default:
            mult = weightOf(gate);
        }
        return (int) Math.min(90, basePercent * Math.max(1.0, mult));
    }

    private static double weightOf(String cls) {
        Double w = targets.get(cls);
        return w == null ? 1.0 : Math.max(1.0, w);
    }

    /** pk_predicate steering switch for the typed expression generator (A3 sanity signal). */
    public static boolean pkBiasActive() {
        return configured && targets.containsKey("pk_predicate");
    }

    /** Classify a shape vector against the declared target classes (a shape can hit several). */
    static List<String> classify(Map<String, Object> shape) {
        List<String> hits = new ArrayList<>();
        if (num(shape.get("order_by")) > 0) {
            hits.add("order_by");
        }
        if (num(shape.get("subqueries")) > 0) {
            hits.add("subquery");
        }
        if (num(shape.get("joins")) > 0) {
            hits.add("join");
        }
        if (num(shape.get("predicate_primary_key_columns")) > 0) {
            hits.add("pk_predicate");
        }
        if (num(shape.get("predicate_depth")) >= 3) {
            hits.add("deep_predicate");
        }
        if (num(shape.get("distinct")) > 0) {
            hits.add("distinct");
        }
        return hits;
    }

    private static long num(Object v) {
        return v instanceof Number ? ((Number) v).longValue() : 0;
    }

    /** Called from ObsInstrumentation.onShape for every recorded oracle check shape. */
    public static synchronized void recordShape(Map<String, Object> shape) {
        if (!configured) {
            return;
        }
        roundTotalShapes++;
        for (String cls : classify(shape)) {
            if (targets.containsKey(cls)) {
                roundTargetHits++;
                break; // share = fraction of shapes hitting any target class
            }
        }
    }

    /**
     * End-of-round accounting, called after onState from updateHandler. Captures the baseline
     * after warmup, then evaluates the pre-registered graduation rules; on graduation writes
     * the obs-ofs.jsonl event, exports the state snapshot for the utilization phase, and
     * suppresses further learning in this process.
     */
    public static synchronized void endRound(MainOptions options, long seed, int roundId) {
        if (!configured || learningSuppressed) {
            return;
        }
        double share = roundTotalShapes == 0 ? 0.0 : (double) roundTargetHits / roundTotalShapes;
        roundTargetHits = 0;
        roundTotalShapes = 0;
        shareHistory.add(share);
        if (shareHistory.size() < warmupRounds) {
            return;
        }
        if (baselineShare == null) {
            baselineShare = share; // first post-warmup round is the seed's own baseline
            return;
        }
        // degenerate case: a seed whose baseline never hits a target class (share 0) must not
        // graduate vacuously on 0 >= 3*0; an absolute 5% floor applies instead (disclosed in
        // the stage-4 sanity receipt; the 2x/3x pre-registrations are untouched)
        double threshold = baselineShare > 0 ? graduationMult * baselineShare : 0.05;
        double relDelta = baselineShare == 0 ? (share == 0 ? 0 : 1)
                : Math.abs(share - lastShare()) / Math.max(baselineShare, 1e-9);
        plateauStreak = relDelta < 0.05 ? plateauStreak + 1 : 0;
        if (share >= threshold) {
            graduate(options, seed, roundId, "threshold", share);
        } else if (plateauStreak >= plateauRounds) {
            graduate(options, seed, roundId, "plateau", share);
        }
    }

    private static double lastShare() {
        return shareHistory.isEmpty() ? 0 : shareHistory.get(shareHistory.size() - 1);
    }

    private static void graduate(MainOptions options, long seed, int roundId, String reason, double share) {
        gradReason = reason;
        learningSuppressed = true;
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("event", "ofs-graduation");
        event.put("run_id", ObsInstrumentation.currentRunId());
        event.put("segment_id", ObsInstrumentation.currentSegmentId());
        event.put("round", roundId);
        event.put("grad_reason", reason);
        event.put("baseline_share", baselineShare);
        event.put("final_share", share);
        event.put("mult", graduationMult);
        event.put("share_history", new ArrayList<>(shareHistory));
        event.put("targets", new LinkedHashMap<>(targets));
        Path snapDir = null;
        try {
            snapDir = Paths.get(options.getObsOutputDir()).resolve("ofs-graduation-snapshot");
            ObsStateSnapshot.exportTo(options, seed, snapDir);
        } catch (Exception e) {
            event.put("snapshot_error", String.valueOf(e.getMessage()));
        }
        event.put("snapshot_dir", snapDir == null ? null : snapDir.toString());
        ObsInstrumentation.onOfsEvent(event);
        System.out.println(String.format("[ofs] graduated (%s) at round %d: share %.3f (baseline %.3f)", reason,
                roundId, share, baselineShare));
    }

    /** Budget-exhaustion graduation is declared by the runner for segments that never fired. */
    public static synchronized String graduationReason() {
        return gradReason;
    }
}
