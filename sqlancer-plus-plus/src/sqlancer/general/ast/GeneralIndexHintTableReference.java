package sqlancer.general.ast;

import java.util.Objects;
import java.util.regex.Pattern;

import sqlancer.common.ast.newast.TableReferenceNode;
import sqlancer.general.GeneralSchema.GeneralTable;

/** A table reference pinned to a named CockroachDB index. */
public final class GeneralIndexHintTableReference extends TableReferenceNode<GeneralExpression, GeneralTable> {
    private static final Pattern SIMPLE_IDENTIFIER = Pattern.compile("[A-Za-z_][A-Za-z_0-9]*");

    private final String indexName;

    public GeneralIndexHintTableReference(GeneralTable table, String indexName) {
        super(Objects.requireNonNull(table));
        this.indexName = Objects.requireNonNull(indexName);
        if (!SIMPLE_IDENTIFIER.matcher(indexName).matches()) {
            throw new IllegalArgumentException("index name must be a simple identifier");
        }
    }

    public String getIndexName() {
        return indexName;
    }
}
