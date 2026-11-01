package sqlancer.general.interaction;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Frozen interaction rule loaded from a version-controlled JSON file (research plan §5). The rule only carries
 * structure and constraints; concrete identifiers, constants and rows are instantiated deterministically by
 * {@link InteractionCaseFactory}. LLM-proposed candidates become rules only after the deterministic validator
 * accepts them; the model never judges DBMS correctness.
 */
public final class InteractionRule {

    public enum Shape {
        IS_NULL, IS_NOT_NULL, COMPARISON, COALESCE_REWRITE, CASE_REWRITE
    }

    public enum RightType {
        INT, VARCHAR, BOOLEAN
    }

    public final String ruleId;
    public final String dbms;
    public final String oracle;
    public final Shape shape;
    public final RightType rightType;
    public final String cmpOp; // = != < <= > >= ; null for IS_NULL shapes
    public final List<String> featureSet;
    public final List<String> expectedTruthValues; // subset of TRUE, FALSE, UNKNOWN
    // witness data-role counts (arm D); -1 keeps the default recipe
    public final int matchedTrue;
    public final int matchedFalse;
    public final int matchedUnknown; // matched rows with NULL right column
    public final int unmatched;
    public final int duplicate; // right rows sharing one left key
    public final int orphan; // right rows with no left match
    public final List<String> duplicatePattern; // per-row truth role of the duplicate group: TRUE/FALSE/NULL
    public final List<String> mutationAxes;
    public final List<String> sourceDocIds;
    public final String modelId;
    public final String agentTaskId;
    public final int ruleVersion;
    public final Path sourcePath;

    private InteractionRule(JSONObject o, Path sourcePath) {
        this.ruleId = o.getString("rule_id");
        this.dbms = o.getString("dbms").toLowerCase(Locale.ROOT);
        this.oracle = o.getString("oracle").toUpperCase(Locale.ROOT);
        this.shape = Shape.valueOf(o.getString("shape").toUpperCase(Locale.ROOT));
        this.rightType = RightType.valueOf(o.getString("right_type").toUpperCase(Locale.ROOT));
        this.cmpOp = o.optString("cmp_op", null);
        this.featureSet = stringList(o.optJSONArray("feature_set"));
        this.expectedTruthValues = stringList(o.getJSONArray("expected_truth_values"));
        JSONObject w = o.optJSONObject("witness_counts");
        this.matchedTrue = w == null ? 1 : w.optInt("matched_true", 1);
        this.matchedFalse = w == null ? 1 : w.optInt("matched_false", 1);
        this.matchedUnknown = w == null ? 1 : w.optInt("matched_unknown", 1);
        this.unmatched = w == null ? 1 : w.optInt("unmatched", 1);
        this.duplicate = w == null ? 2 : w.optInt("duplicate", 2);
        this.orphan = w == null ? 1 : w.optInt("orphan", 1);
        this.duplicatePattern = stringList(o.optJSONArray("duplicate_pattern"));
        this.mutationAxes = stringList(o.optJSONArray("mutation_axes"));
        this.sourceDocIds = stringList(o.optJSONArray("source_doc_ids"));
        this.modelId = o.optString("model_id", "unknown");
        this.agentTaskId = o.optString("agent_task_id", "unknown");
        this.ruleVersion = o.optInt("rule_version", 1);
        this.sourcePath = sourcePath;
    }

    private static List<String> stringList(JSONArray a) {
        if (a == null) {
            return Collections.emptyList();
        }
        List<String> out = new ArrayList<>();
        for (int i = 0; i < a.length(); i++) {
            out.add(a.getString(i));
        }
        return out;
    }

    /** Structural validation independent of any DBMS (research plan §5 rule validator, step 1). */
    public List<String> structuralCheck() {
        List<String> problems = new ArrayList<>();
        if (!oracle.equals("WHERE")) {
            problems.add("oracle must be WHERE");
        }
        if (expectedTruthValues.isEmpty()) {
            problems.add("expected_truth_values empty");
        }
        for (String tv : expectedTruthValues) {
            if (!tv.equals("TRUE") && !tv.equals("FALSE") && !tv.equals("UNKNOWN")) {
                problems.add("bad truth value: " + tv);
            }
        }
        switch (shape) {
        case IS_NULL:
        case IS_NOT_NULL:
            if (cmpOp != null) {
                problems.add("cmp_op not applicable to IS_NULL shapes");
            }
            if (expectedTruthValues.contains("UNKNOWN")) {
                problems.add("IS NULL predicates never evaluate to UNKNOWN");
            }
            break;
        case COMPARISON:
        case COALESCE_REWRITE:
        case CASE_REWRITE:
            if (cmpOp == null) {
                problems.add("cmp_op required");
            } else if (!List.of("=", "!=", "<", "<=", ">", ">=").contains(cmpOp)) {
                problems.add("bad cmp_op: " + cmpOp);
            }
            if (rightType == RightType.BOOLEAN && !List.of("=", "!=").contains(cmpOp)) {
                problems.add("BOOLEAN right column supports only = and !=");
            }
            if (rightType == RightType.VARCHAR && !List.of("=", "!=", "<", "<=", ">", ">=").contains(cmpOp)) {
                problems.add("bad cmp_op for VARCHAR");
            }
            if ((shape == Shape.COALESCE_REWRITE || shape == Shape.CASE_REWRITE)
                    && expectedTruthValues.contains("UNKNOWN")) {
                problems.add("non-NULL fallback makes NULL-rewrites two-valued");
            }
            break;
        }
        if (matchedTrue < 1 || matchedFalse < 1 || unmatched < 1) {
            problems.add("witness recipe needs at least one TRUE, one FALSE and one unmatched row");
        }
        if (shape != Shape.IS_NULL && shape != Shape.IS_NOT_NULL && matchedUnknown < 1
                && expectedTruthValues.contains("UNKNOWN")) {
            problems.add("UNKNOWN expected but matched_unknown=0 and shape has no other UNKNOWN source");
        }
        if (!duplicatePattern.isEmpty()) {
            for (String e : duplicatePattern) {
                if (!e.equals("TRUE") && !e.equals("FALSE") && !e.equals("NULL")) {
                    problems.add("bad duplicate_pattern entry: " + e);
                }
            }
            if (duplicatePattern.size() < 2) {
                problems.add("duplicate_pattern needs at least 2 entries");
            }
        }
        if (shape == Shape.IS_NULL && matchedUnknown > 0) {
            // harmless but meaningless: for IS NULL the NULL row is the TRUE row
            problems.add("matched_unknown is meaningless for IS_NULL shapes (NULL row is the TRUE row)");
        }
        return problems;
    }

    public static InteractionRule parse(Path file) throws IOException {
        String text = Files.readString(file, StandardCharsets.UTF_8);
        return new InteractionRule(new JSONObject(text), file.toAbsolutePath());
    }

    public static List<InteractionRule> loadDir(Path dir) throws IOException {
        List<Path> files = new ArrayList<>();
        try (java.util.stream.Stream<Path> s = Files.list(dir)) {
            s.filter(p -> p.getFileName().toString().endsWith(".json")).sorted().forEach(files::add);
        }
        if (files.isEmpty()) {
            throw new IOException("no rule files in " + dir);
        }
        List<InteractionRule> rules = new ArrayList<>();
        for (Path p : files) {
            rules.add(parse(p));
        }
        return rules;
    }

    @Override
    public String toString() {
        return ruleId;
    }
}
