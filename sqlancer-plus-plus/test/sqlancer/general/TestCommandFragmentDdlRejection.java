package sqlancer.general;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.util.ArrayList;

import org.junit.jupiter.api.Test;

import sqlancer.general.gen.GeneralStatementGenerator;
import sqlancer.general.learner.GeneralFragments;

/**
 * The COMMAND fragment pool must keep rejecting schema-mutating DDL: a learned
 * RENAME TABLE evaded the CREATE/DROP/ALTER deny list and desynced the in-memory
 * schema from the database until the oracle aborted whole runs.
 */
public class TestCommandFragmentDdlRejection {

    private static GeneralFragments commandFragments() throws Exception {
        Field field = GeneralStatementGenerator.class.getDeclaredField("fragments");
        field.setAccessible(true);
        return (GeneralFragments) field.get(null);
    }

    @Test
    public void renameCommandFragmentIsRejected() throws Exception {
        GeneralFragments fragments = commandFragments();
        assertThrows(IllegalArgumentException.class,
                () -> fragments.addFragment("99", "RENAME TABLE %s TO test_table_renamed", new ArrayList<>()));
    }

    @Test
    public void benignMaintenanceCommandIsAccepted() throws Exception {
        GeneralFragments fragments = commandFragments();
        try {
            fragments.addFragment("99", "VACUUM", new ArrayList<>());
            assertTrue(fragments.getFragments().get("99").stream()
                    .anyMatch(choice -> choice.getFragmentName().contains("VACUUM")));
        } finally {
            fragments.getFragments().remove("99");
        }
    }
}
