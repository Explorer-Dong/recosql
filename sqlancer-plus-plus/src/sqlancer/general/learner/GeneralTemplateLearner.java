package sqlancer.general.learner;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import sqlancer.FeatureLearner;
import sqlancer.general.GeneralLearningManager.SQLFeature;
import sqlancer.general.GeneralProvider.GeneralGlobalState;
import sqlancer.llm.CodexTaskStore;

public class GeneralTemplateLearner implements FeatureLearner {

    private String rawFragments = "";
    private final GeneralGlobalState globalState;
    private final SQLFeature feature;
    private final String template;
    private final String variables;
    private final String systemPrompt;
    private final String topic;

    // optional things
    private String examples = "";
    private String contractSummary = "";
    private String repairHints = "";
    private String shapeTargets = "";

    @Override
    public void learn() {
        String response = "";
        String reference = "";

        // get the documentation reference
        if (globalState.getDbmsSpecificOptions().useRetrievalAugmentation) {
            reference = retrieveDocumentation();
        }
        response = getDialectFromReference(reference);

        rawFragments = process(response);
    }

    public GeneralTemplateLearner(GeneralGlobalState globalState, SQLFeature feature, String template, String variables,
            String systemPrompt, String topic) {
        this.globalState = globalState;
        this.feature = feature;
        this.template = template;
        this.variables = variables;
        this.systemPrompt = systemPrompt;
        this.topic = topic;
    }

    @Override
    public void update() {
    }

    public String process(String response) {
        StringBuilder processed = new StringBuilder();
        String[] rows = response.split("\n");
        for (String row : rows) {
            String normalized = normalizeCsvRow(row);
            if (!normalized.isEmpty()) {
                processed.append(normalized);
                processed.append("\n");
            }
        }
        System.out.println(processed.toString());
        return processed.toString();
    }

    private String normalizeCsvRow(String row) {
        String normalized = row.trim();
        if (normalized.isEmpty() || normalized.startsWith("```") || normalized.startsWith("#")) {
            return "";
        }
        String lower = normalized.toLowerCase();
        if (lower.startsWith("hole") || lower.startsWith("placeholder") || lower.startsWith("id;")
                || lower.startsWith("id,")) {
            return "";
        }
        if (normalized.contains(";")) {
            return normalized;
        }
        int comma = normalized.indexOf(',');
        if (comma >= 0) {
            return normalized.substring(0, comma).trim() + ";" + normalized.substring(comma + 1).trim();
        }
        return "";
    }

    private String retrieveDocumentation() {
        try {
            List<String> command = Arrays.asList(getPythonCommand(), "src/chat.py", "--dbms",
                    globalState.getDbmsNameForLearning(), "--feature", feature.toString(), "--topic", topic,
                    "--context-only");
            ProcessBuilder pb = new ProcessBuilder(command);
            Map<String, String> environment = pb.environment();
            addLocalPythonDependencies(environment);
            pb.redirectErrorStream(true);
            Process p = pb.start();
            BufferedReader reader = new BufferedReader(new java.io.InputStreamReader(p.getInputStream()));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) {
                sb.append(line).append('\n');
            }

            int exitCode = p.waitFor();
            if (exitCode != 0) {
                System.err.println(sb.toString());
                return null;
            } else {
                return sb.toString();
            }

        } catch (Exception e) {
            // TODO: handle exception
            e.printStackTrace();
            return null;
        }
    }

    private String getDialectFromReference(String reference) {
        String system = systemPrompt;
        String user = buildUserPrompt(reference);
        if (globalState.getOptions().debugLogs()) {
            System.out.println("User prompt:");
            System.out.println(user);
        }
        try {
            return CodexTaskStore.request("sql-fragment", system, user).orElse("");
        } catch (IOException e) {
            System.err.println("[codex] could not save SQL fragment task: " + e.getMessage());
            e.printStackTrace();
            return "";
        }
    }

    String buildUserPrompt(String reference) {
        StringBuilder sb = new StringBuilder();
        sb.append("DBMS: ");
        sb.append(globalState.getDbmsNameForLearning());
        sb.append("\n\n");
        sb.append("Sketch:\n");
        sb.append(template);
        if (!variables.isEmpty()) {
            sb.append("\n");
            sb.append("Available variables and their descriptions:\n");
            sb.append(variables);
        }
        if (!examples.isEmpty()) {
            sb.append("\n");
            sb.append("Examples:\n");
            sb.append(examples);
        }
        if (!contractSummary.isEmpty()) {
            sb.append("\n");
            sb.append("Dialect contract summary:\n");
            sb.append(contractSummary);
        }
        if (!repairHints.isEmpty()) {
            sb.append("\n");
            sb.append("Validation feedback:\n");
            sb.append(repairHints);
        }
        if (!shapeTargets.isEmpty()) {
            sb.append("\n");
            sb.append(shapeTargets);
        }
        sb.append("\n");
        sb.append("Reference: ");
        sb.append(reference);
        // String user = String.format("DBMS: %s\n" + //
        // "Template: %s\n", globalState.getDbmsNameForLearning(), template);
        // if (variables != "") {
        // user += "Available variables and their descriptions:\n" + variables;
        // }
        // if (examples != "") {
        // user += "Examples:\n" + examples;
        // }
        // user += "Reference: " + reference;
        // user += "Note: Please do not call functions in DBMS that would bring
        // randomness to the query. Function calls should be deterministic.";
        return sb.toString();
    }

    private static void addLocalPythonDependencies(Map<String, String> environment) {
        Path pydeps = Paths.get(".pydeps").toAbsolutePath().normalize();
        if (!Files.isDirectory(pydeps)) {
            return;
        }
        String existing = environment.get("PYTHONPATH");
        if (existing == null || existing.isBlank()) {
            environment.put("PYTHONPATH", pydeps.toString());
        } else {
            environment.put("PYTHONPATH", pydeps + System.getProperty("path.separator") + existing);
        }
    }

    private static String getPythonCommand() {
        String configuredPython = System.getenv("PYTHON_BIN");
        if (configuredPython != null) {
            return configuredPython;
        }
        Path venvPython = Paths.get(".venv", "bin", "python").toAbsolutePath().normalize();
        if (Files.isRegularFile(venvPython)) {
            return venvPython.toString();
        }
        return "python3";
    }

    public String getFragments() {
        return rawFragments;
    }

    public void setExamples(String examples) {
        this.examples = examples;
    }

    public String getExamples() {
        return examples;
    }

    public void setRepairHints(String repairHints) {
        this.repairHints = repairHints == null ? "" : repairHints;
    }

    public void setContractSummary(String contractSummary) {
        this.contractSummary = contractSummary == null ? "" : contractSummary;
    }

    public void setShapeTargets(String shapeTargets) {
        this.shapeTargets = shapeTargets == null ? "" : shapeTargets;
    }
}
