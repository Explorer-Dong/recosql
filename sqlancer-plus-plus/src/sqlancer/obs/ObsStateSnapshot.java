package sqlancer.obs;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

import org.json.JSONObject;

import sqlancer.MainOptions;

/**
 * Stage-1 B: learned-state lifecycle. Exports an immutable snapshot of the contract bank (plus the
 * learner dump files for traceability) with a sha256 manifest, and validates the manifest before a
 * snapshot is loaded. This closes the dump/load asymmetry: a snapshot directory is both the export
 * target and the validated load source, so train→freeze→reload is auditable.
 */
public final class ObsStateSnapshot {

    private static final String MANIFEST = "manifest.json";
    private static final String CONTRACTS = "contracts.txt";
    private static volatile String lastDbms = "unknown";

    private ObsStateSnapshot() {
    }

    /** Record the engine name so the end-of-run export can stamp the manifest. */
    public static void noteDbms(String dbms) {
        if (dbms != null && !dbms.isBlank()) {
            lastDbms = dbms;
        }
    }

    public static void export(MainOptions options, long seed) {
        String target = options.getStateSnapshotDir();
        if (target == null || target.isBlank()) {
            return;
        }
        exportTo(options, seed, Paths.get(target));
    }

    /** Graduation variant for ofs1: export into an explicit directory (e.g. beside obs files). */
    public static void exportTo(MainOptions options, long seed, Path dir) {
        String dbms = lastDbms;
        try {
            if (Files.exists(dir.resolve(MANIFEST))) {
                System.err.println("[obs-snapshot] refusing to overwrite existing snapshot " + dir);
                return;
            }
            Files.createDirectories(dir);
            List<JSONObject> files = new ArrayList<>();
            Path bank = sqlancer.general.learner.GeneralFragments.getContractBankFile();
            if (bank != null && Files.isRegularFile(bank)) {
                Path dest = dir.resolve(CONTRACTS);
                Files.copy(bank, dest, StandardCopyOption.REPLACE_EXISTING);
                files.add(fileEntry(CONTRACTS, dest));
            }
            Path learnerDir = Paths.get("logs", "general", "learner");
            if (Files.isDirectory(learnerDir)) {
                int copied = 0;
                try (java.util.stream.Stream<Path> stream = Files.list(learnerDir)) {
                    for (Path source : stream.filter(Files::isRegularFile)
                            .collect(java.util.stream.Collectors.toList())) {
                        Path dest = dir.resolve("learner-" + source.getFileName().toString());
                        Files.copy(source, dest, StandardCopyOption.REPLACE_EXISTING);
                        files.add(fileEntry(dest.getFileName().toString(), dest));
                        copied++;
                    }
                }
                System.out.println("[obs-snapshot] copied " + copied + " learner dump files for traceability");
            }
            JSONObject manifest = new JSONObject();
            manifest.put("format", 1);
            manifest.put("run_id", "run-" + System.currentTimeMillis() + "-seed" + seed);
            manifest.put("created_ms", System.currentTimeMillis());
            manifest.put("dbms", dbms);
            manifest.put("seed", seed);
            manifest.put("files", files);
            Files.write(dir.resolve(MANIFEST), manifest.toString(2).getBytes());
            System.out.println("[obs-snapshot] exported " + files.size() + " files to " + dir.toAbsolutePath());
        } catch (Exception e) {
            System.err.println("[obs-snapshot] export failed: " + e.getMessage());
        }
    }

    /**
     * Validates the snapshot manifest (sha256 of every listed file) and returns the path of the
     * contract bank file inside the snapshot, or null when no validated bank is available.
     */
    public static Path loadValidatedContracts(MainOptions options) {
        String source = options.getStateLoadDir();
        if (source == null || source.isBlank()) {
            return null;
        }
        try {
            Path dir = Paths.get(source);
            Path manifestPath = dir.resolve(MANIFEST);
            if (!Files.isRegularFile(manifestPath)) {
                System.err.println("[obs-snapshot] no manifest in " + dir + ", refusing to load");
                return null;
            }
            JSONObject manifest = new JSONObject(Files.readString(manifestPath));
            for (Object entryObj : manifest.getJSONArray("files")) {
                JSONObject entry = (JSONObject) entryObj;
                String name = entry.getString("name");
                String expected = entry.getString("sha256");
                Path file = dir.resolve(name);
                if (!Files.isRegularFile(file) || !expected.equals(sha256(file))) {
                    System.err.println("[obs-snapshot] manifest mismatch for " + name + ", refusing to load");
                    return null;
                }
            }
            Path contracts = dir.resolve(CONTRACTS);
            System.out.println("[obs-snapshot] snapshot " + manifest.optString("run_id") + " validated ("
                    + manifest.getJSONArray("files").length() + " files)");
            return Files.isRegularFile(contracts) ? contracts : null;
        } catch (Exception e) {
            System.err.println("[obs-snapshot] load validation failed: " + e.getMessage());
            return null;
        }
    }

    private static JSONObject fileEntry(String name, Path file) throws Exception {
        JSONObject entry = new JSONObject();
        entry.put("name", name);
        entry.put("sha256", sha256(file));
        entry.put("bytes", Files.size(file));
        return entry;
    }

    private static String sha256(Path file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (java.io.InputStream in = Files.newInputStream(file)) {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) > 0) {
                digest.update(buffer, 0, read);
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }
}
