package sqlancer.general.interaction;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import sqlancer.common.ast.newast.ColumnReferenceNode;
import sqlancer.common.ast.newast.NewBinaryOperatorNode;
import sqlancer.common.ast.newast.NewFunctionNode;
import sqlancer.common.ast.newast.NewUnaryPostfixOperatorNode;
import sqlancer.common.ast.newast.Node;
import sqlancer.common.ast.newast.TableReferenceNode;
import sqlancer.general.GeneralSchema.GeneralColumn;
import sqlancer.general.GeneralSchema.GeneralCompositeDataType;
import sqlancer.general.GeneralSchema.GeneralDataType;
import sqlancer.general.GeneralSchema.GeneralTable;
import sqlancer.general.ast.GeneralBinaryComparisonOperator;
import sqlancer.general.ast.GeneralConstant;
import sqlancer.general.ast.GeneralExpression;
import sqlancer.general.ast.GeneralJoin;
import sqlancer.general.ast.GeneralUnaryPostfixOperator;
import sqlancer.general.GeneralToStringVisitor;

/**
 * Deterministic case instantiation (research plan §5 module 3). Receives only frozen validated rules; instantiates
 * identifiers, constants, rows and predicates from (rule, arm, seed, caseIndex). The rule pool is a read-only input:
 * nothing here looks at test outcomes.
 */
public final class InteractionCaseFactory {

    public static final String LEFT_TABLE = "il0";
    public static final String RIGHT_TABLE = "ir0";

    private InteractionCaseFactory() {
    }

    public static InteractionCase instantiate(InteractionRule rule, String arm, long seed, int caseIndex, int seq) {
        Random rng = new Random(seed * 1_000_003L + caseIndex * 7919L);
        String caseId = String.format("c-%s-%d-%s-%06d", arm, seed, rule.ruleId, caseIndex);

        // -------- constants (mutation axis: key_value / predicate constant) --------
        int keyBase = 10 + rng.nextInt(1000);
        int delta = 1 + rng.nextInt(10);
        long constInt = rng.nextInt(101) - 50;
        String constStr = "s" + rng.nextInt(50);
        boolean constBool = rng.nextBoolean();

        RightVal c = new RightVal(rule.rightType);
        c.setFromConst(constInt, constStr, constBool);
        RightVal trueVal = satisfy(rule, c, delta, rng);
        RightVal falseVal = oppose(rule, c, delta, rng);
        RightVal fallback = satisfy(rule, c, delta, rng); // for COALESCE/CASE rewrites

        // -------- role counts by arm --------
        int nTrue, nFalse, nUnknown, nUnmatched, nDup, nOrphan;
        boolean cInapplicable = false;
        if (arm.equals("D")) {
            nTrue = rule.matchedTrue;
            nFalse = rule.matchedFalse;
            nUnknown = rule.matchedUnknown;
            nUnmatched = rule.unmatched;
            nDup = rule.duplicate;
            nOrphan = rule.orphan;
        } else if (arm.equals("C")) {
            // pre-registered generic heuristic (research plan §7): applies to simple numeric predicates only
            if (rule.shape == InteractionRule.Shape.COMPARISON && rule.rightType == InteractionRule.RightType.INT) {
                nTrue = 1;
                nFalse = 1;
                nUnknown = 1;
                nUnmatched = 1;
                nDup = 2;
                nOrphan = 0;
            } else {
                cInapplicable = true;
                nTrue = rule.matchedTrue;
                nFalse = rule.matchedFalse;
                nUnknown = rule.matchedUnknown;
                nUnmatched = rule.unmatched;
                nDup = rule.duplicate;
                nOrphan = rule.orphan;
            }
        } else {
            // arm B: identical table shapes and row counts as arm D, values random
            nTrue = rule.matchedTrue;
            nFalse = rule.matchedFalse;
            nUnknown = rule.matchedUnknown;
            nUnmatched = rule.unmatched;
            nDup = rule.duplicate;
            nOrphan = rule.orphan;
        }

        // -------- rows --------
        List<String> leftRows = new ArrayList<>();
        List<String> rightRows = new ArrayList<>();
        int keyAlloc = keyBase;
        int ridAlloc = 1;

        if (arm.equals("B") || cInapplicable) {
            randomData(rng, rule, nTrue, nFalse, nUnknown, nUnmatched, nDup, nOrphan, keyBase, leftRows, rightRows);
        } else {
            // deterministic relational data per witness roles
            for (int i = 0; i < nTrue; i++) {
                int k = ++keyAlloc;
                leftRows.add(String.format("(%d, %d)", k, rng.nextInt(100)));
                String v = trueRoleValue(rule, trueVal, rng);
                rightRows.add(String.format("(%d, %d, %s)", ridAlloc++, k, v));
            }
            for (int i = 0; i < nFalse; i++) {
                int k = ++keyAlloc;
                leftRows.add(String.format("(%d, %d)", k, rng.nextInt(100)));
                String v = falseRoleValue(rule, falseVal, rng);
                rightRows.add(String.format("(%d, %d, %s)", ridAlloc++, k, v));
            }
            if (nUnknown > 0 && rule.shape != InteractionRule.Shape.IS_NULL
                    && rule.shape != InteractionRule.Shape.IS_NOT_NULL) {
                for (int i = 0; i < nUnknown; i++) {
                    int k = ++keyAlloc;
                    leftRows.add(String.format("(%d, %d)", k, rng.nextInt(100)));
                    rightRows.add(String.format("(%d, %d, NULL)", ridAlloc++, k));
                }
            }
            // duplicate-match group: one left key, right rows per the rule's duplicate pattern
            // (default: first row TRUE, then alternating NULL / FALSE)
            int dupRows = rule.duplicatePattern.isEmpty() ? nDup : Math.max(nDup, rule.duplicatePattern.size());
            if (dupRows > 0) {
                int k = ++keyAlloc;
                leftRows.add(String.format("(%d, %d)", k, rng.nextInt(100)));
                for (int i = 0; i < dupRows; i++) {
                    String v;
                    if (!rule.duplicatePattern.isEmpty()) {
                        String role = rule.duplicatePattern.get(i % rule.duplicatePattern.size());
                        v = dupRoleValue(rule, role, trueVal, falseVal, rng);
                    } else if (i == 0) {
                        v = trueRoleValue(rule, trueVal, rng);
                    } else if (rule.shape == InteractionRule.Shape.IS_NULL
                            || rule.shape == InteractionRule.Shape.IS_NOT_NULL) {
                        v = i % 2 == 0 ? "NULL" : nonNullValue(rule, rng).sql(rule);
                    } else if (i % 2 == 1) {
                        v = "NULL";
                    } else {
                        v = falseVal.sql(rule);
                    }
                    rightRows.add(String.format("(%d, %d, %s)", ridAlloc++, k, v));
                }
            }
            for (int i = 0; i < nUnmatched; i++) {
                int k = ++keyAlloc;
                leftRows.add(String.format("(%d, %d)", k, rng.nextInt(100)));
            }
            for (int i = 0; i < nOrphan; i++) {
                int k = ++keyAlloc;
                rightRows.add(String.format("(%d, %d, %s)", ridAlloc++, k,
                        rng.nextInt(4) == 0 ? "NULL" : nonNullValue(rule, rng).sql(rule)));
            }
        }

        // -------- schema objects and DDL/DML --------
        String rightDdlType = ddlType(rule.rightType);
        GeneralColumn lcol0 = new GeneralColumn("lk", typeOf(InteractionRule.RightType.INT), true, false);
        GeneralColumn lcol1 = new GeneralColumn("lc", typeOf(InteractionRule.RightType.INT), false, true);
        GeneralColumn rcol0 = new GeneralColumn("rid", typeOf(InteractionRule.RightType.INT), true, false);
        GeneralColumn rcol1 = new GeneralColumn("rk", typeOf(InteractionRule.RightType.INT), false, true);
        GeneralColumn rcol2 = new GeneralColumn("rc", typeOf(rule.rightType), false, true);
        GeneralTable lt = new GeneralTable(LEFT_TABLE, List.of(lcol0, lcol1), false);
        GeneralTable rt = new GeneralTable(RIGHT_TABLE, List.of(rcol0, rcol1, rcol2), false);
        lt.getColumns().forEach(col -> col.setTable(lt));
        rt.getColumns().forEach(col -> col.setTable(rt));

        List<String> ddl = new ArrayList<>();
        ddl.add(String.format("DROP TABLE IF EXISTS %s", RIGHT_TABLE));
        ddl.add(String.format("DROP TABLE IF EXISTS %s", LEFT_TABLE));
        ddl.add(String.format("CREATE TABLE %s (lk INT PRIMARY KEY, lc INT)", LEFT_TABLE));
        ddl.add(String.format("CREATE TABLE %s (rid INT PRIMARY KEY, rk INT, rc %s)", RIGHT_TABLE, rightDdlType));

        List<String> dml = new ArrayList<>();
        dml.add(String.format("INSERT INTO %s VALUES %s", LEFT_TABLE, String.join(", ", leftRows)));
        dml.add(String.format("INSERT INTO %s VALUES %s", RIGHT_TABLE, String.join(", ", rightRows)));

        // -------- join skeleton and predicate AST --------
        TableReferenceNode<GeneralExpression, GeneralTable> lref = new TableReferenceNode<>(lt);
        TableReferenceNode<GeneralExpression, GeneralTable> rref = new TableReferenceNode<>(rt);
        Node<GeneralExpression> on = new NewBinaryOperatorNode<>(new ColumnReferenceNode<>(lcol0),
                new ColumnReferenceNode<>(rcol1), GeneralBinaryComparisonOperator.EQUALS);
        GeneralJoin join = GeneralJoin.createLeftOuterJoin(lref, rref, on);
        String fromJoinSql = "FROM " + GeneralToStringVisitor.asString(join);

        Node<GeneralExpression> predicate = buildPredicate(rule, rcol2, c, trueVal, fallback);

        return new InteractionCase(caseId, rule.ruleId, arm, seed, caseIndex, seq, cInapplicable, lt, rt, ddl, dml,
                fromJoinSql, predicate, GeneralToStringVisitor.asString(predicate), rule.expectedTruthValues);
    }

    private static void randomData(Random rng, InteractionRule rule, int nTrue, int nFalse, int nUnknown,
            int nUnmatched, int nDup, int nOrphan, int keyBase, List<String> leftRows, List<String> rightRows) {
        int nLeft = nTrue + nFalse + Math.max(0, nUnknown) + nUnmatched + (nDup > 0 ? 1 : 0);
        int nRight = nTrue + nFalse + Math.max(0, nUnknown) + Math.max(0, nDup) + nOrphan;
        int rid = 1;
        for (int i = 0; i < nLeft; i++) {
            leftRows.add(String.format("(%d, %d)", keyBase + rng.nextInt(10000), rng.nextInt(100)));
        }
        for (int i = 0; i < nRight; i++) {
            int rk = keyBase + rng.nextInt(10000);
            String rc = randomRightValue(rng, rule);
            rightRows.add(String.format("(%d, %d, %s)", rid++, rk, rc));
        }
    }

    private static String randomRightValue(Random rng, InteractionRule rule) {
        if (rng.nextInt(4) == 0) {
            return "NULL";
        }
        switch (rule.rightType) {
        case INT:
            return String.valueOf(rng.nextInt(101) - 50);
        case VARCHAR:
            return "'s" + rng.nextInt(50) + "'";
        case BOOLEAN:
            return rng.nextBoolean() ? "TRUE" : "FALSE";
        default:
            throw new AssertionError(rule.rightType);
        }
    }

    /** literal SQL for a predicate-TRUE role row of the rule's shape */
    private static String trueRoleValue(InteractionRule rule, RightVal trueVal, Random rng) {
        if (rule.shape == InteractionRule.Shape.IS_NULL) {
            return "NULL";
        }
        if (rule.shape == InteractionRule.Shape.IS_NOT_NULL) {
            return nonNullValue(rule, rng).sql(rule);
        }
        return trueVal.sql(rule);
    }

    /** literal SQL for a predicate-FALSE role row of the rule's shape */
    private static String falseRoleValue(InteractionRule rule, RightVal falseVal, Random rng) {
        if (rule.shape == InteractionRule.Shape.IS_NULL) {
            return nonNullValue(rule, rng).sql(rule);
        }
        if (rule.shape == InteractionRule.Shape.IS_NOT_NULL) {
            return "NULL";
        }
        return falseVal.sql(rule);
    }

    /** literal SQL for one duplicate-group row by its declared truth role */
    private static String dupRoleValue(InteractionRule rule, String role, RightVal trueVal, RightVal falseVal,
            Random rng) {
        if (role.equals("NULL")) {
            return "NULL";
        }
        return role.equals("TRUE") ? trueRoleValue(rule, trueVal, rng) : falseRoleValue(rule, falseVal, rng);
    }

    private static RightVal nonNullValue(InteractionRule rule, Random rng) {
        RightVal v = new RightVal(rule.rightType);
        switch (rule.rightType) {
        case INT:
            v.i = rng.nextInt(101) - 50;
            break;
        case VARCHAR:
            v.s = "s" + rng.nextInt(50);
            break;
        case BOOLEAN:
            v.b = rng.nextBoolean();
            break;
        }
        return v;
    }

    private static String ddlType(InteractionRule.RightType t) {
        switch (t) {
        case INT:
            return "INT";
        case VARCHAR:
            return "VARCHAR";
        case BOOLEAN:
            return "BOOLEAN";
        }
        throw new AssertionError(t);
    }

    private static GeneralCompositeDataType typeOf(InteractionRule.RightType t) {
        switch (t) {
        case INT:
            return GeneralDataType.INT.get();
        case VARCHAR:
            return GeneralDataType.STRING.get();
        case BOOLEAN:
            return GeneralDataType.BOOLEAN.get();
        }
        throw new AssertionError(t);
    }

    private static Node<GeneralExpression> buildPredicate(InteractionRule rule, GeneralColumn rc, RightVal c,
            RightVal trueVal, RightVal fallback) {
        ColumnReferenceNode<GeneralExpression, GeneralColumn> rcRef = new ColumnReferenceNode<>(rc);
        switch (rule.shape) {
        case IS_NULL:
            return new NewUnaryPostfixOperatorNode<>(rcRef, GeneralUnaryPostfixOperator.IS_NULL);
        case IS_NOT_NULL:
            return new NewUnaryPostfixOperatorNode<>(rcRef, GeneralUnaryPostfixOperator.IS_NOT_NULL);
        case COMPARISON:
            return new NewBinaryOperatorNode<>(rcRef, constNode(rule, c), cmpOp(rule.cmpOp));
        case COALESCE_REWRITE:
            return new NewBinaryOperatorNode<>(
                    new NewFunctionNode<>(List.of(rcRef, constNode(rule, fallback)), "COALESCE"),
                    constNode(rule, c), cmpOp(rule.cmpOp));
        case CASE_REWRITE:
            return new NewBinaryOperatorNode<>(
                    new InteractionCaseWhenNode(
                            new NewUnaryPostfixOperatorNode<>(rcRef, GeneralUnaryPostfixOperator.IS_NULL),
                            constNode(rule, fallback), rcRef),
                    constNode(rule, c), cmpOp(rule.cmpOp));
        }
        throw new AssertionError(rule.shape);
    }

    private static GeneralBinaryComparisonOperator cmpOp(String op) {
        switch (op) {
        case "=":
            return GeneralBinaryComparisonOperator.EQUALS;
        case "!=":
            return GeneralBinaryComparisonOperator.NOT_EQUALS;
        case "<":
            return GeneralBinaryComparisonOperator.SMALLER;
        case "<=":
            return GeneralBinaryComparisonOperator.SMALLER_EQUALS;
        case ">":
            return GeneralBinaryComparisonOperator.GREATER;
        case ">=":
            return GeneralBinaryComparisonOperator.GREATER_EQUALS;
        }
        throw new AssertionError(op);
    }

    private static Node<GeneralExpression> constNode(InteractionRule rule, RightVal v) {
        switch (rule.rightType) {
        case INT:
            return GeneralConstant.createIntConstant(v.i);
        case VARCHAR:
            return GeneralConstant.createStringConstant(v.s);
        case BOOLEAN:
            return GeneralConstant.createBooleanConstant(v.b);
        }
        throw new AssertionError(rule.rightType);
    }

    /** value satisfying cmp(op, value, const) — falls back to a plain non-null value for IS_NULL shapes. */
    private static RightVal satisfy(InteractionRule rule, RightVal c, int delta, Random rng) {
        RightVal v = new RightVal(rule.rightType);
        if (rule.shape == InteractionRule.Shape.IS_NULL || rule.shape == InteractionRule.Shape.IS_NOT_NULL) {
            return nonNullValue(rule, rng);
        }
        switch (rule.rightType) {
        case INT:
            v.i = intSatisfy(rule.cmpOp, c.i, delta);
            break;
        case VARCHAR:
            v.s = strSatisfy(rule.cmpOp, c.s);
            break;
        case BOOLEAN:
            v.b = rule.cmpOp.equals("=") ? c.b : !c.b;
            break;
        }
        return v;
    }

    /** value violating cmp(op, value, const). */
    private static RightVal oppose(InteractionRule rule, RightVal c, int delta, Random rng) {
        RightVal v = new RightVal(rule.rightType);
        if (rule.shape == InteractionRule.Shape.IS_NULL || rule.shape == InteractionRule.Shape.IS_NOT_NULL) {
            return nonNullValue(rule, rng);
        }
        switch (rule.rightType) {
        case INT:
            v.i = intOppose(rule.cmpOp, c.i, delta);
            break;
        case VARCHAR:
            v.s = strOppose(rule.cmpOp, c.s);
            break;
        case BOOLEAN:
            v.b = rule.cmpOp.equals("=") ? !c.b : c.b;
            break;
        }
        return v;
    }

    private static long intSatisfy(String op, long c, int delta) {
        switch (op) {
        case "=":
            return c;
        case "!=":
            return c + delta;
        case "<":
            return c - delta;
        case "<=":
            return c;
        case ">":
            return c + delta;
        case ">=":
            return c;
        }
        throw new AssertionError(op);
    }

    private static long intOppose(String op, long c, int delta) {
        switch (op) {
        case "=":
            return c + delta;
        case "!=":
            return c;
        case "<":
            return c + delta;
        case "<=":
            return c + delta;
        case ">":
            return c - delta;
        case ">=":
            return c - delta;
        }
        throw new AssertionError(op);
    }

    // lexicographic helpers; constants are 's<n>' so single letters are safely outside
    private static String strSatisfy(String op, String c) {
        switch (op) {
        case "=":
            return c;
        case "!=":
            return c + "x";
        case "<":
            return "a";
        case "<=":
            return "a";
        case ">":
            return "z";
        case ">=":
            return "z";
        }
        throw new AssertionError(op);
    }

    private static String strOppose(String op, String c) {
        switch (op) {
        case "=":
            return c + "x";
        case "!=":
            return c;
        case "<":
            return "z";
        case "<=":
            return "z";
        case ">":
            return "a";
        case ">=":
            return "a";
        }
        throw new AssertionError(op);
    }

    private static final class RightVal {
        final InteractionRule.RightType type;
        long i;
        String s;
        boolean b;

        RightVal(InteractionRule.RightType type) {
            this.type = type;
        }

        void setFromConst(long constInt, String constStr, boolean constBool) {
            switch (type) {
            case INT:
                i = constInt;
                break;
            case VARCHAR:
                s = constStr;
                break;
            case BOOLEAN:
                b = constBool;
                break;
            }
        }

        String sql(InteractionRule rule) {
            switch (type) {
            case INT:
                return String.valueOf(i);
            case VARCHAR:
                return "'" + s + "'";
            case BOOLEAN:
                return b ? "TRUE" : "FALSE";
            }
            throw new AssertionError(type);
        }
    }
}
