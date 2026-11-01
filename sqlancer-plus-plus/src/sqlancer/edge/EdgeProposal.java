package sqlancer.edge;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.json.JSONObject;

import sqlancer.MainOptions;
import sqlancer.llm.CodexTaskStore;
import sqlancer.obs.ObsInstrumentation;

/**
 * edge1 D3-4: LLM proposal channel. One call per learning cycle proposes dialect-specific edge
 * classes via the Codex task/result file handoff. Proposals land as dynamic
 * STRING/INT value classes in the EdgeTracker catalog at the configured weight; the sandbox
 * assertion is in-run: the class must reach a measured hit share (audit path) within the
 * following evaluation windows or it is dropped by the regular eviction rule.
 */
public final class EdgeProposal {

    private EdgeProposal() {
    }

    private static final int PROPOSAL_CAP = 6;
    private static final int PLATEAU_PROPOSALS = 2;

    /**
     * Window-level syntax association: share of error messages (since the previous proposal
     * call) that both contain one of the class's values and look like syntax/parse errors.
     */
    private static double syntaxAssociation(List<String> values, List<String> errors) {
        if (errors.isEmpty()) {
            return 0.0;
        }
        int associated = 0;
        for (String err : errors) {
            String low = err.toLowerCase();
            boolean syntaxish = low.contains("syntax") || low.contains("parse");
            if (!syntaxish) {
                continue;
            }
            for (String v : values) {
                if (v.length() >= 1 && err.contains(v)) {
                    associated++;
                    break;
                }
            }
        }
        return (double) associated / errors.size();
    }

    private static int proposalCalls;
    private static int proposalsWithoutNewClass;

    /** Returns the number of accepted proposals (0 = none); drives edge1 graduation. */
    public static synchronized int proposeOnce(MainOptions options, String dbmsName, List<String> errorSamples) {
        if (!EdgeTracker.anyActive() || EdgeTracker.edgeGraduated()) {
            return 0;
        }
        if (proposalCalls >= PROPOSAL_CAP) {
            EdgeTracker.graduateEdge("budget");
            return 0;
        }
        try {
            StringBuilder sb = new StringBuilder();
            sb.append("Existing edge classes: ").append(EdgeTracker.catalogIds()).append('\n');
            String ex = options.getOfsExclusions();
            if (ex != null && !ex.isBlank() && Files.exists(Paths.get(ex))) {
                sb.append("\nForbidden signatures (known-bug families; never target these):\n")
                        .append(Files.readString(Paths.get(ex), StandardCharsets.UTF_8)).append('\n');
            }
            sb.append("\nRecent validation errors (type-system seams):\n");
            for (int i = 0; i < Math.min(errorSamples.size(), 12); i++) {
                sb.append("- ").append(errorSamples.get(i)).append('\n');
            }
            String systemPrompt = "Propose dialect-specific semantic edge value classes for " + dbmsName
                    + ". Reply only with one class per line in this format: EDGE <id> <INT|STRING> "
                    + "<value1>|<value2>|<value3>. Use descriptive lowercase ids and literal boundary or "
                    + "cast-edge values. Do not repeat existing classes or forbidden signatures.";
            java.util.Optional<String> result = CodexTaskStore.request("edge-proposal", systemPrompt, sb.toString());
            if (result.isEmpty()) {
                JSONObject pending = new JSONObject();
                pending.put("event", "edge-proposal-pending");
                pending.put("run_id", ObsInstrumentation.currentRunId());
                pending.put("dbms", dbmsName);
                ObsInstrumentation.append("obs-edges.jsonl", pending.toString());
                return 0;
            }
            String out = result.get();
            int accepted = 0;
            List<String> errorsSinceLastCall = EdgeTracker.recentErrors();
            for (String line : out.split("\n")) {
                if (accepted >= 8) {
                    break; // admission cap: <=8 classes per call (Kimi GPT-sol ruling)
                }
                String t = line.trim();
                if (!t.startsWith("EDGE ")) {
                    continue;
                }
                String[] parts = t.split("\\s+", 4);
                if (parts.length < 4) {
                    continue;
                }
                String id = parts[1].toLowerCase().replaceAll("[^a-z0-9_]", "_");
                if (!id.matches("[a-z][a-z0-9_]{2,31}") || List.of("e1", "e2", "e3").contains(id)) {
                    continue; // schema check: reject non-descriptive ids (logged as rejected)
                }
                String primitive = parts[2].toUpperCase();
                List<String> values = new ArrayList<>(Arrays.asList(parts[3].split("\\|")));
                boolean admitted = !id.isEmpty() && (primitive.equals("STRING") || primitive.equals("INT"));
                if (admitted && syntaxAssociation(values, errorsSinceLastCall) > 0.20) {
                    // window-level syntax association: messages since the previous proposal call
                    // that contain one of the values AND look like syntax/parse errors; message-
                    // level attribution can overcount - declared known limitation
                    admitted = false;
                    JSONObject rj = new JSONObject();
                    rj.put("event", "edge-proposal-rejected");
                    rj.put("run_id", ObsInstrumentation.currentRunId());
                    rj.put("class", id);
                    rj.put("reason", "syntax");
                    ObsInstrumentation.append("obs-edges.jsonl", rj.toString());
                }
                if (admitted && EdgeTracker.registerDynamicClass(id, primitive, values)) {
                    accepted++;
                    JSONObject ev = new JSONObject();
                    ev.put("event", "edge-proposal-accepted");
                    ev.put("run_id", ObsInstrumentation.currentRunId());
                    ev.put("class", id);
                    ev.put("primitive", primitive);
                    ev.put("nr_values", values.size());
                    ObsInstrumentation.append("obs-edges.jsonl", ev.toString());
                }
            }
            // raw I/O persistence for auditability (obs-edges-llm.jsonl)
            JSONObject io = new JSONObject();
            io.put("event", "edge-proposal-io");
            io.put("run_id", ObsInstrumentation.currentRunId());
            io.put("dbms", dbmsName);
            io.put("prompt_context_chars", sb.length());
            io.put("prompt_context", sb.toString());
            io.put("response", out);
            ObsInstrumentation.append("obs-edges-llm.jsonl", io.toString());
            proposalCalls++;
            if (proposalCalls >= PROPOSAL_CAP) {
                EdgeTracker.graduateEdge("budget"); // unconditional at cap: a fully-rejected
                // final call must still graduate (Kimi F4-full2 ruling)
            } else if (accepted == 0) {
                proposalsWithoutNewClass++;
                if (proposalsWithoutNewClass >= PLATEAU_PROPOSALS) {
                    EdgeTracker.graduateEdge("plateau");
                }
            } else {
                proposalsWithoutNewClass = 0;
            }
            System.out.println("[edge1] proposals accepted: " + accepted + " (calls=" + proposalCalls + ")");
            return accepted;
        } catch (Exception e) {
            System.err.println("[edge1] proposal channel error: " + e.getMessage());
            return 0;
        }
    }
}
