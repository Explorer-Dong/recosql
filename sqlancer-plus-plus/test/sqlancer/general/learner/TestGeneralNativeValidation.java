package sqlancer.general.learner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

import sqlancer.MainOptions;
import sqlancer.general.GeneralLearningManager.SQLFeature;
import sqlancer.general.GeneralOptions;
import sqlancer.general.GeneralOptions.GeneralDatabaseEngineFactory;
import sqlancer.general.GeneralProvider.GeneralGlobalState;

public class TestGeneralNativeValidation {

    private static final class ValidationState extends GeneralGlobalState {
        private final boolean validationResult;
        private int validationCalls;
        private String validationError = "";
        private String validationFailedQuery = "";

        private ValidationState(boolean validationResult) {
            this.validationResult = validationResult;
        }

        @Override
        public boolean checkIfQueriesAreValid(GeneralGlobalState globalState, List<String> queries,
                String databaseName) {
            validationCalls++;
            validationFailedQuery = queries.isEmpty() ? "" : queries.get(0);
            return validationResult;
        }

        @Override
        public String getLastValidationErrorMessage() {
            return validationError;
        }

        @Override
        public String getLastValidationFailedQuery() {
            return validationFailedQuery;
        }
    }

    private static class TestFragments extends GeneralFragments {

        @Override
        public String getConfigName() {
            return "test.txt";
        }

        @Override
        public String getStatementType() {
            return "TEST";
        }

        @Override
        public SQLFeature getFeature() {
            return SQLFeature.CLAUSE;
        }

        @Override
        public String genLearnStatement(GeneralGlobalState globalState) {
            return "";
        }

        @Override
        public List<String> genValStatements(GeneralGlobalState globalState, String key, String choice,
                String databaseName) {
            return List.of("SELECT " + choice);
        }
    }

    private static final class FunctionFragments extends GeneralFragments {

        @Override
        public String getConfigName() {
            return "functions.txt";
        }

        @Override
        public String getStatementType() {
            return "FUNCTION";
        }

        @Override
        public SQLFeature getFeature() {
            return SQLFeature.FUNCTION;
        }

        @Override
        public String genLearnStatement(GeneralGlobalState globalState) {
            return "SELECT {0}();";
        }

        @Override
        public List<String> genValStatements(GeneralGlobalState globalState, String key, String choice,
                String databaseName) {
            return List.of("SELECT " + choice + "();");
        }
    }

    private static final class NoValidationSqlFragments extends TestFragments {
        @Override
        public List<String> genValStatements(GeneralGlobalState globalState, String key, String choice,
                String databaseName) {
            return List.of();
        }
    }

    @Test
    public void testInvalidNewFragmentIsRemoved() {
        TestFragments fragments = new TestFragments();
        fragments.addFragment("0", "invalid", List.of());
        ValidationState state = new ValidationState(false);

        fragments.validateNewFragments(state);

        assertEquals(1, state.validationCalls);
        assertEquals(List.of(), fragments.getFragments().get("0"));
    }

    @Test
    public void testNewFragmentWithoutValidationSqlIsRemoved() {
        NoValidationSqlFragments fragments = new NoValidationSqlFragments();
        fragments.addFragment("0", "unvalidated", List.of());
        ValidationState state = new ValidationState(true);

        fragments.validateNewFragments(state);

        assertEquals(0, state.validationCalls);
        assertEquals(List.of(), fragments.getFragments().get("0"));
    }

    @Test
    public void testValidationOnlyCoversCurrentLearningBatch() {
        TestFragments fragments = new TestFragments();
        fragments.addFragment("0", "existing", List.of());
        fragments.beginLearningBatch();
        fragments.addFragment("0", "candidate", List.of());
        ValidationState state = new ValidationState(false);

        fragments.validateNewFragments(state);

        assertEquals(1, state.validationCalls);
        assertEquals(1, fragments.getFragments().get("0").size());
        assertEquals("existing", fragments.getFragments().get("0").get(0).getFragmentName());
    }

    @Test
    public void testSupportedNewFragmentIsRetained() {
        TestFragments fragments = new TestFragments();
        fragments.addFragment("0", "supported", List.of());
        ValidationState state = new ValidationState(true);

        fragments.validateNewFragments(state);

        assertEquals(1, state.validationCalls);
        assertEquals(1, fragments.getFragments().get("0").size());
    }

    @Test
    public void testRepairAdviceIsRecordedWhenEnabled() {
        TestFragments fragments = new TestFragments();
        fragments.addFragment("0", "DATE", List.of());
        ValidationState state = new ValidationState(false);
        state.validationError = "ERROR: Type `date` does not support storage Where: io.crate.Foo";
        GeneralOptions options = new GeneralOptions();
        options.databaseEngine = GeneralDatabaseEngineFactory.DUCKDB;
        options.enableFragmentRepair = true;
        options.enableRepairAdvice = true;
        state.setDbmsSpecificOptions(options);
        state.setMainOptions(new MainOptions());
        GeneralFragments.clearValidationRepairFeedbackForTests();

        fragments.validateNewFragments(state);

        String hints = GeneralFragments.getRepairHints(state, fragments);
        assertTrue(hints.contains("advice=do not generate this datatype"));
        assertTrue(hints.contains("class=TYPE_UNSUPPORTED"));
        assertTrue(hints.contains("constraint=unsupported_type=date"));
        GeneralFragments.clearValidationRepairFeedbackForTests();
    }

    @Test
    public void testSketchUnsupportedIsNotAddedToRepairHints() {
        TestFragments fragments = new TestFragments();
        fragments.currentSketch = "CREATE INDEX TEST_TABLEi0 ON TEST_TABLE USING {0}";
        fragments.addFragment("0", "USING plain", List.of());
        ValidationState state = new ValidationState(false);
        state.validationError = "ERROR: line 1:8: no viable alternative at input 'CREATE INDEX'";
        GeneralOptions options = new GeneralOptions();
        options.databaseEngine = GeneralDatabaseEngineFactory.DUCKDB;
        options.enableFragmentRepair = true;
        options.enableRepairAdvice = true;
        state.setDbmsSpecificOptions(options);
        state.setMainOptions(new MainOptions());
        GeneralFragments.clearValidationRepairFeedbackForTests();

        fragments.validateNewFragments(state);

        assertEquals("", GeneralFragments.getRepairHints(state, fragments));
        GeneralFragments.clearValidationRepairFeedbackForTests();
    }

    @Test
    public void testContractSummaryLearnsSignatureFailureWithoutPostFilter() {
        FunctionFragments fragments = new FunctionFragments();
        fragments.addFragment("0", "LOG10", List.of());
        ValidationState state = new ValidationState(false);
        state.validationError = "ERROR: Unknown function: log10()";
        GeneralOptions options = new GeneralOptions();
        options.databaseEngine = GeneralDatabaseEngineFactory.DUCKDB;
        options.enableFragmentRepair = true;
        options.enableRepairAdvice = true;
        options.enableContractSummary = true;
        state.setDbmsSpecificOptions(options);
        state.setMainOptions(new MainOptions());
        GeneralFragments.clearValidationRepairFeedbackForTests();

        fragments.validateNewFragments(state);

        String summary = GeneralFragments.getContractSummary(state);
        assertTrue(summary.contains("known_missing_functions: log10"));
        assertFalse(summary.contains("known_rejected_function_arities"));
        GeneralFragments.clearValidationRepairFeedbackForTests();
    }

    @Test
    public void testValidationUsesTargetJdbcDriver() {
        GeneralGlobalState state = new GeneralGlobalState();
        GeneralOptions options = new GeneralOptions();
        options.databaseEngine = GeneralDatabaseEngineFactory.DUCKDB;
        state.setDbmsSpecificOptions(options);
        state.setMainOptions(new MainOptions());

        assertTrue(state.checkIfQueriesAreValid(state, List.of("SELECT 1"), "TEST_FEATURE"));
        assertFalse(state.checkIfQueriesAreValid(state, List.of("THIS IS NOT SQL"), "TEST_FEATURE"));
    }
}
