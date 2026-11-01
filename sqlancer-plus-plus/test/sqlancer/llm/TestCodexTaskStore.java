package sqlancer.llm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

public class TestCodexTaskStore {

    @TempDir
    Path taskDirectory;

    @Test
    public void writesStableCodexTaskAndLoadsMatchingResult() throws IOException {
        Optional<String> pending = CodexTaskStore.request(taskDirectory, "sql-fragment", "System rules",
                "Generate a fragment");

        assertFalse(pending.isPresent());
        List<Path> taskFiles;
        try (Stream<Path> files = Files.list(taskDirectory)) {
            taskFiles = files.filter(path -> path.toString().endsWith(".task.md")).collect(Collectors.toList());
        }
        assertEquals(1, taskFiles.size());
        String task = Files.readString(taskFiles.get(0));
        assertTrue(task.contains("executor: Codex sub-agent"));
        assertTrue(task.contains("requested_model: GPT-6 Luna"));
        assertTrue(task.contains("reasoning_effort: xhigh"));
        assertTrue(task.contains("Generate a fragment"));

        String resultFileName = taskFiles.get(0).getFileName().toString().replace(".task.md", ".result.txt");
        Files.writeString(taskDirectory.resolve(resultFileName), "0;SAMPLE_FRAGMENT\n");

        assertEquals("0;SAMPLE_FRAGMENT\n",
                CodexTaskStore.request(taskDirectory, "sql-fragment", "System rules", "Generate a fragment").get());
        CodexTaskStore.request(taskDirectory, "sql-fragment", "System rules", "Generate a fragment");
        try (Stream<Path> files = Files.list(taskDirectory)) {
            assertEquals(2, files.count());
        }
    }

    @Test
    public void rejectsUnsafeTaskKinds() {
        assertThrows(IllegalArgumentException.class,
                () -> CodexTaskStore.request(taskDirectory, "../sql", "system", "user"));
    }

    @Test
    public void doesNotReuseLegacyHighEffortResult() throws IOException {
        // This is the task ID produced by the pre-migration kind/system/user-only hash.
        String legacyId = "b71d753cef45bede0901fc8c2642ddfd22047a34346e076e851a234eaa634c48";
        Files.writeString(taskDirectory.resolve("sql-fragment-" + legacyId + ".result.txt"), "legacy high result");

        assertFalse(CodexTaskStore.request(taskDirectory, "sql-fragment", "System rules",
                "Generate a fragment").isPresent());
        try (Stream<Path> files = Files.list(taskDirectory)) {
            List<Path> newTasks = files.filter(path -> path.toString().endsWith(".task.md"))
                    .collect(Collectors.toList());
            assertEquals(1, newTasks.size());
            assertFalse(newTasks.get(0).getFileName().toString().contains(legacyId));
            assertTrue(Files.readString(newTasks.get(0)).contains("reasoning_effort: xhigh"));
        }
    }

    @Test
    public void waitsForMatchingAgentResult() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<Optional<String>> waiting = executor.submit(
                    () -> CodexTaskStore.request(taskDirectory, "sql-fragment", "system", "user", 3000));
            Path taskFile = null;
            for (int i = 0; i < 50 && taskFile == null; i++) {
                try (Stream<Path> files = Files.list(taskDirectory)) {
                    taskFile = files.filter(path -> path.toString().endsWith(".task.md")).findFirst().orElse(null);
                }
                if (taskFile == null) {
                    Thread.sleep(20);
                }
            }
            assertTrue(taskFile != null, "The task must be available to the Codex runner");
            Files.writeString(taskDirectory.resolve(taskFile.getFileName().toString().replace(".task.md", ".result.txt")),
                    "0;SELECT 1\n");
            assertEquals("0;SELECT 1\n", waiting.get(3, TimeUnit.SECONDS).orElseThrow());
        } finally {
            executor.shutdownNow();
        }
    }
}
