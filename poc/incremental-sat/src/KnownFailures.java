import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Commands that are known not to match their expect value (XFAIL).
 *
 * <p>Format, one entry per line ({@code #} comments and blank lines are ignored):
 * <pre>
 * &lt;path to the .als file&gt; &lt;command label&gt; [reason]
 * </pre>
 * Paths are resolved against the current directory. An entry covers every command
 * with that label in the file. Several lists can be given.
 */
final class KnownFailures {
    /** file (absolute, normalised) -> label -> reason */
    private final Map<Path, Map<String, String>> entries = new LinkedHashMap<>();

    void load(String listFile) throws IOException {
        int n = 0;
        for (String line : Files.readAllLines(Paths.get(listFile))) {
            n++;
            String t = line.strip();
            if (t.isEmpty() || t.startsWith("#")) continue;
            String[] parts = t.split("\\s+", 3);
            if (parts.length < 2)
                throw new IOException(listFile + ":" + n + ": expected '<file> <command label> [reason]'");
            entries.computeIfAbsent(key(parts[0]), k -> new LinkedHashMap<>())
                    .put(parts[1], parts.length > 2 ? parts[2] : "");
        }
    }

    /** Entries of one .als file: label -> reason (empty if none). */
    Map<String, String> of(String alsFile) {
        return entries.getOrDefault(key(alsFile), Map.of());
    }

    boolean isEmpty() { return entries.isEmpty(); }

    static Path key(String file) { return Paths.get(file).toAbsolutePath().normalize(); }
}
