package sqlancer.common.ast.newast;

/** SQL searched CASE: the condition is evaluated as a predicate, like WHERE. */
public final class NewSearchedCaseNode<T> implements Node<T> {

    private final Node<T> condition;
    private final Node<T> trueExpr;
    private final Node<T> elseExpr;

    public NewSearchedCaseNode(Node<T> condition, Node<T> trueExpr, Node<T> elseExpr) {
        this.condition = condition;
        this.trueExpr = trueExpr;
        this.elseExpr = elseExpr;
    }

    public Node<T> getCondition() {
        return condition;
    }

    public Node<T> getTrueExpr() {
        return trueExpr;
    }

    public Node<T> getElseExpr() {
        return elseExpr;
    }
}
