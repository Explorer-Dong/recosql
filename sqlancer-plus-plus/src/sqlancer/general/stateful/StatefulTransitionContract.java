package sqlancer.general.stateful;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Typed, finite representation of the frozen SC-03 transition contract. Loading is pinned to the checked-in
 * proposal's SHA-256 so a changed candidate cannot silently become a production replay input.
 */
public final class StatefulTransitionContract {

    public static final String CANDIDATE_ID = "SC-03-CREATE-BTREE-DML-TLP-v1";
    public static final String CANDIDATE_SHA256 = "33123da7606b6ac56446171c29a0f10bd5c1c038f7db9d8c08ed71ad1f5be39f";
    public static final String TABLE_NAME = "target";
    public static final String INDEX_NAME = "t_v_k_idx";

    public enum DmlVariant {
        UPDATE_INDEXED_KEY,
        DELETE_INDEX_ENTRY;

        public static DmlVariant parse(String text) {
            String normalized = text.trim().toUpperCase(Locale.ROOT);
            if (normalized.equals("UPDATE") || normalized.equals("UPDATE_INDEXED_KEY")) {
                return UPDATE_INDEXED_KEY;
            }
            if (normalized.equals("DELETE") || normalized.equals("DELETE_INDEX_ENTRY")) {
                return DELETE_INDEX_ENTRY;
            }
            throw new IllegalArgumentException("DML variant must be update or delete: " + text);
        }
    }

    public static final class Row {
        public final int key;
        public final Integer value;

        Row(int key, Integer value) {
            this.key = key;
            this.value = value;
        }

        @Override
        public boolean equals(Object obj) {
            if (!(obj instanceof Row)) {
                return false;
            }
            Row other = (Row) obj;
            return key == other.key && Objects.equals(value, other.value);
        }

        @Override
        public int hashCode() {
            return Objects.hash(key, value);
        }

        @Override
        public String toString() {
            return "[" + key + ", " + (value == null ? "NULL" : value) + "]";
        }
    }

    public static final class StateMapping {
        public final String seedId;
        public final int threshold;
        public final List<Row> initialRows;
        public final int updateKey;
        public final int updateOldValue;
        public final List<Integer> updateNewValues;
        public final int deleteKey;
        public final int deleteValue;
        public final int retainedTrueControlKey;

        private StateMapping(String seedId, int threshold, List<Row> initialRows, int updateKey,
                int updateOldValue, List<Integer> updateNewValues, int deleteKey, int deleteValue,
                int retainedTrueControlKey) {
            this.seedId = seedId;
            this.threshold = threshold;
            this.initialRows = Collections.unmodifiableList(new ArrayList<>(initialRows));
            this.updateKey = updateKey;
            this.updateOldValue = updateOldValue;
            this.updateNewValues = Collections.unmodifiableList(new ArrayList<>(updateNewValues));
            this.deleteKey = deleteKey;
            this.deleteValue = deleteValue;
            this.retainedTrueControlKey = retainedTrueControlKey;
        }

        public int deterministicUpdateValue() {
            return updateNewValues.get(0);
        }

        public List<Row> rowsAfter(DmlVariant variant) {
            List<Row> rows = new ArrayList<>();
            for (Row row : initialRows) {
                if (variant == DmlVariant.UPDATE_INDEXED_KEY && row.key == updateKey) {
                    rows.add(new Row(row.key, deterministicUpdateValue()));
                } else if (variant == DmlVariant.DELETE_INDEX_ENTRY && row.key == deleteKey) {
                    continue;
                } else {
                    rows.add(row);
                }
            }
            return Collections.unmodifiableList(rows);
        }

        public List<Row> expectedReturningRow(DmlVariant variant) {
            if (variant == DmlVariant.UPDATE_INDEXED_KEY) {
                return List.of(new Row(updateKey, deterministicUpdateValue()));
            }
            return List.of(new Row(deleteKey, deleteValue));
        }
    }

    private final Map<String, StateMapping> states;

    private StatefulTransitionContract(Map<String, StateMapping> states) {
        this.states = Collections.unmodifiableMap(new LinkedHashMap<>(states));
    }

    public Map<String, StateMapping> states() {
        return states;
    }

    public StateMapping requireState(String stateId) {
        StateMapping state = states.get(stateId);
        if (state == null) {
            throw new IllegalArgumentException("unknown SC-03 state: " + stateId);
        }
        return state;
    }

    public static StatefulTransitionContract load(Path candidatePath) throws IOException {
        byte[] bytes = Files.readAllBytes(candidatePath);
        String actualHash = sha256(bytes);
        if (!CANDIDATE_SHA256.equals(actualHash)) {
            throw new IOException("SC-03 candidate SHA-256 mismatch: expected " + CANDIDATE_SHA256 + ", got "
                    + actualHash);
        }
        return parseCandidate(new String(bytes, StandardCharsets.UTF_8));
    }

    static StatefulTransitionContract parseCandidate(String source) throws IOException {
        try {
            JSONObject root = new JSONObject(source);
            JSONArray candidates = root.getJSONArray("candidates");
            JSONObject candidate = null;
            for (int i = 0; i < candidates.length(); i++) {
                JSONObject item = candidates.getJSONObject(i);
                if (CANDIDATE_ID.equals(item.optString("id"))) {
                    if (candidate != null) {
                        throw new IllegalArgumentException("duplicate SC-03 candidate");
                    }
                    candidate = item;
                }
            }
            if (candidate == null) {
                throw new IllegalArgumentException("frozen SC-03 candidate is missing");
            }
            validateFixedContract(candidate);
            Map<String, StateMapping> states = new LinkedHashMap<>();
            JSONArray mappings = candidate.getJSONArray("independent_seed_state_mappings");
            for (int i = 0; i < mappings.length(); i++) {
                StateMapping mapping = parseState(mappings.getJSONObject(i), candidate);
                if (states.put(mapping.seedId, mapping) != null) {
                    throw new IllegalArgumentException("duplicate state mapping: " + mapping.seedId);
                }
            }
            if (states.size() != 3) {
                throw new IllegalArgumentException("SC-03 requires exactly three independent seed mappings");
            }
            return new StatefulTransitionContract(states);
        } catch (RuntimeException e) {
            throw new IOException("invalid frozen SC-03 transition contract: " + e.getMessage(), e);
        }
    }

    private static void validateFixedContract(JSONObject candidate) {
        require(CANDIDATE_ID.equals(candidate.getString("id")), "candidate id mismatch");
        require("proposed_unqualified".equals(candidate.getString("status")), "candidate status mismatch");
        require("CockroachDB".equals(candidate.getString("dbms")), "candidate DBMS mismatch");
        JSONObject oracle = candidate.getJSONObject("oracle");
        require("WHERE/TLP".equals(oracle.getString("name")), "SC-03 must retain the WHERE/TLP oracle");
        require(oracle.getBoolean("uses_repository_implementation"), "SC-03 must use the repository oracle");
        require(oracle.getString("predicate_ast").equals("GT(Column(target.v), Parameter(threshold:INT))"),
                "predicate shape mismatch");
        require(oracle.getJSONArray("partitions").toString().equals("[\"P\",\"NOT(P)\",\"P IS NULL\"]"),
                "partition set mismatch");
        JSONObject schema = candidate.getJSONObject("schema");
        require("target".equals(schema.getString("relation_role")), "target relation mismatch");
        JSONArray columns = schema.getJSONArray("columns");
        require(columns.length() == 2, "SC-03 requires exactly two columns");
        require("k".equals(columns.getJSONObject(0).getString("name"))
                && "INT".equals(columns.getJSONObject(0).getString("sql_type"))
                && !columns.getJSONObject(0).getBoolean("nullable")
                && columns.getJSONObject(0).getBoolean("primary_key"), "key column contract mismatch");
        require("v".equals(columns.getJSONObject(1).getString("name"))
                && "INT".equals(columns.getJSONObject(1).getString("sql_type"))
                && columns.getJSONObject(1).getBoolean("nullable")
                && !columns.getJSONObject(1).getBoolean("primary_key"), "indexed column contract mismatch");
        JSONObject index = schema.getJSONObject("index");
        require(INDEX_NAME.equals(index.getString("name")), "index name mismatch");
        require("ordinary_btree".equals(index.getString("kind")) && !index.getBoolean("unique")
                && !index.getBoolean("partial") && !index.getBoolean("inverted") && index.getBoolean("visible"),
                "index kind or visibility mismatch");
        require(index.getJSONArray("key_columns_in_order").toString().equals("[\"v\",\"k\"]"),
                "index key order mismatch");
        JSONObject finite = candidate.getJSONObject("finite_domains");
        require(finite.getInt("max_rows") == 6 && finite.getInt("max_secondary_indexes") == 1,
                "finite contract bounds mismatch");
        require(finite.getJSONArray("dml_variant").toString()
                .equals("[\"UPDATE_INDEXED_KEY\",\"DELETE_INDEX_ENTRY\"]"), "DML variant set mismatch");
        JSONObject consumer = candidate.getJSONObject("consumer");
        require(consumer.getInt("query_count") == 4 && consumer.getInt("checks_per_state") == 1,
                "consumer must preserve the four-query WHERE/TLP form");
        require(consumer.getBoolean("index_binding_required_in_all_four_query_arms"),
                "all query arms must keep the forced index");
    }

    private static StateMapping parseState(JSONObject json, JSONObject candidate) {
        String seedId = json.getString("seed_id");
        int threshold = json.getInt("threshold");
        require(threshold == 0 || threshold == 1, seedId + ": threshold outside the finite domain");
        List<Row> rows = parseRows(json.getJSONArray("initial_rows"));
        require(!rows.isEmpty() && rows.size() <= candidate.getJSONObject("finite_domains").getInt("max_rows"),
                seedId + ": row count outside the finite bound");
        Set<Integer> keys = new HashSet<>();
        for (Row row : rows) {
            require(keys.add(row.key), seedId + ": duplicate primary key");
        }

        JSONObject update = json.getJSONObject("update_variant");
        int updateKey = update.getInt("target_k");
        int oldValue = update.getInt("old_v");
        Row updateRow = requireRow(rows, updateKey, seedId + ": update target missing");
        require(updateRow.value != null && updateRow.value == oldValue && oldValue <= threshold,
                seedId + ": update target does not cross from FALSE to TRUE");
        List<Integer> newValues = parseIntegers(update.getJSONArray("new_v_domain"));
        require(!newValues.isEmpty(), seedId + ": update domain is empty");
        Set<Integer> declaredNewValues = integerSet(candidate.getJSONObject("finite_domains")
                .getJSONArray("new_v_for_update"));
        for (int value : newValues) {
            require(declaredNewValues.contains(value) && value > threshold,
                    seedId + ": update value outside the declared TRUE domain");
        }

        JSONObject delete = json.getJSONObject("delete_variant");
        int deleteKey = delete.getInt("target_k");
        int deleteValue = delete.getInt("target_v");
        Row deleteRow = requireRow(rows, deleteKey, seedId + ": delete target missing");
        require(deleteRow.value != null && deleteRow.value == deleteValue && deleteValue > threshold,
                seedId + ": delete target is not in TRUE");
        int retainedTrueKey = delete.getInt("retained_true_control_k");
        Row control = requireRow(rows, retainedTrueKey, seedId + ": retained TRUE control missing");
        require(control.value != null && control.value > threshold && control.key != deleteKey,
                seedId + ": retained TRUE control is invalid");

        verifyRoles(json.getJSONObject("partition_roles_before_dml"), rows, threshold, seedId);
        return new StateMapping(seedId, threshold, rows, updateKey, oldValue, newValues, deleteKey, deleteValue,
                retainedTrueKey);
    }

    private static void verifyRoles(JSONObject expected, List<Row> rows, int threshold, String seedId) {
        Map<String, Set<Integer>> actual = new HashMap<>();
        actual.put("true", new HashSet<>());
        actual.put("false", new HashSet<>());
        actual.put("unknown", new HashSet<>());
        for (Row row : rows) {
            if (row.value == null) {
                actual.get("unknown").add(row.key);
            } else if (row.value > threshold) {
                actual.get("true").add(row.key);
            } else {
                actual.get("false").add(row.key);
            }
        }
        for (String role : actual.keySet()) {
            Set<Integer> declared = integerSet(expected.getJSONArray(role));
            require(!declared.isEmpty(), seedId + ": empty pre-DML " + role + " role");
            require(declared.equals(actual.get(role)), seedId + ": frozen " + role + " role set differs from rows");
        }
    }

    private static List<Row> parseRows(JSONArray rows) {
        List<Row> parsed = new ArrayList<>();
        for (int i = 0; i < rows.length(); i++) {
            JSONArray pair = rows.getJSONArray(i);
            require(pair.length() == 2, "row must contain key and value");
            int key = exactInt(pair.get(0));
            Object rawValue = pair.get(1);
            Integer value = rawValue == JSONObject.NULL ? null : exactInt(rawValue);
            parsed.add(new Row(key, value));
        }
        return parsed;
    }

    private static List<Integer> parseIntegers(JSONArray values) {
        List<Integer> out = new ArrayList<>();
        for (int i = 0; i < values.length(); i++) {
            out.add(exactInt(values.get(i)));
        }
        return out;
    }

    private static Set<Integer> integerSet(JSONArray values) {
        return new HashSet<>(parseIntegers(values));
    }

    private static Row requireRow(List<Row> rows, int key, String message) {
        return rows.stream().filter(row -> row.key == key).findFirst()
                .orElseThrow(() -> new IllegalArgumentException(message));
    }

    private static int exactInt(Object value) {
        require(value instanceof Number, "finite contract value must be an integer");
        long longValue = ((Number) value).longValue();
        require(((Number) value).doubleValue() == longValue && longValue >= Integer.MIN_VALUE
                && longValue <= Integer.MAX_VALUE, "finite contract value is outside INT");
        return (int) longValue;
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new IllegalArgumentException(message);
        }
    }

    private static String sha256(byte[] bytes) throws IOException {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            StringBuilder out = new StringBuilder();
            for (byte b : digest) {
                out.append(String.format("%02x", b));
            }
            return out.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IOException("SHA-256 is unavailable", e);
        }
    }
}
