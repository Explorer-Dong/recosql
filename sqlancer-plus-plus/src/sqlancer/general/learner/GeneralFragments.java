package sqlancer.general.learner;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.IOException;
import java.io.Reader;
import java.io.StringReader;
import java.sql.Timestamp;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import sqlancer.Randomly;
import sqlancer.common.ast.newast.ColumnReferenceNode;
import sqlancer.common.ast.newast.Node;
import sqlancer.common.gen.ExpressionGenerator;
import sqlancer.general.GeneralErrorHandler;
import sqlancer.general.GeneralLearningManager.SQLFeature;
import sqlancer.general.GeneralProvider.GeneralGlobalState;
import sqlancer.general.GeneralSchema.GeneralColumn;
import sqlancer.general.GeneralSchema.GeneralTable;
import sqlancer.general.GeneralToStringVisitor;
import sqlancer.obs.OfsTracker;
import sqlancer.general.ast.GeneralConstant;
import sqlancer.general.ast.GeneralExpression;
import sqlancer.general.gen.GeneralRandomQuerySynthesizer;

public abstract class GeneralFragments {

    private boolean learnFlag;
    public static final String PLACEHOLDER = "{%d}";
    private static final int MAX_REPAIR_HINTS = 16;
    private Map<String, List<GeneralFragmentChoice>> fragments = new HashMap<>();
    private final Map<String, List<GeneralFragmentChoice>> newFragments = new HashMap<>();
    protected String currentSketch = "";
    private String currentLearningTopic = "overview";
    // bucket -> (fragment name -> latest failure feedback); deduplicated so that a burst of
    // new failures cannot evict earlier distinct rejections the model still needs to see
    private static final Map<String, LinkedHashMap<String, String>> validationRepairFeedback = new HashMap<>();
    // triage state per (dbms, statement type): consecutive learning rounds in which every new
    // fragment was rejected because the parser fails on the sketch's fixed head (e.g. CrateDB
    // has no standalone CREATE INDEX statement). Repair cannot fix an unimplementable sketch,
    // so after SKETCH_ABANDON_THRESHOLD such rounds the class is abandoned for this run and
    // the learning budget goes to classes where repair is possible.
    private static final Map<String, Integer> sketchHeadFailureStreaks = new HashMap<>();
    private static final Map<String, Boolean> abandonedSketches = new HashMap<>();
    private static final int SKETCH_ABANDON_THRESHOLD = 2;
    private static final int MAX_POSITIVE_CONTRACT_HINTS = 40;
    private static final java.util.concurrent.atomic.AtomicLong validationTableCounter = new java.util.concurrent.atomic.AtomicLong();
    // learned function contracts from proven SIGNATURE_MISMATCH failures, enforced as a
    // deterministic post-filter when fragments are added: names the DBMS reported as unknown,
    // and (name, arity) pairs that already failed validation. Only proven failures are
    // recorded, so the filter cannot block combinations that have not actually failed.
    private static final java.util.Set<String> deniedFunctionNames = new java.util.HashSet<>();
    private static final Map<String, java.util.Set<Integer>> rejectedFunctionArities = new HashMap<>();
    // positive contracts: (name/arity) pairs that passed native validation; injected as a
    // known_working_functions whitelist so the model has an explicit usable set instead of
    // only a deny list (negative-only summaries skewed exploration toward worse candidates)
    private static final java.util.Set<String> validatedFunctions = new java.util.LinkedHashSet<>();

    protected enum GeneralFragmentVariable {
        RANDOM_INT((g) -> {
            return GeneralConstant.createIntConstant(g.getRandomly().getInteger());
        }, "Get a random integer. e.g., 42"), RANDOM_STRING((g) -> {
            return GeneralConstant.createVartypeConstant(g.getRandomly().getString());
        }, "Get a random string without quotes. e.g., hello"), RANDOM_COLUMN((g) -> {
            if (g.getUpdateTable() != null) {
                return new ColumnReferenceNode<GeneralExpression, GeneralColumn>(g.getUpdateTable().getRandomColumn());
            } else {
                if (g.getSchema().getDatabaseTables().isEmpty()) {
                    return GeneralConstant.createVartypeConstant("c0");
                }
                GeneralTable table = g.getSchema().getRandomTable(t -> !t.isView());
                return new ColumnReferenceNode<GeneralExpression, GeneralColumn>(table.getRandomColumn());
            }
        }, "Random column"), RANDOM_TABLE((g) -> {
            if (g.getUpdateTable() != null) {
                return GeneralConstant.createVartypeConstant(g.getUpdateTable().getName());
            } else {
                if (g.getSchema().getDatabaseTables().isEmpty()) {
                    return GeneralConstant.createVartypeConstant("t0");
                }
                GeneralTable table = g.getSchema().getRandomTable(t -> !t.isView());
                return GeneralConstant.createVartypeConstant(table.getName());
            }
        }, "Random table"), RANDOM_EXPRESSION((g) -> {
            ExpressionGenerator<Node<GeneralExpression>> gen;
            List<GeneralColumn> columns;
            if (g.getUpdateTable() != null) {
                columns = g.getUpdateTable().getColumns();
                gen = GeneralRandomQuerySynthesizer.getExpressionGenerator(g, columns);
            } else {
                if (g.getSchema().getDatabaseTables().isEmpty()) {
                    return GeneralConstant.createNullConstant();
                }
                GeneralTable table = g.getSchema().getRandomTable();
                columns = table.getColumns();
                gen = GeneralRandomQuerySynthesizer.getExpressionGenerator(g, columns);
            }
            return gen.generateExpression();
        }, "Random expression based on current or random table"), RANDOM_POSITIVE_INT((g) -> {
            return GeneralConstant.createIntConstant(g.getRandomly().getPositiveIntegerInt());
        }, "Random positive integer"), RANDOM_DATE((g) -> {
            SimpleDateFormat dateFormat = new SimpleDateFormat("yyyy-MM-dd");
            Timestamp timestamp = new Timestamp(g.getRandomly().getInteger());
            return GeneralConstant.createVartypeConstant(dateFormat.format(timestamp));
        }, "Get a random date. e.g., 2021-01-01"), RANDOM_TIMESTAMP((g) -> {
            SimpleDateFormat dateFormat = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss");
            Timestamp timestamp = new Timestamp(g.getRandomly().getInteger());
            return GeneralConstant.createVartypeConstant(dateFormat.format(timestamp));
        }, "Get a random timestamp. e.g., 2021-01-01 00:00:00"), NULL((g) -> {
            return null;
        }) {
            @Override
            public String toString() {
                return "";
            }
        };

        private Node<GeneralExpression> node;
        private GeneralVariableGenerator<GeneralGlobalState> generator;
        private String description = "";

        GeneralFragmentVariable(GeneralVariableGenerator<GeneralGlobalState> generator) {
            this.generator = generator;
        }

        GeneralFragmentVariable(GeneralVariableGenerator<GeneralGlobalState> generator, String description) {
            this.generator = generator;
            this.description = description;
        }

        public void genVariable(GeneralGlobalState state) {
            node = generator.generate(state);
        }

        @Override
        public String toString() {
            return GeneralToStringVisitor.asString(node);
        }

        public String getDescription() {
            return description;
        }
    }

    public class GeneralFragmentChoice {

        private final String fmtString;
        private final List<GeneralFragmentVariable> vars;
        private final String key;

        public GeneralFragmentChoice(String fmtString, List<GeneralFragmentVariable> vars, String key) {
            this.fmtString = fmtString;
            this.vars = vars;
            this.key = key;
        }

        public String toString(GeneralGlobalState state) {
            for (GeneralFragmentVariable var : vars) {
                var.genVariable(state);
            }
            return String.format(fmtString, vars.stream().map(var -> var.toString()).toArray());
        }

        @Override
        public String toString() {
            return String.format("%s-%s-%s", getStatementType(), key, getFragmentName());
        }

        public String getType() {
            return getStatementType();
        }

        public String getKey() {
            return key;
        }

        public String getFragmentName() {
            return String.format(fmtString, vars.stream().map(var -> String.format("<%s>", var.name())).toArray());
        }

        @Override
        public boolean equals(Object obj) {
            if (this == obj) {
                return true;
            }
            if (obj == null || getClass() != obj.getClass()) {
                return false;
            }
            GeneralFragmentChoice other = (GeneralFragmentChoice) obj;
            return fmtString.equals(other.fmtString) && vars.equals(other.vars) && key.equals(other.key);
        }

        @Override
        public int hashCode() {
            return Objects.hash(fmtString, vars, key);
        }

    }

    public GeneralFragments() {
        this.fragments = new HashMap<>();
    }

    public void setLearn(boolean learnFlag) {
        this.learnFlag = learnFlag;
    }

    public boolean getLearn() {
        return learnFlag;
    }

    public Map<String, List<GeneralFragmentChoice>> getFragments() {
        return fragments;
    }

    public void addFragment(String key, String fmtString, List<GeneralFragmentVariable> vars) {
        if (!fragments.containsKey(key)) {
            fragments.put(key, new ArrayList<>());
        }
        if (!newFragments.containsKey(key)) {
            newFragments.put(key, new ArrayList<>());
        }
        // remove trailing spaces
        String trimmedFmtString = fmtString.trim();
        // learned-contract post-filter (e.g. signature filter for functions)
        if (isFragmentBlocked(key, trimmedFmtString)) {
            return;
        }
        // avoid duplicate:
        for (GeneralFragmentChoice choice : fragments.get(key)) {
            if (choice.fmtString.equals(trimmedFmtString)) {
                // System.out.println("Duplicate fragment");
                return;
            }
        }
        try {
            validateFragment(trimmedFmtString, vars);
        } catch (Exception e) {
            System.err.println(String.format("Invalid format string %s", trimmedFmtString));
            System.err.println(e.getMessage());
            throw e;
        }
        GeneralFragmentChoice choice = new GeneralFragmentChoice(trimmedFmtString, vars, key);
        // check if it's disabled by the handler
        if (!GeneralErrorHandler.checkFragmentAvailability(choice)) {
            // System.out.println(String.format("Fragment %s is disabled", fmtString));
            return;
        }
        // System.out.println(String.format("Adding fragment %s", fmtString));
        fragments.get(key).add(choice);
        newFragments.get(key).add(choice);
    }

    public String get(int index, GeneralGlobalState state) {
        String key = String.valueOf(index);
        if (learnFlag) {
            return getPlaceHolder(index);
        }
        if (fragments.containsKey(key)) {
            List<GeneralFragmentChoice> choices = fragments.get(key);
            if (choices.isEmpty()) {
                return "";
            }
            GeneralFragmentChoice choice = Randomly.fromList(choices);
            state.getHandler().addScore(choice);
            return choice.toString(state);
        } else {
            return "";
        }
    }

    public String getPlaceHolder(int index) {
        return String.format(PLACEHOLDER, index);
    }

    public void loadFragmentsFromFile(GeneralGlobalState globalState) {
        File configFile = new File(globalState.getConfigDirectory(), getConfigName());
        if (configFile.exists()) {
            // read from file
            FileReader fileReader;
            System.out.println(String.format("Loading fragments from file %s.", getConfigName()));
            try {
                fileReader = new FileReader(configFile);
                loadFragmentsFromCSV(fileReader, globalState, false);
            } catch (Exception e) {
                e.printStackTrace();
            }
        } else {
            System.err.println(String.format("File %s does not exist", getConfigName()));
        }
        // printFragments();
    }

    protected String preprocessingLine(String line) {
        return line;
    }

    protected void loadFragmentsFromCSV(Reader configReader, GeneralGlobalState globalState, boolean isSpecific) {
        // get file lines by the reader
        try (BufferedReader reader = new BufferedReader(configReader)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (!line.contains(";")) {
                    continue;
                }
                line = preprocessingLine(line);
                String fragmentKey = line.substring(0, line.indexOf(';'));
                String fragmentContent = line.substring(line.indexOf(';') + 1);
                String[] s = { fragmentKey, fragmentContent };
                try {
                    if (isSpecific) {
                        parseSpecificFragments(s, globalState);
                    } else {
                        parseFragments(s);
                    }
                } catch (Exception e) {
                    // System.out.println(String.format("Error parsing %s for statement %s", String.join(" ", s),
                    // getStatementType()));
                    // System.err.println(e.getMessage());
                }
            }
        } catch (IOException e) {
            e.printStackTrace();
        }
    }

    protected void validateFragment(String fmtString, List<GeneralFragmentVariable> vars) {
        // Validate that the format string is compatible with the variables; throws IllegalFormatException if invalid
        String formatted = String.format(fmtString, vars.stream().map(var -> var.name()).toArray());
        if (formatted == null) {
            throw new AssertionError("Unexpected null result from String.format");
        }
    }

    // hook: subclasses can block a learned fragment deterministically, e.g. when it violates
    // a contract learned from earlier validation failures (see signature filter)
    protected boolean isFragmentBlocked(String key, String fmtString) {
        return false;
    }

    public static boolean isSignatureFilterEnabled(GeneralGlobalState globalState) {
        return globalState.getDbmsSpecificOptions() != null
                && globalState.getDbmsSpecificOptions().enableSignatureFilter;
    }

    public static boolean isPositiveContractsEnabled(GeneralGlobalState globalState) {
        return globalState.getDbmsSpecificOptions() != null
                && globalState.getDbmsSpecificOptions().enablePositiveContracts;
    }

    static void learnValidatedFunction(String fragmentName, String key) {
        String name = leadingSqlIdentifier(fragmentName);
        if (name.isEmpty()) {
            return;
        }
        try {
            int arity = Integer.parseInt(key.trim());
            String entry = String.format("%s/%d", name.toLowerCase(), arity);
            if (validatedFunctions.add(entry) && contractBankFile != null) {
                appendToContractBank(String.format("VALIDFN %s %d", name.toLowerCase(), arity));
            }
        } catch (NumberFormatException ignored) {
            // non-numeric keys carry no arity information
        }
    }

    public static boolean isContractSummaryEnabled(GeneralGlobalState globalState) {
        return globalState.getDbmsSpecificOptions() != null
                && globalState.getDbmsSpecificOptions().enableContractSummary;
    }

    // learn the function contract implied by one proven SIGNATURE_MISMATCH failure so the same
    // candidate is filtered instead of being re-learned, re-validated and re-recorded
    static void learnFunctionContract(String fragmentName, String key, String constraint) {
        String name = leadingSqlIdentifier(fragmentName);
        if (name.isEmpty()) {
            return;
        }
        if (constraint != null) {
            Matcher unknown = Pattern.compile("unknown_function=([A-Za-z0-9_]+)").matcher(constraint);
            if (unknown.find()) {
                String denied = unknown.group(1).toLowerCase();
                boolean added = deniedFunctionNames.add(denied);
                added |= deniedFunctionNames.add(name.toLowerCase());
                System.out.println(String.format("Function contract learned: denied function %s", denied));
                if (added && contractBankFile != null) {
                    appendToContractBank(String.format("DENIED %s", denied));
                    if (!denied.equals(name.toLowerCase())) {
                        appendToContractBank(String.format("DENIED %s", name.toLowerCase()));
                    }
                }
            }
        }
        try {
            int arity = Integer.parseInt(key.trim());
            boolean added = rejectedFunctionArities
                    .computeIfAbsent(name.toLowerCase(), ignored -> new java.util.HashSet<>()).add(arity);
            if (added && contractBankFile != null) {
                appendToContractBank(String.format("ARITY %s %d", name.toLowerCase(), arity));
            }
        } catch (NumberFormatException ignored) {
            // non-numeric keys carry no arity information
        }
    }

    // persistent dialect contract bank: loaded before the first learning round so prompts and
    // post-filters are warm from round 0, and appended whenever a new contract is learned so a
    // crashing run (e.g. one that exits on a found bug) still keeps its contracts
    private static java.nio.file.Path contractBankFile = null;
    private static final java.util.Set<String> contractBankWritten = new java.util.HashSet<>();

    /** Current contract bank file (observation snapshots export it); null when no bank is active. */
    public static java.nio.file.Path getContractBankFile() {
        return contractBankFile;
    }

    /** Total learned fragment choices across all sketch keys (observation signal). */
    public int getFragmentCount() {
        int total = 0;
        for (java.util.List<GeneralFragmentChoice> choices : fragments.values()) {
            total += choices.size();
        }
        return total;
    }

    /** Observation-only view of the learned contract set sizes (stage-2 graduation signals). */
    public static java.util.Map<String, Integer> getContractCounts() {
        java.util.Map<String, Integer> counts = new java.util.LinkedHashMap<>();
        counts.put("denied_functions", deniedFunctionNames.size());
        counts.put("rejected_arities",
                rejectedFunctionArities.values().stream().mapToInt(java.util.Set::size).sum());
        counts.put("validated_functions", validatedFunctions.size());
        return counts;
    }

    public static void loadContractBank(GeneralGlobalState globalState) {
        contractBankFile = null;
        contractBankWritten.clear();
        if (globalState == null || globalState.getDbmsSpecificOptions() == null) {
            return;
        }
        String bankDir = globalState.getDbmsSpecificOptions().contractBank;
        if (bankDir == null || bankDir.isBlank()) {
            return;
        }
        String dbms = globalState.getDbmsSpecificOptions().getDatabaseEngineFactory().toString().toLowerCase();
        java.nio.file.Path file = java.nio.file.Paths.get(bankDir, dbms + "-contracts.txt");
        int deniedLoaded = 0;
        int arityLoaded = 0;
        int validLoaded = 0;
        if (java.nio.file.Files.isRegularFile(file)) {
            try {
                for (String rawLine : java.nio.file.Files.readAllLines(file)) {
                    String line = rawLine.trim();
                    if (line.startsWith("DENIED ")) {
                        String name = line.substring("DENIED ".length()).trim().toLowerCase();
                        if (!name.isEmpty() && deniedFunctionNames.add(name)) {
                            deniedLoaded++;
                        }
                        contractBankWritten.add(line);
                    } else if (line.startsWith("ARITY ")) {
                        String[] parts = line.substring("ARITY ".length()).trim().split("\\s+");
                        if (parts.length == 2) {
                            try {
                                int arity = Integer.parseInt(parts[1]);
                                if (rejectedFunctionArities
                                        .computeIfAbsent(parts[0].toLowerCase(), ignored -> new java.util.HashSet<>())
                                        .add(arity)) {
                                    arityLoaded++;
                                }
                                contractBankWritten.add(line);
                            } catch (NumberFormatException ignored) {
                                // malformed bank lines are skipped
                            }
                        }
                    } else if (line.startsWith("VALIDFN ")) {
                        String[] parts = line.substring("VALIDFN ".length()).trim().split("\\s+");
                        if (parts.length == 2) {
                            try {
                                int arity = Integer.parseInt(parts[1]);
                                if (validatedFunctions.add(String.format("%s/%d", parts[0].toLowerCase(), arity))) {
                                    validLoaded++;
                                }
                                contractBankWritten.add(line);
                            } catch (NumberFormatException ignored) {
                                // malformed bank lines are skipped
                            }
                        }
                    }
                }
            } catch (java.io.IOException e) {
                System.err.println("Failed to read contract bank " + file + ": " + e.getMessage());
                return;
            }
        }
        try {
            java.nio.file.Files.createDirectories(file.getParent());
        } catch (java.io.IOException e) {
            System.err.println("Failed to create contract bank dir " + file.getParent() + ": " + e.getMessage());
            return;
        }
        if (!java.nio.file.Files.isWritable(file.getParent())) {
            System.err.println("Warning: contract bank dir is not writable, learned contracts will not persist: "
                    + file.getParent());
        }
        contractBankFile = file;
        System.out.println(String.format(
                "Loaded contract bank %s: %d denied functions, %d rejected arities, %d validated functions",
                file, deniedLoaded, arityLoaded, validLoaded));
    }

    private static synchronized void appendToContractBank(String entry) {
        if (!contractBankWritten.add(entry)) {
            return;
        }
        try {
            java.nio.file.Files.write(contractBankFile, (entry + "\n").getBytes(),
                    java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
        } catch (java.io.IOException e) {
            System.err.println("Failed to append contract to bank " + contractBankFile + ": " + e.getMessage());
        }
    }

    static void setContractBankFileForTests(java.nio.file.Path file) {
        contractBankFile = file;
        contractBankWritten.clear();
    }

    public static boolean isDeniedFunction(String name) {
        String normalized = leadingSqlIdentifier(name).toLowerCase();
        return !normalized.isEmpty() && deniedFunctionNames.contains(normalized);
    }

    public static boolean isRejectedFunctionArity(String name, int arity) {
        java.util.Set<Integer> rejected = rejectedFunctionArities.get(leadingSqlIdentifier(name).toLowerCase());
        return rejected != null && rejected.contains(arity);
    }

    public static String getContractSummary(GeneralGlobalState globalState) {
        boolean hasNegative = !deniedFunctionNames.isEmpty() || !rejectedFunctionArities.isEmpty();
        boolean hasPositive = isPositiveContractsEnabled(globalState) && !validatedFunctions.isEmpty();
        if (!isContractSummaryEnabled(globalState) || !hasNegative && !hasPositive) {
            return "";
        }
        StringBuilder summary = new StringBuilder();
        if (hasPositive) {
            // cap the whitelist to bound prompt growth; keep the most recently validated entries
            List<String> working = new ArrayList<>(validatedFunctions);
            int from = Math.max(0, working.size() - MAX_POSITIVE_CONTRACT_HINTS);
            summary.append("known_working_functions (name/arity, prefer these): ");
            summary.append(String.join(", ", working.subList(from, working.size())));
            summary.append("\n");
            int quota = globalState.getDbmsSpecificOptions().whitelistExploreQuota;
            if (quota > 0) {
                // precision-only whitelists collapse exploration (measured: near-zero new
                // discoveries); force a per-round quota of candidates outside the list
                summary.append(String.format(
                        "Additionally propose at least %d candidate functions NOT in the list above to expand coverage.%n",
                        quota));
            }
        }
        if (!deniedFunctionNames.isEmpty()) {
            summary.append("known_missing_functions: ");
            summary.append(String.join(", ", new java.util.TreeSet<>(deniedFunctionNames)));
            summary.append("\n");
        }
        if (globalState.getDbmsSpecificOptions().enableContractAritySummary && !rejectedFunctionArities.isEmpty()) {
            List<String> pairs = new ArrayList<>();
            for (String name : new java.util.TreeSet<>(rejectedFunctionArities.keySet())) {
                for (Integer arity : new java.util.TreeSet<>(rejectedFunctionArities.get(name))) {
                    pairs.add(String.format("%s/%d", name, arity));
                }
            }
            summary.append("known_rejected_function_arities: ");
            summary.append(String.join(", ", pairs));
            summary.append("\n");
        }
        summary.append("Use documented alternatives and avoid repeating these rejected function names.\n");
        return summary.toString();
    }

    static String leadingSqlIdentifier(String text) {
        if (text == null) {
            return "";
        }
        Matcher identifier = Pattern.compile("^\\s*([A-Za-z_][A-Za-z0-9_]*)").matcher(text);
        return identifier.find() ? identifier.group(1) : "";
    }

    protected void parseSpecificFragments(String[] s, GeneralGlobalState globalState) {
        parseFragments(s);
    }

    protected void parseFragments(String... s) {
        // assume all the rows are in the format "integer index, <content>"

        try {
            Integer.parseInt(s[0]);
        } catch (NumberFormatException e) {
            System.err.println("Invalid fragment key");
            return;
        }
        String key = s[0];

        StringBuffer fmtString = new StringBuffer();
        List<GeneralFragmentVariable> vars = new ArrayList<>();
        Pattern pattern = Pattern.compile("<([^>]*)>");
        Matcher matcher = pattern.matcher(s[1]);

        String content = "";

        while (matcher.find()) {
            content = matcher.group(1);
            matcher.appendReplacement(fmtString, "%s");
            vars.add(GeneralFragmentVariable.valueOf(content.toUpperCase()));
        }
        matcher.appendTail(fmtString);

        addFragment(key, escapeFormatLiterals(fmtString.toString()), vars);

    }

    protected String parseVariable(String s, List<GeneralFragmentVariable> vars) {
        StringBuffer fmtString = new StringBuffer();
        Pattern pattern = Pattern.compile("<([^>]*)>");
        Matcher matcher = pattern.matcher(s);

        String content = "";

        while (matcher.find()) {
            content = matcher.group(1);
            matcher.appendReplacement(fmtString, "%s");
            vars.add(GeneralFragmentVariable.valueOf(content.toUpperCase()));
        }
        matcher.appendTail(fmtString);

        return escapeFormatLiterals(fmtString.toString());
    }

    protected String escapeFormatLiterals(String fmtString) {
        return fmtString.replace("%", "%%").replace("%%s", "%s");
    }

    public synchronized void updateFragmentByFeedback(GeneralErrorHandler handler) {
        // Iterate the fragments and remove the ones that are not useful
        for (String key : fragments.keySet()) {
            List<GeneralFragmentChoice> choices = fragments.get(key);
            choices.removeIf(choice -> !handler.getFragmentOption(choice));
        }
    }

    public void beginLearningBatch() {
        newFragments.clear();
    }

    public void setCurrentLearningTopic(String currentLearningTopic) {
        if (currentLearningTopic == null || currentLearningTopic.isBlank()) {
            this.currentLearningTopic = "overview";
        } else {
            this.currentLearningTopic = currentLearningTopic;
        }
    }

    public void updateFragmentsFromLearner(GeneralGlobalState globalState) {
        if (isSketchAbandoned(globalState)) {
            System.out.println(String.format("Skipping learning for %s: sketch is incompatible with %s",
                    getStatementType(), globalState.getDbmsNameForLearning()));
            return;
        }
        beginLearningBatch();
        String template = genLearnStatement(globalState);
        currentSketch = template;
        String variables = getVariables();
        String systemPrompt = getSystemPrompt();
        String examples = getExamples();
        String topic = getFeature().isSubFeature() ? getStatementType() : "overview";
        setCurrentLearningTopic(topic);
        GeneralTemplateLearner learner = new GeneralTemplateLearner(globalState, getFeature(), template, variables,
                systemPrompt, topic);
        learner.setExamples(examples);
        if (isContractSummaryEnabled(globalState)) {
            learner.setContractSummary(getContractSummary(globalState));
        }
        if (isFragmentRepairEnabled(globalState)) {
            learner.setRepairHints(getRepairHints(globalState, this));
        }
        if (OfsTracker.configured()) {
            learner.setShapeTargets(OfsTracker.promptSection());
        }
        System.out.println("Updating fragments from learner");
        learner.learn();
        System.out.println("Processing and loading fragments from learner");
        String fragments = learner.getFragments();
        if (fragments != "") {
            loadFragmentsFromCSV(new StringReader(fragments), globalState, false);
        } else {
            System.err.println("No fragments returned from learner");
        }
        if (globalState.getDbmsSpecificOptions().enableDirectValidation) {
            validateNewFragments(globalState);
        }
        // printFragments();
    }

    public void validateNewFragments(GeneralGlobalState globalState) {
        int roundValidated = 0;
        int roundInvalid = 0;
        int roundSketchHeadFails = 0;
        // Multiple fuzzing threads learn concurrently and mutate the fragment
        // pools; iterate over a snapshot key set to avoid
        // ConcurrentModificationException (observed killing threads=3 xpl1 runs).
        for (String key : new ArrayList<>(newFragments.keySet())) {
            List<GeneralFragmentChoice> choices = new ArrayList<>(newFragments.get(key));
            List<GeneralFragmentChoice> toRemove = new ArrayList<>();
            for (GeneralFragmentChoice choice : choices) {
                // TODO here we should check if the fragment is valid
                // a unique name per validation call: eventually-consistent DDL (e.g. CrateDB)
                // can leave a dropped table visible for a moment, and reusing one name would
                // then reject every subsequent fragment with "relation already exists"
                String databaseName = "TEST_FEATURE_" + validationTableCounter.incrementAndGet();
                String concreteFragment = "";
                try {
                    concreteFragment = choice.toString(globalState);
                } catch (Exception e) {
                    System.out.println(String.format("Rejected fragment that could not be instantiated: %s", choice));
                    toRemove.add(choice);
                    continue;
                }
                List<String> valStatements = genValStatements(globalState, key, concreteFragment, databaseName);
                if (valStatements.isEmpty()) {
                    System.out.println(String.format("Rejected fragment without DBMS validation SQL: %s", choice));
                    toRemove.add(choice);
                    continue;
                }
                roundValidated++;
                if (globalState.checkIfQueriesAreValid(globalState, valStatements, databaseName)) {
                    // TODO here we should check if the fragment is valid
                    System.out.println(String.format("Fragment %s is supported", choice.toString()));
                    if (isPositiveContractsEnabled(globalState) && "FUNCTION".equals(getStatementType())) {
                        learnValidatedFunction(choice.getFragmentName(), key);
                    }
                    // print the statements
                    for (String stmt : valStatements) {
                        System.out.println(String.format("%s", stmt));
                    }
                } else {
                    roundInvalid++;
                    System.out.println(String.format("Fragment %s is invalid", choice.toString()));
                    for (String stmt : valStatements) {
                        System.out.println(String.format("%s", stmt));
                    }
                    if (isFragmentRepairEnabled(globalState)) {
                        recordValidationFailure(globalState, key, concreteFragment, choice, valStatements);
                    }
                    if (isSketchHeadFailure(currentSketch, globalState.getLastValidationErrorMessage())) {
                        roundSketchHeadFails++;
                    }
                    // remove the fragment
                    toRemove.add(choice);
                }
            }
            for (GeneralFragmentChoice choice : toRemove) {
                boolean removed = fragments.get(key).remove(choice);
                if (removed) {
                    System.out.println(String.format("Removed fragment %s", choice.toString()));
                } else {
                    System.out.println(String.format("Fragment %s not found", choice.toString()));
                }
            }
        }
        if (isSketchTriageEnabled(globalState)) {
            updateSketchTriage(getRepairBucket(globalState, getStatementType()), roundValidated, roundInvalid,
                    roundSketchHeadFails);
        }
    }

    static void updateSketchTriage(String bucket, int roundValidated, int roundInvalid, int roundSketchHeadFails) {
        if (roundValidated == 0) {
            return;
        }
        if (roundInvalid == roundValidated && roundSketchHeadFails > 0) {
            int streak = sketchHeadFailureStreaks.merge(bucket, 1, Integer::sum);
            if (streak >= SKETCH_ABANDON_THRESHOLD) {
                abandonedSketches.put(bucket, true);
                System.out.println(String.format(
                        "Abandoning learning for %s after %d fully rejected rounds: sketch head is rejected by the DBMS",
                        bucket, streak));
            }
        } else {
            sketchHeadFailureStreaks.put(bucket, 0);
        }
    }

    public boolean isSketchAbandoned(GeneralGlobalState globalState) {
        return isSketchTriageEnabled(globalState)
                && Boolean.TRUE.equals(abandonedSketches.get(getRepairBucket(globalState, getStatementType())));
    }

    public static boolean isSketchTriageEnabled(GeneralGlobalState globalState) {
        return globalState.getDbmsSpecificOptions() != null
                && globalState.getDbmsSpecificOptions().enableSketchTriage;
    }

    // A parser error that quotes the sketch's fixed head (the tokens before the first hole)
    // means no hole filling can ever make the statement valid on this DBMS. The quoted failing
    // region must lie entirely within that fixed head: a fragment inserted right after the head
    // (e.g. "CREATE TABLE <IF NOT EXISTS> ...") makes the parser quote a region that extends
    // past the head, which is a fragment-level, repairable failure.
    static boolean isSketchHeadFailure(String sketch, String error) {
        if (error == null || error.isBlank() || sketch == null || sketch.isBlank()) {
            return false;
        }
        String lower = error.toLowerCase();
        boolean parserError = lower.contains("no viable alternative") || lower.contains("syntax error")
                || lower.contains("mismatched input") || lower.contains("parser error")
                || lower.contains("failed to parse") || lower.contains("parse exception");
        if (!parserError) {
            return false;
        }
        Matcher quoted = Pattern.compile("(?:at input|at or near|near) ['\"]([^'\"]+)['\"]").matcher(error);
        if (!quoted.find()) {
            return false;
        }
        String failingRegion = quoted.group(1).trim().toLowerCase();
        if (failingRegion.isEmpty()) {
            return false;
        }
        int hole = sketch.indexOf('{');
        String head = (hole > 0 ? sketch.substring(0, hole) : sketch).trim().toLowerCase();
        return !head.isEmpty() && (head.equals(failingRegion) || head.startsWith(failingRegion));
    }

    public static String getRepairHints(GeneralGlobalState globalState, GeneralFragments... fragments) {
        StringBuilder hints = new StringBuilder();
        int emitted = 0;
        for (GeneralFragments fragment : fragments) {
            // dialect contracts (missing functions, syntax errors, range limits) hold for the
            // whole fragment class, so feedback is bucketed per DBMS and statement type only
            String bucket = getRepairBucket(globalState, fragment.getStatementType());
            LinkedHashMap<String, String> feedback = validationRepairFeedback.get(bucket);
            if (feedback == null) {
                continue;
            }
            // newest failures first: they carry the most recent error message for each fragment
            List<String> entries = new ArrayList<>(feedback.values());
            for (int i = entries.size() - 1; i >= 0 && emitted < MAX_REPAIR_HINTS; i--) {
                if (hints.length() == 0) {
                    hints.append("Previously rejected fragments for this DBMS and fragment class. ");
                    hints.append("Do not repeat them; respect class= and constraint= fields when present:\n");
                }
                hints.append("- ");
                hints.append(entries.get(i));
                hints.append("\n");
                emitted++;
            }
        }
        return hints.toString();
    }

    private void recordValidationFailure(GeneralGlobalState globalState, String key, String concreteFragment,
            GeneralFragmentChoice choice, List<String> valStatements) {
        String failedQuery = globalState.getLastValidationFailedQuery();
        if (failedQuery == null || failedQuery.isBlank()) {
            failedQuery = valStatements.isEmpty() ? "" : valStatements.get(valStatements.size() - 1);
        }
        String error = globalState.getLastValidationErrorMessage();
        String failureClass = classifyValidationFailure(currentSketch, error);
        String constraint = extractRepairConstraint(currentSketch, error);
        if ((isSignatureFilterEnabled(globalState) || isContractSummaryEnabled(globalState))
                && "SIGNATURE_MISMATCH".equals(failureClass)
                && "FUNCTION".equals(getStatementType())) {
            learnFunctionContract(choice.getFragmentName(), key, constraint);
        }
        String feedback;
        if (isRepairAdviceEnabled(globalState)) {
            feedback = String.format(
                    "fragmentType=%s topic=%s key=%s fragment=%s concrete=%s failedQuery=%s error=%s class=%s constraint=%s advice=%s",
                    getStatementType(), compactRepairText(currentLearningTopic), key, compactRepairText(choice.getFragmentName()),
                    compactRepairText(concreteFragment), compactRepairText(failedQuery), summarizeValidationError(error),
                    failureClass, constraint, deriveRepairAdvice(currentSketch, error));
        } else {
            feedback = String.format("fragmentType=%s topic=%s key=%s fragment=%s concrete=%s failedQuery=%s error=%s",
                    getStatementType(), compactRepairText(currentLearningTopic), key, compactRepairText(choice.getFragmentName()),
                    compactRepairText(concreteFragment), compactRepairText(failedQuery), compactRepairText(error));
        }
        if (isRepairAdviceEnabled(globalState)) {
            System.out.println("Classified validation failure: " + feedback);
            if (!isRepairableFailureClass(failureClass)) {
                System.out.println("Skipped repair feedback for non-repairable class: " + failureClass);
                return;
            }
        }
        String bucket = getRepairBucket(globalState, getStatementType());
        LinkedHashMap<String, String> failures = validationRepairFeedback.computeIfAbsent(bucket,
                ignored -> new LinkedHashMap<>());
        String fragmentName = compactRepairText(choice.getFragmentName());
        // re-insert so repeatedly rejected fragments count as freshest and survive eviction
        failures.remove(fragmentName);
        failures.put(fragmentName, feedback);
        while (failures.size() > MAX_REPAIR_HINTS) {
            String oldest = failures.keySet().iterator().next();
            failures.remove(oldest);
        }
        System.out.println("Recorded repair feedback: " + feedback);
    }

    private static String getRepairBucket(GeneralGlobalState globalState, String statementType) {
        return String.format("%s|%s", globalState.getDbmsNameForLearning(), statementType);
    }

    private static String compactRepairText(String text) {
        if (text == null) {
            return "";
        }
        String compact = text.replaceAll("\\s+", " ").trim();
        if (compact.length() <= 240) {
            return compact;
        }
        return compact.substring(0, 237) + "...";
    }

    static String summarizeValidationError(String error) {
        if (error == null || error.isBlank()) {
            return "";
        }
        String summary = error.split("\\R", 2)[0];
        int where = summary.indexOf(" Where:");
        if (where >= 0) {
            summary = summary.substring(0, where);
        }
        return compactRepairText(summary);
    }

    static String classifyValidationFailure(String sketch, String error) {
        String summary = summarizeValidationError(error);
        String lower = summary.toLowerCase();
        if (summary.isEmpty()) {
            return "UNKNOWN";
        }
        if (isSketchHeadFailure(sketch, summary)) {
            return "SKETCH_UNSUPPORTED";
        }
        if (lower.contains("does not support storage") || lower.contains("cannot find data type")
                || lower.contains("type with name") && lower.contains("does not exist")) {
            return "TYPE_UNSUPPORTED";
        }
        if (lower.contains("valid types:") || lower.contains("invalid arguments")
                || lower.contains("unknown function") || lower.contains("argument") && lower.contains("undefined")) {
            return "SIGNATURE_MISMATCH";
        }
        if (lower.contains("cannot cast") || lower.contains("cannot convert")
                || lower.contains("cannot be cast")) {
            return "LITERAL_CAST_MISMATCH";
        }
        if (lower.contains("exceeds allowed range") || lower.contains("out of range")
                || lower.contains("must be <=") || lower.contains("must be >=")) {
            return "RANGE_LIMIT";
        }
        if (lower.contains("non-deterministic") || lower.contains("nondeterministic")
                || lower.contains("random function")) {
            return "ORACLE_UNSAFE";
        }
        if (lower.contains("no viable alternative") || lower.contains("syntax error")
                || lower.contains("mismatched input") || lower.contains("extraneous input")
                || lower.contains("appears twice in primary key") || lower.contains("must be part of primary keys")) {
            return "PLACEMENT_SYNTAX";
        }
        return "UNKNOWN";
    }

    static String extractRepairConstraint(String sketch, String error) {
        String summary = summarizeValidationError(error);
        String lower = summary.toLowerCase();
        String failureClass = classifyValidationFailure(sketch, error);
        if ("SKETCH_UNSUPPORTED".equals(failureClass)) {
            int hole = sketch == null ? -1 : sketch.indexOf('{');
            String head = (hole > 0 ? sketch.substring(0, hole) : sketch).trim();
            return compactRepairText("unsupported_sketch_head=" + head);
        }
        if ("TYPE_UNSUPPORTED".equals(failureClass)) {
            Matcher tickedType = Pattern.compile("(?i)type [`'\"]?([A-Za-z0-9_ ]+)[`'\"]? does not support storage")
                    .matcher(summary);
            if (tickedType.find()) {
                return compactRepairText("unsupported_type=" + tickedType.group(1).trim());
            }
            Matcher missingType = Pattern
                    .compile("(?i)(?:cannot find data type|type with name) [`'\"]?([A-Za-z0-9_ ]+)[`'\"]?")
                    .matcher(summary);
            if (missingType.find()) {
                return compactRepairText("unsupported_type=" + missingType.group(1).trim());
            }
            return "unsupported_type";
        }
        if ("SIGNATURE_MISMATCH".equals(failureClass)) {
            int validTypes = lower.indexOf("valid types:");
            if (validTypes >= 0) {
                return compactRepairText("valid_signatures=" + summary.substring(validTypes + "valid types:".length())
                        .trim());
            }
            Matcher unknownFunction = Pattern.compile("(?i)unknown function:? [`'\"]?([A-Za-z0-9_]+)[`'\"]?")
                    .matcher(summary);
            if (unknownFunction.find()) {
                return compactRepairText("unknown_function=" + unknownFunction.group(1));
            }
            return "match_documented_function_signature";
        }
        if ("LITERAL_CAST_MISMATCH".equals(failureClass)) {
            Matcher targetType = Pattern.compile("(?i)to type [`'\"]?([A-Za-z0-9_ ]+)[`'\"]?").matcher(summary);
            if (targetType.find()) {
                return compactRepairText("target_type=" + targetType.group(1).trim());
            }
            return "match_target_sql_type";
        }
        if ("RANGE_LIMIT".equals(failureClass)) {
            Matcher settingUpperBound = Pattern.compile("(?i)setting \\[([^\\]]+)\\] must be <= (-?\\d+)")
                    .matcher(summary);
            if (settingUpperBound.find()) {
                return compactRepairText(settingUpperBound.group(1) + "<=" + settingUpperBound.group(2));
            }
            Matcher settingLowerBound = Pattern.compile("(?i)setting \\[([^\\]]+)\\] must be >= (-?\\d+)")
                    .matcher(summary);
            if (settingLowerBound.find()) {
                return compactRepairText(settingLowerBound.group(1) + ">=" + settingLowerBound.group(2));
            }
            Matcher upperBound = Pattern.compile("(?i)([A-Za-z0-9_]+) must be <= (-?\\d+)").matcher(summary);
            if (upperBound.find()) {
                return compactRepairText(upperBound.group(1) + "<=" + upperBound.group(2));
            }
            Matcher lowerBound = Pattern.compile("(?i)([A-Za-z0-9_]+) must be >= (-?\\d+)").matcher(summary);
            if (lowerBound.find()) {
                return compactRepairText(lowerBound.group(1) + ">=" + lowerBound.group(2));
            }
            return "keep_numeric_literal_in_range";
        }
        if ("PLACEMENT_SYNTAX".equals(failureClass)) {
            Matcher near = Pattern.compile("(?:at input|at or near|near) ['\"]([^'\"]+)['\"]").matcher(summary);
            if (near.find()) {
                return compactRepairText("syntax_near=" + near.group(1).trim());
            }
            if (lower.contains("appears twice in primary key")) {
                return "avoid_duplicate_primary_key_constraints";
            }
            if (lower.contains("must be part of primary keys")) {
                return "clustered_by_column_must_be_primary_key";
            }
            return "repair_fragment_placement_syntax";
        }
        if ("ORACLE_UNSAFE".equals(failureClass)) {
            return "do_not_use_in_metamorphic_oracle";
        }
        return "";
    }

    static String deriveRepairAdvice(String error) {
        return deriveRepairAdvice("", error);
    }

    static String deriveRepairAdvice(String sketch, String error) {
        String failureClass = classifyValidationFailure(sketch, error);
        if ("SKETCH_UNSUPPORTED".equals(failureClass)) {
            return "do not repair this fragment class; skip or triage the unsupported sketch";
        }
        if ("TYPE_UNSUPPORTED".equals(failureClass)) {
            return "do not generate this datatype as a stored column for this DBMS";
        }
        if ("SIGNATURE_MISMATCH".equals(failureClass)) {
            return "match the documented function arity and argument types";
        }
        if ("LITERAL_CAST_MISMATCH".equals(failureClass)) {
            return "emit a literal or expression whose SQL type matches the target column type";
        }
        if ("RANGE_LIMIT".equals(failureClass)) {
            return "keep numeric literals inside the extracted target datatype range";
        }
        if ("PLACEMENT_SYNTAX".equals(failureClass)) {
            return "repair SQL syntax at the reported token and keep the fragment valid at this sketch position";
        }
        if ("ORACLE_UNSAFE".equals(failureClass)) {
            return "keep this fragment out of metamorphic oracle checks";
        }
        return "avoid repeating the rejected fragment and satisfy the reported DBMS dialect constraint";
    }

    static boolean isRepairableFailureClass(String failureClass) {
        return !"SKETCH_UNSUPPORTED".equals(failureClass) && !"ORACLE_UNSAFE".equals(failureClass);
    }

    public static boolean isFragmentRepairEnabled(GeneralGlobalState globalState) {
        return globalState.getDbmsSpecificOptions() != null
                && globalState.getDbmsSpecificOptions().enableFragmentRepair;
    }

    public static boolean isRepairAdviceEnabled(GeneralGlobalState globalState) {
        return globalState.getDbmsSpecificOptions() != null
                && globalState.getDbmsSpecificOptions().enableRepairAdvice;
    }

    public static boolean hasPendingRepairFeedback(GeneralGlobalState globalState, GeneralFragments fragments) {
        LinkedHashMap<String, String> feedback = validationRepairFeedback
                .get(getRepairBucket(globalState, fragments.getStatementType()));
        return feedback != null && !feedback.isEmpty();
    }

    static void clearValidationRepairFeedbackForTests() {
        validationRepairFeedback.clear();
        sketchHeadFailureStreaks.clear();
        abandonedSketches.clear();
        deniedFunctionNames.clear();
        rejectedFunctionArities.clear();
        validatedFunctions.clear();
        contractBankFile = null;
        contractBankWritten.clear();
    }

    static void addValidationRepairFeedbackForTests(GeneralGlobalState globalState, String statementType, String topic,
            String feedback) {
        validationRepairFeedback.computeIfAbsent(getRepairBucket(globalState, statementType),
                ignored -> new LinkedHashMap<>()).put(String.valueOf(feedback.hashCode()), feedback);
    }

    protected String getSystemPrompt() {
        return "This GPT is an expert in SQL dialects. It helps users generate correct SQL statements for different DBMSs based on the reference user provided. Users specify a DBMS and provide a SQL sketch with SQL keywords and holes. The GPT fills holes with concrete string alternatives unless the user specifies variables. The response is a CSV file with two columns separated by semicolon \";\": one for holes (without brackets) and one for alternatives, without a header. Each alternative is split into separate rows. Provide as many and detailed answers as possible for each placeholder. Be rare and complex. Avoid explanations. Avoid random functions in DBMS. Function calls should be deterministic. Avoid commands writing to OS. ";
    }

    public void printFragments() {
        System.out.println(String.format("Fragments for %s", getStatementType()));
        for (String key : fragments.keySet()) {
            System.out.println(String.format("Fragment %s", key));
            for (GeneralFragmentChoice choice : fragments.get(key)) {
                System.out.println(choice.toString());
            }
        }
    }

    public void dumpFragments(GeneralGlobalState globalState) {
        if (globalState.getOptions().debugLogs()) {
            System.out.println(String.format("Dumping fragments for %s", getStatementType()));
        }
        File dir = globalState.getLogger().getLearnerFileDir();
        try (FileWriter writer = new FileWriter(
                new File(dir, String.format("%s-%s-config.txt", globalState.getDatabaseName(), getStatementType())))) {
            for (String key : fragments.keySet()) {
                for (GeneralFragmentChoice choice : fragments.get(key)) {
                    writer.write(String.format("%s,%s\n", key, choice.getFragmentName()));
                }
            }
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    protected String getVariables() {
        StringBuilder sb = new StringBuilder();
        for (GeneralFragmentVariable var : GeneralFragmentVariable.values()) {
            if (var == GeneralFragmentVariable.NULL) {
                continue;
            }
            sb.append(String.format("<%s>: %s\n", var.name(), var.getDescription()));
        }
        sb.append("Note: Please DO NOT include other variables or identifiers.\n");
        return sb.toString();
    }

    // TODO: load the examples from the configs
    protected String getExamples() {
        return "";
    }

    public abstract String getConfigName();

    public abstract String getStatementType();

    public abstract SQLFeature getFeature();

    public abstract String genLearnStatement(GeneralGlobalState globalState);

    public abstract List<String> genValStatements(GeneralGlobalState globalState, String key, String choice,
            String databaseName);

    public void learnSpecificTopicFromLearner(GeneralGlobalState globalState, String topic) {
        throw new UnsupportedOperationException();
    };

}
