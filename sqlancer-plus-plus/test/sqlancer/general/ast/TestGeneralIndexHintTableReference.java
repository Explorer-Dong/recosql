package sqlancer.general.ast;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;

import org.junit.jupiter.api.Test;

import sqlancer.common.ast.newast.TableReferenceNode;
import sqlancer.general.GeneralSchema.GeneralTable;
import sqlancer.general.GeneralToStringVisitor;

public class TestGeneralIndexHintTableReference {

    @Test
    public void rendersTypedIndexAccessWithoutChangingPlainTableReferences() {
        GeneralTable table = new GeneralTable("t", List.of(), false);
        assertEquals("t", GeneralToStringVisitor.asString(new TableReferenceNode<>(table)));
        assertEquals("t@idx_v_k", GeneralToStringVisitor.asString(new GeneralIndexHintTableReference(table, "idx_v_k")));
    }

    @Test
    public void rejectsSqlTextInTheIndexName() {
        GeneralTable table = new GeneralTable("t", List.of(), false);
        assertThrows(IllegalArgumentException.class,
                () -> new GeneralIndexHintTableReference(table, "idx_v_k WHERE TRUE"));
    }
}
