package sqlancer.llm;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * File handoff for model work performed by a Codex sub-agent. SQLancer++ never
 * makes a model API request: it writes a deterministic task and consumes the
 * matching result when one has been supplied.
 */
public final class CodexTaskStore {

    private static final Pattern SAFE_KIND = Pattern.compile("[a-z0-9][a-z0-9_-]{0,47}");
    private static final String MODEL = "GPT-6 Luna";
    private static final String REASONING_EFFORT = "xhigh";

    private CodexTaskStore() {
    }

    /**
     * Writes a task file if it does not already exist, then returns its result
     * text if the Codex sub-agent has produced the corresponding result file.
     * The directory can be changed with CODEX_TASK_DIR; the default is
     * {@code codex-tasks} under the current working directory.
     */
    public static Optional<String> request(String kind, String systemPrompt, String userPrompt) throws IOException {
        return request(taskDirectory(), kind, systemPrompt, userPrompt, waitMillis());
    }

    static Optional<String> request(Path taskDirectory, String kind, String systemPrompt, String userPrompt)
            throws IOException {
        return request(taskDirectory, kind, systemPrompt, userPrompt, 0);
    }

    static Optional<String> request(Path taskDirectory, String kind, String systemPrompt, String userPrompt,
            long waitMillis) throws IOException {
        if (!SAFE_KIND.matcher(kind).matches()) {
            throw new IllegalArgumentException("Invalid Codex task kind: " + kind);
        }
        // Include the model configuration so an earlier high-effort result can never satisfy an xhigh task.
        String taskId = sha256(MODEL + "\n" + REASONING_EFFORT + "\n" + kind + "\n" + systemPrompt
                + "\n" + userPrompt);
        Files.createDirectories(taskDirectory);

        Path taskFile = taskDirectory.resolve(kind + "-" + taskId + ".task.md");
        Path resultFile = taskDirectory.resolve(kind + "-" + taskId + ".result.txt");
        Path errorFile = taskDirectory.resolve(kind + "-" + taskId + ".error.txt");
        if (!Files.exists(taskFile)) {
            writeTaskAtomically(taskFile, renderTask(taskId, kind, systemPrompt, userPrompt));
        }

        long deadline = System.nanoTime() + waitMillis * 1_000_000L;
        boolean announced = false;
        while (true) {
            if (Files.isRegularFile(resultFile)) {
                String result = Files.readString(resultFile, StandardCharsets.UTF_8);
                if (!result.isBlank()) {
                    return Optional.of(result);
                }
            }
            if (Files.isRegularFile(errorFile)) {
                System.err.printf("[codex] agent failed for %s; see %s%n", taskFile.toAbsolutePath(),
                        errorFile.toAbsolutePath());
                return Optional.empty();
            }
            if (!announced) {
                System.err.printf("[codex] task pending: %s (result: %s)%n", taskFile.toAbsolutePath(),
                        resultFile.toAbsolutePath());
                announced = true;
            }
            if (waitMillis == 0 || System.nanoTime() >= deadline) {
                System.err.printf("[codex] no result before timeout for %s%n", taskFile.toAbsolutePath());
                return Optional.empty();
            }
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted while awaiting Codex task " + taskId, e);
            }
        }
    }

    private static long waitMillis() {
        String configured = System.getenv("CODEX_TASK_WAIT_SECONDS");
        if (configured == null || configured.isBlank()) {
            return 300_000L;
        }
        try {
            long seconds = Long.parseLong(configured);
            if (seconds < 0 || seconds > 3600) {
                throw new IllegalArgumentException("CODEX_TASK_WAIT_SECONDS must be between 0 and 3600");
            }
            return seconds * 1000L;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Invalid CODEX_TASK_WAIT_SECONDS: " + configured, e);
        }
    }

    private static Path taskDirectory() {
        String configured = System.getenv("CODEX_TASK_DIR");
        return configured == null || configured.isBlank() ? Paths.get("codex-tasks") : Paths.get(configured);
    }

    private static String renderTask(String taskId, String kind, String systemPrompt, String userPrompt) {
        return "---\n"
                + "task_id: " + taskId + "\n"
                + "task_kind: " + kind + "\n"
                + "executor: Codex sub-agent\n"
                + "requested_model: " + MODEL + "\n"
                + "reasoning_effort: " + REASONING_EFFORT + "\n"
                + "---\n\n"
                + "## Execution requirements\n\n"
                + "Process this task in a Codex sub-agent using GPT-6 Luna with xhigh reasoning effort. "
                + "These settings describe the Codex task and are not API model parameters.\n\n"
                + "## System instructions\n\n" + systemPrompt + "\n\n"
                + "## Task\n\n" + userPrompt + "\n\n"
                + "## Output contract\n\n"
                + "Return only the requested response as plain UTF-8 text. The Codex task runner "
                + "writes your final response to the sibling .result.txt file; do not edit files yourself.\n";
    }

    private static void writeTaskAtomically(Path taskFile, String content) throws IOException {
        Path temporary = Files.createTempFile(taskFile.getParent(), taskFile.getFileName().toString(), ".tmp");
        try {
            Files.writeString(temporary, content, StandardCharsets.UTF_8);
            try {
                Files.move(temporary, taskFile, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temporary, taskFile, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte item : digest) {
                hex.append(String.format("%02x", item & 0xff));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError("SHA-256 is required by the Java runtime", e);
        }
    }
}
