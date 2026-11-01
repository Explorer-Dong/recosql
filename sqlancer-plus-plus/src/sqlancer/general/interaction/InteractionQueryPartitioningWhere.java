package sqlancer.general.interaction;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

import sqlancer.IgnoreMeException;
import sqlancer.common.ast.newast.ColumnReferenceNode;
import sqlancer.common.ast.newast.NewBinaryOperatorNode;
import sqlancer.common.ast.newast.Node;
import sqlancer.common.ast.newast.TableReferenceNode;
import sqlancer.general.GeneralProvider.GeneralGlobalState;
import sqlancer.general.GeneralSchema.GeneralColumn;
import sqlancer.general.GeneralSchema.GeneralTable;
import sqlancer.general.GeneralSchema.GeneralTables;
import sqlancer.general.GeneralToStringVisitor;
import sqlancer.general.ast.GeneralBinaryComparisonOperator;
import sqlancer.general.ast.GeneralExpression;
import sqlancer.general.ast.GeneralJoin;
import sqlancer.general.ast.GeneralSelect;
import sqlancer.general.gen.GeneralTypedExpressionGenerator;
import sqlancer.general.oracle.GeneralQueryPartitioningWhere;

/**
 * Oracle adapter (research plan §5 module 4): feeds an {@link InteractionCase}'s frozen SELECT/JOIN/predicate into
 * the existing WHERE (TLP) oracle. The partition construction and result comparison are the vanilla implementation
 * inherited from {@link GeneralQueryPartitioningWhere}; this class only injects the case's skeleton via the
 * prepare/order-by hooks and records per-case outcomes and witness probes.
 */
public class InteractionQueryPartitioningWhere extends GeneralQueryPartitioningWhere {

    private static InteractionSession session;

    private InteractionCase current;
    private int preparedSeq = -1;

    public InteractionQueryPartitioningWhere(GeneralGlobalState state) {
        super(state);
    }

    static synchronized InteractionSession session(GeneralGlobalState state) {
        if (session == null) {
            session = InteractionSession.get(state);
        }
        return session;
    }

    @Override
    public void check() throws SQLException {
        InteractionSession sess = session(state);
        long t0 = System.nanoTime();
        InteractionCase c = sess.nextCase(state); // records ddl_error itself and throws IgnoreMeException
        current = c;
        try {
            sess.runProbes(c, state); // records probe_error itself
            super.check(); // vanilla partitioning logic via the prepare hook
            sess.recordOutcome(c, "oracle_pass", null, t0);
        } catch (AssertionError e) {
            sess.recordOutcome(c, "violation", e, t0);
            throw e;
        } catch (IgnoreMeException e) {
            sess.recordOutcome(c, "skip_expected_error", e, t0);
            throw e;
        } catch (SQLException | RuntimeException e) {
            sess.recordOutcome(c, "oracle_error", e, t0);
            if (InteractionSession.isConnectionFailure(wrapSql(e))) {
                throw e; // kill the run thread: the service is gone
            }
            throw new IgnoreMeException();
        }
    }

    private static SQLException wrapSql(Throwable t) {
        if (t instanceof SQLException) {
            return (SQLException) t;
        }
        return new SQLException(String.valueOf(t.getMessage()));
    }

    @Override
    protected void prepareSelectAndPredicate() throws SQLException {
        if (current == null) {
            throw new IllegalStateException("no interaction case prepared");
        }
        if (preparedSeq == current.seq) {
            return; // already built for this case by check()
        }
        buildFrom(current);
    }

    private void buildFrom(InteractionCase c) {
        s = state.getSchema();
        targetTables = new GeneralTables(List.of(c.leftTable, c.rightTable));
        gen = new GeneralTypedExpressionGenerator(state).setColumns(targetTables.getColumns());

        GeneralColumn lk = c.leftTable.getColumns().get(0);
        GeneralColumn rk = c.rightTable.getColumns().get(1);
        GeneralColumn rid = c.rightTable.getColumns().get(0);
        GeneralColumn rc = c.rightTable.getColumns().get(2);
        TableReferenceNode<GeneralExpression, GeneralTable> lref = new TableReferenceNode<>(c.leftTable);
        TableReferenceNode<GeneralExpression, GeneralTable> rref = new TableReferenceNode<>(c.rightTable);
        Node<GeneralExpression> on = new NewBinaryOperatorNode<>(new ColumnReferenceNode<>(lk),
                new ColumnReferenceNode<>(rk), GeneralBinaryComparisonOperator.EQUALS);
        GeneralJoin join = GeneralJoin.createLeftOuterJoin(lref, rref, on);

        select = new GeneralSelect();
        List<Node<GeneralExpression>> fetch = new ArrayList<>();
        fetch.add(new ColumnReferenceNode<>(lk));
        fetch.add(new ColumnReferenceNode<>(rid));
        fetch.add(new ColumnReferenceNode<>(rc));
        select.setFetchColumns(fetch);
        select.setJoinList(List.of(join));
        select.setFromList(new ArrayList<>());
        select.setWhereClause(null);

        initializeTernaryPredicateVariants(); // generatePredicate() overridden below

        // four-query rendering plus the consistency check (plan §5 module 4)
        select.setWhereClause(null);
        String original = GeneralToStringVisitor.asString(select);
        select.setWhereClause(predicate);
        String qTrue = GeneralToStringVisitor.asString(select);
        select.setWhereClause(negatedPredicate);
        String qFalse = GeneralToStringVisitor.asString(select);
        select.setWhereClause(isNullPredicate);
        String qNull = GeneralToStringVisitor.asString(select);
        select.setWhereClause(null);

        String p = GeneralToStringVisitor.asString(c.predicate);
        boolean consistent = wherePart(qTrue).equals(p) && wherePart(qFalse).equals("(NOT " + p + ")")
                && wherePart(qNull).equals("((" + p + ") IS NULL)") && samePrefix(original, qTrue)
                && samePrefix(original, qFalse) && samePrefix(original, qNull);
        c.originalQuery = original;
        c.trueQuery = qTrue;
        c.falseQuery = qFalse;
        c.nullQuery = qNull;
        c.fourQueryConsistent = consistent;

        preparedSeq = c.seq;
    }

    private static String wherePart(String query) {
        int i = query.lastIndexOf(" WHERE ");
        return i < 0 ? "" : query.substring(i + " WHERE ".length());
    }

    private static boolean samePrefix(String a, String b) {
        // the original query carries no WHERE clause: its full string is the prefix
        int ia = a.lastIndexOf(" WHERE ");
        int ib = b.lastIndexOf(" WHERE ");
        String pa = ia < 0 ? a : a.substring(0, ia);
        String pb = ib < 0 ? b : b.substring(0, ib);
        return pa.equals(pb);
    }

    @Override
    protected Node<GeneralExpression> generatePredicate() {
        if (current == null) {
            throw new IllegalStateException("no interaction case prepared");
        }
        return current.predicate;
    }

    @Override
    protected boolean decideOrderBy() {
        // frozen query skeleton: interaction cases never attach ORDER BY (recorded in protocol.md)
        return false;
    }
}
