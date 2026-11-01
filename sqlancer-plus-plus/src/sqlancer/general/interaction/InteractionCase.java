package sqlancer.general.interaction;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import sqlancer.common.ast.newast.Node;
import sqlancer.general.GeneralSchema.GeneralColumn;
import sqlancer.general.GeneralSchema.GeneralTable;
import sqlancer.general.ast.GeneralExpression;

/**
 * One instantiated interaction case: deterministic DDL/DML, the frozen join skeleton, the predicate AST and the
 * rendered four-query form. Cases are pure data; execution happens in the oracle adapter.
 */
public final class InteractionCase {

    public final String caseId;
    public final String ruleId;
    public final String arm; // B, C, D
    public final long seed;
    public final int caseIndex;
    public final int seq; // session-local monotonic sequence
    public final boolean cInapplicable; // arm C fell back to random data (pre-registered accounting)

    public final GeneralTable leftTable;
    public final GeneralTable rightTable;

    /** CREATE TABLE statements in execution order. */
    public final List<String> ddl;
    /** INSERT statements in execution order. */
    public final List<String> dml;

    /** join skeleton WITHOUT where clause: "FROM il0 LEFT JOIN ir0 ON (...)" including FROM. */
    public final String fromJoinSql;
    public final Node<GeneralExpression> predicate;
    public final String predicateSql;
    public final List<String> expectedTruthValues;

    /** rendered four-query form; filled by the oracle adapter after the consistency check */
    public String originalQuery;
    public String trueQuery;
    public String falseQuery;
    public String nullQuery;
    public boolean fourQueryConsistent;

    /** witness probe outcomes; null until the probes ran */
    public Long unmatchedCount;
    public Long trueCount;
    public Long falseCount;
    public Long unknownCount;
    public boolean witnessPass;
    public boolean witnessEvaluated;

    public final Map<String, Long> timings = new LinkedHashMap<>();

    /** set when a terminal failure record was already written for this case (no double counting) */
    public boolean failureRecorded;

    InteractionCase(String caseId, String ruleId, String arm, long seed, int caseIndex, int seq, boolean cInapplicable,
            GeneralTable leftTable, GeneralTable rightTable, List<String> ddl, List<String> dml, String fromJoinSql,
            Node<GeneralExpression> predicate, String predicateSql, List<String> expectedTruthValues) {
        this.caseId = caseId;
        this.ruleId = ruleId;
        this.arm = arm;
        this.seed = seed;
        this.caseIndex = caseIndex;
        this.seq = seq;
        this.cInapplicable = cInapplicable;
        this.leftTable = leftTable;
        this.rightTable = rightTable;
        this.ddl = ddl;
        this.dml = dml;
        this.fromJoinSql = fromJoinSql;
        this.predicate = predicate;
        this.predicateSql = predicateSql;
        this.expectedTruthValues = expectedTruthValues;
    }

    /** Probe SQL for the number of unmatched left rows surviving the join (right PK is NOT NULL). */
    public String unmatchedProbeSql() {
        return "SELECT COUNT(*) FROM " + stripFrom(fromJoinSql) + " WHERE " + rightTable.getName() + ".rid IS NULL";
    }

    /** Truth-set probes reuse the exact predicate rendering of the oracle's partitions. */
    public List<String> truthProbeSqls() {
        List<String> out = new ArrayList<>();
        out.add("SELECT COUNT(*) FROM " + stripFrom(fromJoinSql) + " WHERE " + predicateSql);
        out.add("SELECT COUNT(*) FROM " + stripFrom(fromJoinSql) + " WHERE (NOT " + predicateSql + ")");
        out.add("SELECT COUNT(*) FROM " + stripFrom(fromJoinSql) + " WHERE ((" + predicateSql + ") IS NULL)");
        return out;
    }

    private static String stripFrom(String fromJoinSql) {
        assert fromJoinSql.startsWith("FROM ");
        return fromJoinSql.substring("FROM ".length());
    }

    public GeneralTable[] tables() {
        return new GeneralTable[] { leftTable, rightTable };
    }

    public List<GeneralColumn> columns() {
        List<GeneralColumn> out = new ArrayList<>(leftTable.getColumns());
        out.addAll(rightTable.getColumns());
        return out;
    }
}
