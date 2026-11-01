package sqlancer.general.stateful;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import sqlancer.general.GeneralOptions;

public class TestStatefulTransitionContract {

    @TempDir
    Path temporaryDirectory;

    @Test
    public void testFiniteMappingsAndBothDmlPostStates() throws IOException {
        StatefulTransitionContract contract = StatefulTransitionContract.parseCandidate(candidateJson().toString());
        assertEquals(3, contract.states().size());

        StatefulTransitionContract.StateMapping stateA = contract.requireState("state-A");
        assertEquals(1, stateA.deterministicUpdateValue());
        assertEquals(List.of(new StatefulTransitionContract.Row(1, null), new StatefulTransitionContract.Row(2, 1),
                new StatefulTransitionContract.Row(3, 2), new StatefulTransitionContract.Row(4, 3)),
                stateA.rowsAfter(StatefulTransitionContract.DmlVariant.UPDATE_INDEXED_KEY));
        assertEquals(List.of(new StatefulTransitionContract.Row(1, null), new StatefulTransitionContract.Row(2, 0),
                new StatefulTransitionContract.Row(4, 3)),
                stateA.rowsAfter(StatefulTransitionContract.DmlVariant.DELETE_INDEX_ENTRY));
    }

    @Test
    public void testFrozenCandidateFileLoadsWhenProvided() throws IOException {
        String candidatePath = System.getProperty("sc03.candidate");
        assumeTrue(candidatePath != null, "pass -Dsc03.candidate to validate the workspace's frozen artifact");
        StatefulTransitionContract contract = StatefulTransitionContract.load(Path.of(candidatePath));
        assertEquals(3, contract.states().size());
        assertEquals(6, contract.states().size() * StatefulTransitionContract.DmlVariant.values().length);
    }

    @Test
    public void testRejectsInconsistentPreDmlRolePartition() {
        JSONObject candidate = candidateJson();
        candidate.getJSONArray("candidates").getJSONObject(0).getJSONArray("independent_seed_state_mappings")
                .getJSONObject(0).getJSONObject("partition_roles_before_dml").getJSONArray("true").put(99);

        IOException error = assertThrows(IOException.class,
                () -> StatefulTransitionContract.parseCandidate(candidate.toString()));
        assertTrue(error.getMessage().contains("true role set"));
    }

    @Test
    public void testFileLoaderRejectsChangedCandidateBytes(@TempDir Path tempDir) throws IOException {
        Path changed = tempDir.resolve("candidate.json");
        Files.writeString(changed, candidateJson().toString());

        IOException error = assertThrows(IOException.class, () -> StatefulTransitionContract.load(changed));
        assertTrue(error.getMessage().contains("SHA-256 mismatch"));
    }

    @Test
    public void testStatefulModeIsOptIn() {
        GeneralOptions options = new GeneralOptions();
        assertFalse(options.isStatefulContractEnabled());
        options.statefulContractFile = "frozen-candidates.json";
        assertTrue(options.isStatefulContractEnabled());
    }

    private static JSONObject candidateJson() {
        JSONObject candidate = new JSONObject();
        candidate.put("id", StatefulTransitionContract.CANDIDATE_ID);
        candidate.put("status", "proposed_unqualified");
        candidate.put("dbms", "CockroachDB");
        candidate.put("oracle", new JSONObject().put("name", "WHERE/TLP")
                .put("uses_repository_implementation", true)
                .put("predicate_ast", "GT(Column(target.v), Parameter(threshold:INT))")
                .put("partitions", new JSONArray(List.of("P", "NOT(P)", "P IS NULL"))));
        JSONObject index = new JSONObject().put("name", StatefulTransitionContract.INDEX_NAME)
                .put("kind", "ordinary_btree").put("unique", false).put("partial", false)
                .put("inverted", false).put("visible", true).put("key_columns_in_order", new JSONArray(List.of("v", "k")));
        candidate.put("schema", new JSONObject().put("relation_role", "target")
                .put("columns", new JSONArray().put(new JSONObject().put("name", "k").put("sql_type", "INT")
                        .put("nullable", false).put("primary_key", true))
                        .put(new JSONObject().put("name", "v").put("sql_type", "INT").put("nullable", true)
                                .put("primary_key", false)))
                .put("index", index));
        candidate.put("finite_domains", new JSONObject().put("max_rows", 6).put("max_secondary_indexes", 1)
                .put("dml_variant", new JSONArray(List.of("UPDATE_INDEXED_KEY", "DELETE_INDEX_ENTRY")))
                .put("new_v_for_update", new JSONArray(List.of(1, 2, 3, 4))));
        candidate.put("consumer", new JSONObject().put("query_count", 4).put("checks_per_state", 1)
                .put("index_binding_required_in_all_four_query_arms", true));

        JSONArray mappings = new JSONArray();
        mappings.put(mapping("state-A", 0, rows(new int[] { 1, 2, 3, 4 }, new Integer[] { null, 0, 2, 3 }), 2, 0,
                1, 3, 2, 4));
        mappings.put(mapping("state-B", 1, rows(new int[] { 1, 2, 3, 4, 5 }, new Integer[] { 0, 1, 2, null, 3 }),
                2, 1, 2, 3, 2, 5));
        mappings.put(mapping("state-C", 0, rows(new int[] { 1, 2, 3, 4 }, new Integer[] { null, -1, 4, 2 }), 2,
                -1, 1, 3, 4, 4));
        candidate.put("independent_seed_state_mappings", mappings);
        return new JSONObject().put("candidates", new JSONArray().put(candidate));
    }

    private static JSONObject mapping(String id, int threshold, JSONArray rows, int updateKey, int oldValue,
            int newValue, int deleteKey, int deleteValue, int retainedKey) {
        JSONArray trueKeys = new JSONArray();
        JSONArray falseKeys = new JSONArray();
        JSONArray unknownKeys = new JSONArray();
        for (int i = 0; i < rows.length(); i++) {
            JSONArray row = rows.getJSONArray(i);
            int key = row.getInt(0);
            if (row.isNull(1)) {
                unknownKeys.put(key);
            } else if (row.getInt(1) > threshold) {
                trueKeys.put(key);
            } else {
                falseKeys.put(key);
            }
        }
        return new JSONObject().put("seed_id", id).put("threshold", threshold).put("initial_rows", rows)
                .put("update_variant", new JSONObject().put("target_k", updateKey).put("old_v", oldValue)
                        .put("new_v_domain", new JSONArray().put(newValue)))
                .put("delete_variant", new JSONObject().put("target_k", deleteKey).put("target_v", deleteValue)
                        .put("retained_true_control_k", retainedKey))
                .put("partition_roles_before_dml", new JSONObject().put("true", trueKeys).put("false", falseKeys)
                        .put("unknown", unknownKeys));
    }

    private static JSONArray rows(int[] keys, Integer[] values) {
        JSONArray rows = new JSONArray();
        for (int i = 0; i < keys.length; i++) {
            rows.put(new JSONArray().put(keys[i]).put(values[i] == null ? JSONObject.NULL : values[i]));
        }
        return rows;
    }
}
