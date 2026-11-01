package sqlancer.general.learner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.StringReader;
import java.util.List;

import org.junit.jupiter.api.Test;

import sqlancer.MainOptions;
import sqlancer.general.GeneralLearningManager.SQLFeature;
import sqlancer.general.GeneralOptions;
import sqlancer.general.GeneralOptions.GeneralDatabaseEngineFactory;
import sqlancer.general.GeneralProvider.GeneralGlobalState;

public class TestGeneralTemplateLearner {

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
            return SQLFeature.COMMAND;
        }

        @Override
        public String genLearnStatement(GeneralGlobalState globalState) {
            return "";
        }

        @Override
        public List<String> genValStatements(GeneralGlobalState globalState, String key, String choice,
                String databaseName) {
            return List.of();
        }
    }

    private static class FunctionFragments extends TestFragments {

        @Override
        public String getStatementType() {
            return "FUNCTION";
        }
    }

    private static GeneralGlobalState createDuckDBState() {
        GeneralGlobalState state = new GeneralGlobalState();
        GeneralOptions options = new GeneralOptions();
        options.databaseEngine = GeneralDatabaseEngineFactory.DUCKDB;
        state.setDbmsSpecificOptions(options);
        state.setMainOptions(new MainOptions());
        return state;
    }

    private static GeneralGlobalState createTriageDuckDBState() {
        GeneralGlobalState state = createDuckDBState();
        state.getDbmsSpecificOptions().enableSketchTriage = true;
        return state;
    }

    @Test
    public void testProcessKeepsRowsAndNormalizesCommaCsv() {
        GeneralTemplateLearner learner = new GeneralTemplateLearner(new GeneralGlobalState(), SQLFeature.COMMAND, "",
                "", "", "");

        String processed = learner.process("0,ANALYZE\n1;VACUUM TEST_TABLE\n");

        assertEquals("0;ANALYZE\n1;VACUUM TEST_TABLE\n", processed);
    }

    @Test
    public void testProcessSkipsMarkdownFencesAndHeaders() {
        GeneralTemplateLearner learner = new GeneralTemplateLearner(new GeneralGlobalState(), SQLFeature.COMMAND, "",
                "", "", "");

        String processed = learner.process("```csv\nhole_id;fragment\n0;ANALYZE\n```\n");

        assertEquals("0;ANALYZE\n", processed);
    }

    @Test
    public void testPercentLiteralsSurviveFragmentFormatting() {
        TestFragments fragments = new TestFragments();

        fragments.loadFragmentsFromCSV(new StringReader("2;SET date_format='%d/%m/%Y'\n"), new GeneralGlobalState(),
                false);

        assertEquals("SET date_format='%d/%m/%Y'", fragments.getFragments().get("2").get(0).getFragmentName());
    }

    @Test
    public void testRandomExpressionFallsBackWhenSchemaIsEmpty() {
        TestFragments fragments = new TestFragments();
        TestFragments.GeneralFragmentChoice choice = fragments.new GeneralFragmentChoice("%s",
                List.of(GeneralFragments.GeneralFragmentVariable.RANDOM_EXPRESSION), "0");

        assertEquals("NULL", choice.toString(new GeneralGlobalState()));
    }

    @Test
    public void testRepairHintsAreAddedToPrompt() {
        GeneralTemplateLearner learner = new GeneralTemplateLearner(createDuckDBState(), SQLFeature.COMMAND,
                "SELECT {0}", "", "", "overview");
        learner.setRepairHints("Previously rejected fragments\n- fragment=BAD error=syntax error\n");

        String prompt = learner.buildUserPrompt("reference");

        assertTrue(prompt.contains("Validation feedback:"));
        assertTrue(prompt.contains("fragment=BAD"));
    }

    @Test
    public void testContractSummaryIsAddedToPrompt() {
        GeneralTemplateLearner learner = new GeneralTemplateLearner(createDuckDBState(), SQLFeature.FUNCTION,
                "SELECT {0}();", "", "", "overview");
        learner.setContractSummary("known_missing_functions: ifnull, to_date\n");

        String prompt = learner.buildUserPrompt("reference");

        assertTrue(prompt.contains("Dialect contract summary:"));
        assertTrue(prompt.contains("known_missing_functions: ifnull, to_date"));
    }

    @Test
    public void testRepairHintsReachNextRoundOfSameFragmentClass() {
        // feedback recorded while learning FUNCTION fragments for one topic must be
        // retrievable when the same fragment class is learned again under another topic
        GeneralGlobalState state = createDuckDBState();
        GeneralFragments.clearValidationRepairFeedbackForTests();
        GeneralFragments.addValidationRepairFeedbackForTests(state, "FUNCTION", "overview",
                "fragmentType=FUNCTION key=0 fragment=CURRENT_TIME error=not a scalar function");

        String hints = GeneralFragments.getRepairHints(state, new FunctionFragments());

        assertTrue(hints.contains("CURRENT_TIME"));
        assertTrue(hints.contains("fragment class"));
        GeneralFragments.clearValidationRepairFeedbackForTests();
    }

    @Test
    public void testRepairPoolKeepsEarlyFailureAfterBurstOfNewOnes() {
        // a burst of later failures must not evict an earlier distinct rejection:
        // the LLM still needs to see it to avoid regurgitating the fragment
        GeneralGlobalState state = createDuckDBState();
        GeneralFragments.clearValidationRepairFeedbackForTests();
        GeneralFragments.addValidationRepairFeedbackForTests(state, "FUNCTION", "overview",
                "fragmentType=FUNCTION key=0 fragment=CURRENT_TIME error=not a scalar function");
        for (int i = 0; i < 15; i++) {
            GeneralFragments.addValidationRepairFeedbackForTests(state, "FUNCTION", "overview",
                    String.format("fragmentType=FUNCTION key=0 fragment=FILLER_%d error=error %d", i, i));
        }

        String hints = GeneralFragments.getRepairHints(state, new FunctionFragments());

        assertTrue(hints.contains("CURRENT_TIME"));
        GeneralFragments.clearValidationRepairFeedbackForTests();
    }

    @Test
    public void testSketchHeadFailureClassification() {
        // CrateDB rejects the standalone CREATE INDEX sketch head in the parser
        assertTrue(GeneralFragments.isSketchHeadFailure("CREATE INDEX TEST_TABLE ON TEST_TABLE USING {0}",
                "ERROR: line 1:8: no viable alternative at input 'CREATE INDEX'"));
        // a fragment-level parse error quotes the hole content, not the sketch head
        assertFalse(GeneralFragments.isSketchHeadFailure("SELECT {0}(NULL);",
                "Parser Error: syntax error at or near \"NULL\""));
        // catalog/binder errors are fragment-level even when they mention the head
        assertFalse(GeneralFragments.isSketchHeadFailure("CREATE TABLE TEST_FEATURE (c0 {0});",
                "Catalog Error: Type with name POINT does not exist!"));
        // a bad fragment right after the head makes the parser quote a region that extends
        // past the head ("CREATE IF" from fragment "IF NOT EXISTS") — repairable, not sketch-level
        assertFalse(GeneralFragments.isSketchHeadFailure("CREATE TABLE TEST_FEATURE (c0 INTEGER {0});",
                "ERROR: line 1:8: no viable alternative at input 'CREATE IF'"));
        // semantic DDL errors must not be treated as parser rejections of the head
        assertFalse(GeneralFragments.isSketchHeadFailure("CREATE TABLE TEST_FEATURE (c0 {0});",
                "ERROR: Relation 'crate.test_feature' already exists."));
    }

    @Test
    public void testSketchAbandonedAfterTwoFullyRejectedRounds() {
        GeneralGlobalState state = createTriageDuckDBState();
        GeneralFragments.clearValidationRepairFeedbackForTests();
        String bucket = state.getDbmsNameForLearning() + "|CREATE_INDEX";
        TestFragments fragments = new TestFragments() {
            @Override
            public String getStatementType() {
                return "CREATE_INDEX";
            }
        };

        // a mixed round with any supported fragment resets the streak before the threshold
        GeneralFragments.updateSketchTriage(bucket, 10, 9, 5);
        GeneralFragments.updateSketchTriage(bucket, 12, 12, 12);
        assertFalse(fragments.isSketchAbandoned(state));

        // the second fully rejected sketch-head round abandons the class
        GeneralFragments.updateSketchTriage(bucket, 18, 18, 18);
        assertTrue(fragments.isSketchAbandoned(state));

        // sketch incompatibility is deterministic within a run: abandonment is permanent
        GeneralFragments.updateSketchTriage(bucket, 10, 0, 0);
        assertTrue(fragments.isSketchAbandoned(state));
        GeneralFragments.clearValidationRepairFeedbackForTests();
    }

    @Test
    public void testValidationErrorSummaryRemovesStackTrace() {
        String error = "ERROR: Type `date` does not support storage Where: io.crate.Foo\n"
                + "io.crate.Stack.frame(Stack.java:1)";

        assertEquals("ERROR: Type `date` does not support storage",
                GeneralFragments.summarizeValidationError(error));
    }

    @Test
    public void testRepairAdviceForDatatypeStorageError() {
        String advice = GeneralFragments
                .deriveRepairAdvice("ERROR: Type `date` does not support storage Where: io.crate.Foo");

        assertTrue(advice.contains("do not generate this datatype"));
    }

    @Test
    public void testFailureClassForSketchUnsupported() {
        String sketch = "CREATE INDEX TEST_TABLE ON TEST_TABLE USING {0}";
        String error = "ERROR: line 1:8: no viable alternative at input 'CREATE INDEX'";

        assertEquals("SKETCH_UNSUPPORTED", GeneralFragments.classifyValidationFailure(sketch, error));
        assertTrue(GeneralFragments.extractRepairConstraint(sketch, error).contains("unsupported_sketch_head=CREATE INDEX"));
    }

    @Test
    public void testRepairAdviceForFunctionSignatureError() {
        String advice = GeneralFragments.deriveRepairAdvice(
                "ERROR: Invalid arguments in: replace(NULL, NULL). Valid types: (text, text, text)");

        assertTrue(advice.contains("arity"));
        assertTrue(GeneralFragments.extractRepairConstraint("", "ERROR: Invalid arguments in: replace(NULL, NULL). "
                + "Valid types: (text, text, text)").contains("valid_signatures=(text, text, text)"));
    }

    @Test
    public void testRepairAdviceForCastError() {
        String advice = GeneralFragments
                .deriveRepairAdvice("ERROR: Cannot cast `abc` of type `text` to type `integer`");

        assertTrue(advice.contains("target column type"));
        assertEquals("target_type=integer",
                GeneralFragments.extractRepairConstraint("", "ERROR: Cannot cast `abc` of type `text` to type `integer`"));
    }

    @Test
    public void testFailureClassAndConstraintForRangeLimit() {
        String error = "ERROR: number_of_shards must be <= 1024";

        assertEquals("RANGE_LIMIT", GeneralFragments.classifyValidationFailure("", error));
        assertEquals("number_of_shards<=1024", GeneralFragments.extractRepairConstraint("", error));
    }

    @Test
    public void testConstraintForCrateSettingRangeLimit() {
        String error = "ERROR: Failed to parse value [1831944012] for setting [number_of_shards] must be <= 1024";

        assertEquals("RANGE_LIMIT", GeneralFragments.classifyValidationFailure("", error));
        assertEquals("number_of_shards<=1024", GeneralFragments.extractRepairConstraint("", error));
    }

    @Test
    public void testFailureClassForClausePlacementConstraint() {
        String error = "ERROR: Clustered by column `test_column1` must be part of primary keys: [test_column0]";

        assertEquals("PLACEMENT_SYNTAX", GeneralFragments.classifyValidationFailure("", error));
        assertEquals("clustered_by_column_must_be_primary_key",
                GeneralFragments.extractRepairConstraint("", error));
    }

    @Test
    public void testSignatureFilterLearnsDenyListAndRejectedArity() {
        GeneralFragments.clearValidationRepairFeedbackForTests();

        GeneralFragments.learnFunctionContract("LOG10", "0", "unknown_function=log10");
        // same name arriving with a call template is still denied
        assertTrue(GeneralFragments.isDeniedFunction("log10(%s)"));
        // other functions are untouched
        assertFalse(GeneralFragments.isDeniedFunction("abs"));

        // a proven signature failure at arity 2 blocks only that (name, arity) pair
        GeneralFragments.learnFunctionContract("REPLACE", "2", "valid_signatures=(text, text, text)");
        assertTrue(GeneralFragments.isRejectedFunctionArity("replace(NULL, NULL)", 2));
        assertFalse(GeneralFragments.isRejectedFunctionArity("REPLACE", 3));
        assertFalse(GeneralFragments.isDeniedFunction("replace"));

        GeneralFragments.clearValidationRepairFeedbackForTests();
    }

    @Test
    public void testContractSummaryRendersLearnedFunctionContracts() {
        GeneralGlobalState state = createDuckDBState();
        state.getDbmsSpecificOptions().enableContractSummary = true;
        GeneralFragments.clearValidationRepairFeedbackForTests();

        GeneralFragments.learnFunctionContract("LOG10", "0", "unknown_function=log10");
        GeneralFragments.learnFunctionContract("REPLACE", "2", "valid_signatures=(text, text, text)");

        String summary = GeneralFragments.getContractSummary(state);

        assertTrue(summary.contains("known_missing_functions: log10"));
        assertFalse(summary.contains("known_rejected_function_arities"));
        GeneralFragments.clearValidationRepairFeedbackForTests();
    }

    @Test
    public void testContractSummaryRendersArityContractsWhenEnabled() {
        GeneralGlobalState state = createDuckDBState();
        state.getDbmsSpecificOptions().enableContractSummary = true;
        state.getDbmsSpecificOptions().enableContractAritySummary = true;
        GeneralFragments.clearValidationRepairFeedbackForTests();

        GeneralFragments.learnFunctionContract("LOG10", "0", "unknown_function=log10");
        GeneralFragments.learnFunctionContract("REPLACE", "2", "valid_signatures=(text, text, text)");

        String summary = GeneralFragments.getContractSummary(state);

        assertTrue(summary.contains("known_rejected_function_arities: log10/0, replace/2"));
        GeneralFragments.clearValidationRepairFeedbackForTests();
    }

    @Test
    public void testFragmentBlockHookSkipsAddingLearnedFragment() {
        GeneralFragments.clearValidationRepairFeedbackForTests();
        GeneralFragments.learnFunctionContract("NEVER_VALID", "0", "unknown_function=never_valid");
        TestFragments functions = new FunctionFragments() {
            @Override
            protected boolean isFragmentBlocked(String key, String fmtString) {
                return GeneralFragments.isDeniedFunction(fmtString);
            }
        };

        functions.addFragment("0", "NEVER_VALID", List.of());

        assertTrue(functions.getFragments().get("0").isEmpty());
        GeneralFragments.clearValidationRepairFeedbackForTests();
    }

    @Test
    public void testContractBankRoundTrip() throws Exception {
        GeneralFragments.clearValidationRepairFeedbackForTests();
        java.nio.file.Path bank = java.nio.file.Files.createTempDirectory("contract-bank-test")
                .resolve("duckdb-contracts.txt");
        java.nio.file.Files.writeString(bank, "DENIED ifnull\nARITY replace 2\nDENIED garbage line\n");
        GeneralGlobalState state = createDuckDBState();
        state.getDbmsSpecificOptions().contractBank = bank.getParent().toString();

        GeneralFragments.loadContractBank(state);

        assertTrue(GeneralFragments.isDeniedFunction("IFNULL"));
        assertTrue(GeneralFragments.isRejectedFunctionArity("REPLACE", 2));
        assertFalse(GeneralFragments.isRejectedFunctionArity("REPLACE", 3));
        assertFalse(GeneralFragments.isDeniedFunction("abs"));

        // newly learned contracts are appended exactly once
        GeneralFragments.learnFunctionContract("TO_DATE", "0", "unknown_function=to_date");
        GeneralFragments.learnFunctionContract("TO_DATE", "0", "unknown_function=to_date");
        String bankText = java.nio.file.Files.readString(bank);
        assertTrue(bankText.contains("DENIED to_date"));
        assertEquals(1, bankText.split("DENIED to_date", -1).length - 1);
        assertTrue(bankText.contains("ARITY to_date 0"));

        GeneralFragments.clearValidationRepairFeedbackForTests();
    }

    @Test
    public void testPositiveContractsRoundTripAndSummary() throws Exception {
        GeneralFragments.clearValidationRepairFeedbackForTests();
        java.nio.file.Path bank = java.nio.file.Files.createTempDirectory("positive-bank-test")
                .resolve("duckdb-contracts.txt");
        java.nio.file.Files.writeString(bank, "VALIDFN abs 1\nVALIDFN substr 2\nDENIED ifnull\n");
        GeneralGlobalState state = createDuckDBState();
        state.getDbmsSpecificOptions().contractBank = bank.getParent().toString();
        state.getDbmsSpecificOptions().enableContractSummary = true;
        state.getDbmsSpecificOptions().enablePositiveContracts = true;

        GeneralFragments.loadContractBank(state);

        // newly validated functions append to the bank exactly once
        GeneralFragments.learnValidatedFunction("RANDOM", "0");
        GeneralFragments.learnValidatedFunction("RANDOM", "0");
        String bankText = java.nio.file.Files.readString(bank);
        assertEquals(1, bankText.split("VALIDFN random 0", -1).length - 1);

        // the summary carries the whitelist plus the deny list
        String summary = GeneralFragments.getContractSummary(state);
        assertTrue(summary.contains("known_working_functions"));
        assertTrue(summary.contains("abs/1"));
        assertTrue(summary.contains("substr/2"));
        assertTrue(summary.contains("random/0"));
        assertTrue(summary.contains("known_missing_functions"));
        assertTrue(summary.contains("ifnull"));

        // with the flag off the whitelist must not appear
        state.getDbmsSpecificOptions().enablePositiveContracts = false;
        assertFalse(GeneralFragments.getContractSummary(state).contains("known_working_functions"));

        // exploration quota is appended only when configured
        state.getDbmsSpecificOptions().enablePositiveContracts = true;
        String plain = GeneralFragments.getContractSummary(state);
        assertFalse(plain.contains("NOT in the list above"));
        state.getDbmsSpecificOptions().whitelistExploreQuota = 2;
        String withQuota = GeneralFragments.getContractSummary(state);
        assertTrue(withQuota.contains("at least 2 candidate functions NOT in the list above"));

        GeneralFragments.clearValidationRepairFeedbackForTests();
    }
}
