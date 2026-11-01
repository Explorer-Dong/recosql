package sqlancer.general.interaction;

import sqlancer.common.ast.newast.Node;
import sqlancer.general.ast.GeneralExpression;

/**
 * CASE WHEN cond THEN a ELSE b END expression for interaction predicates. Rendering support is added to
 * {@link sqlancer.general.GeneralToStringVisitor} (additive branch, vanilla behaviour unchanged).
 */
public final class InteractionCaseWhenNode implements Node<GeneralExpression> {

    private final Node<GeneralExpression> condition;
    private final Node<GeneralExpression> thenExpr;
    private final Node<GeneralExpression> elseExpr;

    public InteractionCaseWhenNode(Node<GeneralExpression> condition, Node<GeneralExpression> thenExpr,
            Node<GeneralExpression> elseExpr) {
        this.condition = condition;
        this.thenExpr = thenExpr;
        this.elseExpr = elseExpr;
    }

    public Node<GeneralExpression> getCondition() {
        return condition;
    }

    public Node<GeneralExpression> getThenExpr() {
        return thenExpr;
    }

    public Node<GeneralExpression> getElseExpr() {
        return elseExpr;
    }
}
