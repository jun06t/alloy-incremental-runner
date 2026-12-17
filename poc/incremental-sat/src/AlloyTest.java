import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import edu.mit.csail.sdg.alloy4.A4Reporter;
import edu.mit.csail.sdg.parser.CompModule;
import edu.mit.csail.sdg.parser.CompUtil;
import edu.mit.csail.sdg.translator.A4Options;

/**
 * Test runner CLI: runs every run/check command in .als files and compares the
 * answer with its expect value.
 *
 * <pre>
 * alloy-test run [--engine incremental|baseline] [--batch-size N] [--json FILE]
 *                [--no-check-models] [--verbose] PATH...
 * </pre>
 *
 * <ul>
 * <li>{@code baseline}: standard Alloy, one translation per command.</li>
 * <li>{@code incremental} (default): commands with identical bounds and options share one CNF
 *     (one per trace length for temporal commands) and are solved under SAT4J assumptions.
 *     Commands it does not support, and groups whose shared CNF fails (including
 *     OutOfMemoryError), run with standard Alloy; they are marked {@code fallback}.</li>
 * </ul>
 *
 * Every command gets one row: PASS (answer equals expect), FAIL, ERROR (no answer;
 * never treated as UNSAT), or NOEXPECT (no expect value). The exit code is 1 when
 * any command is FAIL or ERROR or a file cannot be parsed, 2 on usage errors, else 0.
 */
public final class AlloyTest {

    record Row(String file, int index, String kind, String label, String command, String expect,
               String actual, String result, String engine, int traceLength, double ms,
               String reason, String error) {}

    /** Alloy version whose internals AlloyFrame reads; other versions are refused. */
    static final String ALLOY_VERSION = "6.2.0";

    public static void main(String[] args) throws Exception {
        // Kodkod logs through slf4j-simple at INFO; keep stderr quiet unless asked otherwise.
        if (System.getProperty("org.slf4j.simpleLogger.defaultLogLevel") == null)
            System.setProperty("org.slf4j.simpleLogger.defaultLogLevel", "warn");
        if (args.length == 1 && (args[0].equals("--version") || args[0].equals("version"))) {
            System.out.println("alloy-test " + property("version") + " (commit " + property("commit") + ")");
            System.out.println("Alloy " + alloyVersion() + " (required: " + ALLOY_VERSION + ")");
            System.exit(0);
        }
        String found = alloyVersion();
        if (!ALLOY_VERSION.equals(found)) {
            System.err.println("alloy-test: needs Alloy " + ALLOY_VERSION + " on the classpath, found " + found
                    + ". It reads Alloy internals that differ between versions.");
            System.exit(2);
        }
        String engine = "incremental", json = null;
        boolean checkModels = true;
        AlloyBatch.verbose = false;
        List<String> paths = new ArrayList<>();
        if (args.length == 0 || !args[0].equals("run")) usage("expected the subcommand 'run'");
        for (int i = 1; i < args.length; i++) {
            String a = args[i];
            String v = null;
            int eq = a.indexOf('=');
            if (a.startsWith("--") && eq > 0) { v = a.substring(eq + 1); a = a.substring(0, eq); }
            switch (a) {
                case "--engine" -> engine = v != null ? v : next(args, ++i, a);
                case "--batch-size" -> AlloyBatch.batchSize = parseInt(v != null ? v : next(args, ++i, a), a);
                case "--json" -> json = v != null ? v : next(args, ++i, a);
                case "--no-check-models" -> checkModels = false;
                case "--verbose" -> AlloyBatch.verbose = true;
                case "-h", "--help" -> usage(null);
                default -> {
                    if (a.startsWith("--")) usage("unknown option " + a);
                    paths.add(args[i]);
                }
            }
        }
        if (!engine.equals("incremental") && !engine.equals("baseline")) usage("--engine must be incremental or baseline");
        if (AlloyBatch.batchSize < 0) usage("--batch-size must be >= 0");
        if (paths.isEmpty()) usage("no PATH given");
        AlloyBatch.checkModels = checkModels;

        List<String> files = new ArrayList<>();
        for (String p : paths) files.addAll(alsFiles(Paths.get(p)));
        if (files.isEmpty()) usage("no .als files under " + paths);

        List<Row> rows = new ArrayList<>();
        AlloyBatch.Stats total = new AlloyBatch.Stats();
        long t0 = System.nanoTime();
        for (String file : files) runFile(file, engine, rows, total);
        double totalMs = (System.nanoTime() - t0) / 1e6;

        printTable(System.out, rows);
        long pass = count(rows, "PASS"), fail = count(rows, "FAIL"), error = count(rows, "ERROR"), none = count(rows, "NOEXPECT");
        long fallback = rows.stream().filter(r -> r.engine().equals("fallback")).count();
        System.out.println();
        System.out.printf("%d commands in %d files: %d PASS, %d FAIL, %d ERROR, %d NOEXPECT%n",
                rows.size(), files.size(), pass, fail, error, none);
        System.out.printf("engine=%s translations=%d%s time=%.0fms (parsing included)%n", engine, total.translations,
                engine.equals("incremental") ? " groups=" + total.groups + " fallback=" + fallback : "", totalMs);
        if (json != null) writeJson(json, engine, files, rows, total, totalMs);
        System.exit(fail + error > 0 ? 1 : 0);
    }

    static void runFile(String file, String engine, List<Row> rows, AlloyBatch.Stats total) {
        CompModule module;
        try {
            module = CompUtil.parseEverything_fromFile(A4Reporter.NOP, null, file);
        } catch (Exception e) {
            rows.add(new Row(file, -1, "-", "(parse)", "", "-", "-", "ERROR", engine, -1, 0, null,
                    "parse: " + oneLine(e.toString())));
            return;
        }
        List<AlloyBatch.Cmd> cmds = AlloyBatch.commands(file, module);
        boolean temporalModule = AlloyBatch.isTemporal(module);
        A4Options opt = new A4Options();
        try {
            if (engine.equals("baseline")) AlloyBatch.runStandard(cmds, module, opt, total);
            else AlloyBatch.runIncremental(cmds, module, opt, total);
        } catch (Exception e) {
            for (AlloyBatch.Cmd c : cmds) if (c.error == null) c.error = engine + ": " + e;
        }
        for (AlloyBatch.Cmd c : cmds) {
            boolean base = engine.equals("baseline");
            Boolean answer = base ? c.baseline : c.incremental;
            String err = c.error;
            if (err == null && !base && !c.modelOk) err = "decoded instance does not satisfy the command";
            String actual = err != null || answer == null ? "-" : answer ? "SAT" : "UNSAT";
            String result;
            if (err != null || answer == null) result = "ERROR";
            else if (c.command.expects < 0) result = "NOEXPECT";
            else result = (c.command.expects == 1) == answer ? "PASS" : "FAIL";
            // Trace length of the SAT instance, for temporal commands only.
            boolean temporal = base ? temporalModule || c.command.formula.hasTemporal() : c.temporal || c.engine.equals("fallback") && temporalModule;
            int len = temporal && Boolean.TRUE.equals(answer) && err == null ? (base ? c.baselineLength : c.length) : -1;
            rows.add(new Row(file, c.index, c.command.check ? "check" : "run", c.command.label, oneLine(c.command.toString()),
                    c.expect(), actual, result, base ? "baseline" : c.engine, len,
                    (base ? c.baselineNs : c.ns) / 1e6, base ? null : c.unsupported, err == null && answer == null ? "no answer" : err));
        }
    }

    static List<String> alsFiles(Path p) throws IOException {
        if (Files.isRegularFile(p)) return List.of(p.toString());
        if (!Files.isDirectory(p)) usage("not found: " + p);
        try (Stream<Path> s = Files.walk(p)) {
            return s.filter(Files::isRegularFile).filter(x -> x.toString().endsWith(".als"))
                    .map(Path::toString).sorted().toList();
        }
    }

    static void printTable(PrintStream out, List<Row> rows) {
        out.printf("%-34s %3s %-5s %-28s %-6s %-6s %-8s %-11s %4s %8s%n",
                "file", "#", "kind", "label", "expect", "actual", "result", "engine", "len", "ms");
        for (Row r : rows) {
            out.printf("%-34s %3s %-5s %-28s %-6s %-6s %-8s %-11s %4s %8.1f%n",
                    tail(r.file(), 34), r.index() < 0 ? "-" : String.valueOf(r.index()), r.kind(), tail(r.label(), 28),
                    r.expect(), r.actual(), r.result(), r.engine(), r.traceLength() < 0 ? "-" : String.valueOf(r.traceLength()), r.ms());
            if (r.reason() != null) out.println("    fallback reason: " + r.reason());
            if (r.error() != null) out.println("    error: " + r.error());
        }
    }

    static void writeJson(String path, String engine, List<String> files, List<Row> rows, AlloyBatch.Stats st, double totalMs) throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append("{\n  \"tool\": \"alloy-test\",\n  \"version\": ").append(q(property("version")))
          .append(",\n  \"alloyVersion\": ").append(q(alloyVersion())).append(",\n");
        sb.append("  \"engine\": ").append(q(engine)).append(",\n");
        sb.append("  \"batchSize\": ").append(AlloyBatch.batchSize).append(",\n");
        sb.append("  \"files\": [");
        for (int i = 0; i < files.size(); i++) sb.append(i > 0 ? ", " : "").append(q(files.get(i)));
        sb.append("],\n  \"commands\": [\n");
        for (int i = 0; i < rows.size(); i++) {
            Row r = rows.get(i);
            sb.append("    {\"file\": ").append(q(r.file()))
              .append(", \"index\": ").append(r.index())
              .append(", \"kind\": ").append(q(r.kind()))
              .append(", \"label\": ").append(q(r.label()))
              .append(", \"command\": ").append(q(r.command()))
              .append(", \"expect\": ").append(q(r.expect()))
              .append(", \"actual\": ").append(q(r.actual()))
              .append(", \"result\": ").append(q(r.result()))
              .append(", \"engine\": ").append(q(r.engine()))
              .append(", \"traceLength\": ").append(r.traceLength() < 0 ? "null" : String.valueOf(r.traceLength()))
              .append(", \"ms\": ").append(String.format("%.3f", r.ms()))
              .append(", \"fallbackReason\": ").append(r.reason() == null ? "null" : q(r.reason()))
              .append(", \"error\": ").append(r.error() == null ? "null" : q(r.error()))
              .append(i + 1 < rows.size() ? "},\n" : "}\n");
        }
        sb.append("  ],\n  \"summary\": {");
        sb.append("\"commands\": ").append(rows.size());
        for (String k : List.of("PASS", "FAIL", "ERROR", "NOEXPECT")) sb.append(", ").append(q(k.toLowerCase())).append(": ").append(count(rows, k));
        sb.append(", \"fallback\": ").append(rows.stream().filter(r -> r.engine().equals("fallback")).count());
        sb.append(", \"translations\": ").append(st.translations);
        sb.append(", \"groups\": ").append(st.groups);
        sb.append(", \"translateMs\": ").append(String.format("%.3f", st.translateNs / 1e6));
        sb.append(", \"solveMs\": ").append(String.format("%.3f", st.solveNs / 1e6));
        sb.append(", \"totalMs\": ").append(String.format("%.3f", totalMs));
        sb.append("}\n}\n");
        Path out = Paths.get(path);
        if (out.getParent() != null) Files.createDirectories(out.getParent());
        Files.writeString(out, sb.toString(), StandardCharsets.UTF_8);
    }

    /** Short version of the Alloy jar on the classpath, or a description of why it is missing. */
    static String alloyVersion() {
        try {
            return edu.mit.csail.sdg.alloy4.Version.getShortversion();
        } catch (LinkageError e) {
            return "none (" + e.getClass().getSimpleName() + ")";
        }
    }

    /** A value from alloy-test.properties in the release jar, or "dev" when run from sources. */
    static String property(String key) {
        try (var in = AlloyTest.class.getResourceAsStream("/alloy-test.properties")) {
            if (in == null) return "dev";
            var p = new java.util.Properties();
            p.load(in);
            return p.getProperty(key, "unknown");
        } catch (IOException e) {
            return "unknown";
        }
    }

    static long count(List<Row> rows, String result) { return rows.stream().filter(r -> r.result().equals(result)).count(); }

    static String q(String s) {
        StringBuilder sb = new StringBuilder("\"");
        for (char c : s.toCharArray()) {
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> { if (c < 0x20) sb.append(String.format("\\u%04x", (int) c)); else sb.append(c); }
            }
        }
        return sb.append('"').toString();
    }

    static String oneLine(String s) { return s.replaceAll("\\s+", " ").trim(); }

    static String tail(String s, int n) { return s.length() <= n ? s : "…" + s.substring(s.length() - n + 1); }

    static String next(String[] args, int i, String opt) {
        if (i >= args.length) usage(opt + " needs a value");
        return args[i];
    }

    static int parseInt(String s, String opt) {
        try { return Integer.parseInt(s); } catch (NumberFormatException e) { usage(opt + " needs a number"); return 0; }
    }

    static void usage(String problem) {
        if (problem != null) System.err.println("alloy-test: " + problem);
        System.err.println("""
                usage: alloy-test run [options] PATH...
                       alloy-test --version
                  PATH                  .als file or directory (searched recursively)
                  --engine E            incremental (default) or baseline (standard Alloy)
                  --batch-size N        max commands per shared CNF (0 = whole group, default)
                  --json FILE           also write a machine-readable report
                  --no-check-models     skip evaluating decoded instances (incremental)
                  --verbose             print one line per shared CNF
                exit code: 0 all PASS/NOEXPECT, 1 any FAIL or ERROR, 2 usage error""");
        System.exit(problem == null ? 0 : 2);
    }

    private AlloyTest() {}
}
