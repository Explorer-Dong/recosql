package sqlancer.general.interaction;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;

import org.json.JSONObject;

/**
 * Append-only per-case JSONL recorder (research plan §8: every case gets a run_id, state, SQL and witness log;
 * nothing is filtered to keep only "interesting" samples).
 */
public final class InteractionRecorder {

    private final Path casesFile;
    private final Path violationDir;

    public InteractionRecorder(String runId, Path outDir) throws IOException {
        Path dir = outDir.resolve(runId);
        Files.createDirectories(dir);
        this.casesFile = dir.resolve("cases.jsonl");
        this.violationDir = dir.resolve("violations");
        Files.createDirectories(violationDir);
    }

    public synchronized void record(JSONObject entry) {
        try {
            Files.writeString(casesFile, entry.toString() + "\n", StandardCharsets.UTF_8, StandardOpenOption.CREATE,
                    StandardOpenOption.APPEND);
        } catch (IOException e) {
            System.err.println("[interaction] failed to record case: " + e.getMessage());
        }
    }

    /** Full evidence dump for an oracle inconsistency (research plan §10). */
    public synchronized Path dumpViolationSql(InteractionCase c, String message) {
        StringBuilder sb = new StringBuilder();
        sb.append("-- interaction oracle inconsistency\n");
        sb.append("-- case_id: ").append(c.caseId).append("\n");
        sb.append("-- rule_id: ").append(c.ruleId).append("\n");
        sb.append("-- arm: ").append(c.arm).append(" seed: ").append(c.seed).append(" case_index: ")
                .append(c.caseIndex).append("\n");
        sb.append("-- message: ").append(message.replace('\n', ' ')).append("\n");
        for (String d : c.ddl) {
            sb.append(d).append(";\n");
        }
        for (String d : c.dml) {
            sb.append(d).append(";\n");
        }
        sb.append("-- original\n").append(c.originalQuery).append(";\n");
        sb.append("-- partition TRUE\n").append(c.trueQuery).append(";\n");
        sb.append("-- partition FALSE\n").append(c.falseQuery).append(";\n");
        sb.append("-- partition UNKNOWN\n").append(c.nullQuery).append(";\n");
        Path f = violationDir.resolve(c.caseId + ".sql");
        try {
            Files.writeString(f, sb.toString(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            System.err.println("[interaction] failed to dump violation: " + e.getMessage());
        }
        return f;
    }

    public static String now() {
        return Instant.now().toString();
    }
}
