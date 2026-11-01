package sqlancer.obs;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import sqlancer.common.ast.newast.ColumnReferenceNode;
import sqlancer.common.ast.newast.NewAliasNode;
import sqlancer.common.ast.newast.NewBetweenOperatorNode;
import sqlancer.common.ast.newast.NewBinaryOperatorNode;
import sqlancer.common.ast.newast.NewCaseOperatorNode;
import sqlancer.common.ast.newast.NewFunctionNode;
import sqlancer.common.ast.newast.NewInOperatorNode;
import sqlancer.common.ast.newast.NewOrderingTerm;
import sqlancer.common.ast.newast.NewPostfixTextNode;
import sqlancer.common.ast.newast.NewTernaryNode;
import sqlancer.common.ast.newast.NewUnaryPostfixOperatorNode;
import sqlancer.common.ast.newast.NewUnaryPrefixOperatorNode;
import sqlancer.common.ast.newast.Node;
import sqlancer.general.GeneralSchema.GeneralColumn;
import sqlancer.general.ast.GeneralCast;
import sqlancer.general.ast.GeneralConstant;
import sqlancer.general.ast.GeneralExpression;
import sqlancer.general.ast.GeneralSelect;

/**
 * Stage-1 A4: extract a comparable shape vector from a generated oracle select. Records the
 * structural features that determine which oracle form was exercised (predicate column types,
 * value classes, ordering/aggregation/join/subquery presence) without dumping full SQL.
 */
public final class ObsShapeExtractor {

    private ObsShapeExtractor() {
    }

    public static Map<String, Object> extract(GeneralSelect select) {
        Map<String, Object> shape = new LinkedHashMap<>();
        try {
            shape.put("distinct", select != null && select.isDistinct());
            Walker walker = new Walker();
            fillSelectShape(select, shape, walker);
            fillPredicateShape(walker, shape);
        } catch (Exception e) {
            shape.put("extract_error", String.valueOf(e));
        }
        return shape;
    }

    /** Variant for oracles that build their query pair without a shared GeneralSelect (NoREC). */
    public static Map<String, Object> extract(Node<GeneralExpression> predicate,
            List<Node<GeneralExpression>> fromList, List<Node<GeneralExpression>> joins, String oracleForm) {
        Map<String, Object> shape = new LinkedHashMap<>();
        try {
            GeneralSelect select = new GeneralSelect();
            select.setFetchColumns(java.util.Collections.emptyList());
            select.setFromList(fromList);
            select.setJoinList(joins);
            select.setWhereClause(predicate);
            shape.put("oracle_form", oracleForm);
            Walker walker = new Walker();
            fillSelectShape(select, shape, walker);
            fillPredicateShape(walker, shape);
        } catch (Exception e) {
            shape.put("extract_error", String.valueOf(e));
        }
        return shape;
    }

    @SuppressWarnings("unchecked")
    private static void fillSelectShape(GeneralSelect select, Map<String, Object> shape, Walker walker) {
        if (select != null) {
            List<Node<GeneralExpression>> fetch = select.getFetchColumns();
            shape.put("fetch_columns", fetch == null ? 0 : fetch.size());
            boolean star = false;
            if (fetch != null) {
                for (Node<GeneralExpression> f : fetch) {
                    if (f instanceof ColumnReferenceNode && "*"
                            .equals(((ColumnReferenceNode<GeneralExpression, GeneralColumn>) f).getColumn().getName())) {
                        star = true;
                    }
                }
            }
            shape.put("fetch_star", star);
            shape.put("from_tables", select.getFromList() == null ? 0 : select.getFromList().size());
            List<Node<GeneralExpression>> joins = select.getJoinList();
            shape.put("joins", joins == null ? 0 : joins.size());
            if (joins != null) {
                Map<String, Integer> joinKinds = new TreeMap<>();
                for (Node<GeneralExpression> join : joins) {
                    joinKinds.merge(join.getClass().getSimpleName(), 1, Integer::sum);
                }
                shape.put("join_kinds", joinKinds);
            }
            List<Node<GeneralExpression>> orderBy = select.getOrderByExpressions();
            shape.put("order_by", orderBy == null ? 0 : orderBy.size());
            if (orderBy != null) {
                for (Node<GeneralExpression> order : orderBy) {
                    if (order instanceof NewOrderingTerm) {
                        walker.walk(((NewOrderingTerm<GeneralExpression>) order).getExpr(), 0);
                    }
                }
            }
            if (select.getWhereClause() != null) {
                walker.walk(select.getWhereClause(), 0);
            }
        }
    }

    private static void fillPredicateShape(Walker walker, Map<String, Object> shape) {
        shape.put("predicate_depth", walker.maxDepth);
        shape.put("predicate_column_types", walker.columnTypes);
        shape.put("predicate_primary_key_columns", walker.primaryKeyColumns);
        shape.put("predicate_value_classes", walker.valueClasses);
        shape.put("predicate_node_kinds", walker.nodeKinds);
        shape.put("subqueries", walker.subqueries);
    }

    @SuppressWarnings("unchecked")
    private static final class Walker {
        int maxDepth;
        final Map<String, Integer> columnTypes = new TreeMap<>();
        final Map<String, Integer> valueClasses = new TreeMap<>();
        final Map<String, Integer> nodeKinds = new TreeMap<>();
        int subqueries;
        int primaryKeyColumns;

        void walk(Node<GeneralExpression> node, int depth) {
            if (node == null) {
                return;
            }
            maxDepth = Math.max(maxDepth, depth + 1);
            if (node instanceof ColumnReferenceNode) {
                GeneralColumn column = ((ColumnReferenceNode<GeneralExpression, GeneralColumn>) node).getColumn();
                columnTypes.merge(String.valueOf(column.getType()).replaceAll("\\s+", ""), 1, Integer::sum);
                if (column.isPrimaryKey()) {
                    primaryKeyColumns++;
                }
                return;
            }
            if (node instanceof GeneralConstant) {
                valueClasses.merge(node.getClass().getSimpleName(), 1, Integer::sum);
                return;
            }
            if (node instanceof NewFunctionNode) {
                nodeKinds.merge("function", 1, Integer::sum);
                for (Node<GeneralExpression> arg : ((NewFunctionNode<GeneralExpression, ?>) node).getArgs()) {
                    walk(arg, depth + 1);
                }
                return;
            }
            if (node instanceof GeneralCast) {
                nodeKinds.merge("cast", 1, Integer::sum);
            } else if (node instanceof NewBinaryOperatorNode) {
                nodeKinds.merge("binary_" + node.getClass().getSimpleName().replace("General", "").toLowerCase(), 1,
                        Integer::sum);
            } else if (node instanceof NewUnaryPrefixOperatorNode || node instanceof NewUnaryPostfixOperatorNode) {
                nodeKinds.merge("unary", 1, Integer::sum);
            } else if (node instanceof NewBetweenOperatorNode || node instanceof NewInOperatorNode
                    || node instanceof NewCaseOperatorNode || node instanceof NewTernaryNode
                    || node instanceof NewPostfixTextNode || node instanceof NewAliasNode) {
                nodeKinds.merge(node.getClass().getSimpleName(), 1, Integer::sum);
            } else {
                nodeKinds.merge("other:" + node.getClass().getSimpleName(), 1, Integer::sum);
            }
            if (node instanceof GeneralSelect.GeneralSubquery) {
                subqueries++;
                GeneralSelect inner = ((GeneralSelect.GeneralSubquery) node).getSelect();
                if (inner != null && inner.getWhereClause() != null) {
                    walk(inner.getWhereClause(), depth + 1);
                }
            }
            if (node instanceof NewBinaryOperatorNode) {
                NewBinaryOperatorNode<GeneralExpression> binary = (NewBinaryOperatorNode<GeneralExpression>) node;
                walk(binary.getLeft(), depth + 1);
                walk(binary.getRight(), depth + 1);
            } else if (node instanceof GeneralCast) {
                walk(((GeneralCast) node).getExpr(), depth + 1);
            } else if (node instanceof NewUnaryPrefixOperatorNode) {
                walk(((NewUnaryPrefixOperatorNode<GeneralExpression>) node).getExpr(), depth + 1);
            } else if (node instanceof NewUnaryPostfixOperatorNode) {
                walk(((NewUnaryPostfixOperatorNode<GeneralExpression>) node).getExpr(), depth + 1);
            } else if (node instanceof NewPostfixTextNode) {
                walk(((NewPostfixTextNode<GeneralExpression>) node).getExpr(), depth + 1);
            } else if (node instanceof NewAliasNode) {
                walk(((NewAliasNode<GeneralExpression>) node).getExpr(), depth + 1);
            } else if (node instanceof NewBetweenOperatorNode) {
                NewBetweenOperatorNode<GeneralExpression> between = (NewBetweenOperatorNode<GeneralExpression>) node;
                walk(between.getLeft(), depth + 1);
                walk(between.getRight(), depth + 1);
            } else if (node instanceof NewInOperatorNode) {
                NewInOperatorNode<GeneralExpression> in = (NewInOperatorNode<GeneralExpression>) node;
                walk(in.getLeft(), depth + 1);
                for (Node<GeneralExpression> right : in.getRight()) {
                    walk(right, depth + 1);
                }
            } else if (node instanceof NewCaseOperatorNode) {
                for (Node<GeneralExpression> expr : ((NewCaseOperatorNode<GeneralExpression>) node).getExpressions()) {
                    walk(expr, depth + 1);
                }
            } else if (node instanceof NewTernaryNode) {
                NewTernaryNode<GeneralExpression> ternary = (NewTernaryNode<GeneralExpression>) node;
                walk(ternary.getLeft(), depth + 1);
                walk(ternary.getRight(), depth + 1);
            }
        }
    }
}
