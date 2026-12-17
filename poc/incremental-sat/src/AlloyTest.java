import java.io.File;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import aQute.libg.glob.Glob;
import edu.mit.csail.sdg.alloy4.A4Reporter;
import edu.mit.csail.sdg.parser.CompModule;
import edu.mit.csail.sdg.parser.CompUtil;
import edu.mit.csail.sdg.translator.A4Options;
import kodkod.engine.satlab.SATFactory;

/**
 * Test runner CLI: runs the run/check commands of .als files, compares each answer with
 * its expect value, and reports the results like a unit-test runner.
 *
 * <pre>
 * alloy-test run [options] PATH...
 * </pre>
 *
 * Engines: {@code incremental} (default) shares one CNF per group of commands with
 * identical bounds and options and solves it under SAT4J assumptions; {@code baseline}
 * is standard Alloy. Unsupported commands, and groups whose shared CNF fails, run with
 * standard Alloy ({@code fallback}).
 *
 * <p>Results: PASS, FAIL, XFAIL / XPASS (with {@code --known-failures}), ERROR (no answer;
 * never treated as UNSAT), NOEXPECT (no expect value). Exit code 1 on FAIL, XPASS or ERROR,
 * 2 on usage errors, else 0.
 *
 * <p>Alloy options use the names of {@code alloy exec}. With {@code --output DIR}, each file
 * gets DIR/&lt;path without .als&gt;/ with receipt.json and solution files in the format of
 * {@code alloy exec --output}; solution files are written by solving the command again with
 * standard Alloy, by default only for SAT commands that are FAIL, XFAIL or XPASS.
 */
public final class AlloyTest {

    enum Status { PASS, FAIL, XFAIL, XPASS, ERROR, NOEXPECT }

    record Row(String file, int index, int line, String kind, String label, String command, String expect,
               String actual, Status status, String engine, int traceLength, double ms,
               String fallbackReason, String error, String knownFailure, List<String> solutions) {

        Row withStatus(Status s, String err) {
            return new Row(file, index, line, kind, label, command, expect, actual, s, engine, traceLength, ms,
                    fallbackReason, err, knownFailure, solutions);
        }

        Row withSolutions(List<String> paths) {
            return new Row(file, index, line, kind, label, command, expect, actual, status, engine, traceLength, ms,
                    fallbackReason, error, knownFailure, paths);
        }

        boolean failed() { return status == Status.FAIL || status == Status.XPASS || status == Status.ERROR; }
    }

    /** Alloy version whose internals AlloyFrame reads; other versions are refused. */
    static final String ALLOY_VERSION = "6.2.0";

    // ---- options ----
    static String engine = "incremental", json = null, output = null, solutions = "failed", type = "table",
            commandFilter = null;
    static boolean checkModels = true, quiet = false, verbose = false, color = true, singleFile = false;
    static int repeat = 1;
    static final KnownFailures known = new KnownFailures();
    /** Created in parseArgs, after the log level is set (A4Options loads the solvers, which log). */
    static A4Options alloyOptions;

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
        List<String> paths = parseArgs(args);
        color = color && System.console() != null && System.getenv("NO_COLOR") == null;

        List<String> files = new ArrayList<>();
        for (String p : paths) files.addAll(alsFiles(Paths.get(p)));
        if (files.isEmpty()) usage("no .als files under " + paths);
        // One .als file given: write into DIR itself, as `alloy exec -o DIR file.als` does.
        singleFile = paths.size() == 1 && Files.isRegularFile(Paths.get(paths.get(0)));

        PrintStream out = System.out;
        List<Row> rows = new ArrayList<>();
        AlloyBatch.Stats total = new AlloyBatch.Stats();
        long t0 = System.nanoTime();
        long[] solutionNs = {0};
        for (String file : files) {
            List<Row> fileRows = runFile(file, total, solutionNs);
            rows.addAll(fileRows);
            if (!quiet && !verbose) out.println(progressLine(file, fileRows));
        }
        double totalMs = (System.nanoTime() - t0) / 1e6;

        if (verbose) printTable(out, rows);
        printDetails(out, rows);
        printSummary(out, files, rows, total, totalMs, solutionNs[0] / 1e6);
        if (json != null) writeJson(json, files, rows, total, totalMs);
        System.exit(rows.stream().anyMatch(Row::failed) ? 1 : 0);
    }

    // ---- arguments ----

    static List<String> parseArgs(String[] args) throws IOException {
        if (args.length == 0 || !args[0].equals("run")) usage("expected the subcommand 'run'");
        AlloyBatch.verbose = false;
        List<String> paths = new ArrayList<>();
        String solver = null;
        Integer depth = null, unrolls = null, symmetry = null;
        boolean noOverflow = false;
        for (int i = 1; i < args.length; i++) {
            String a = args[i];
            String v = null;
            int eq = a.indexOf('=');
            if (a.startsWith("--") && eq > 0) { v = a.substring(eq + 1); a = a.substring(0, eq); }
            switch (a) {
                // runner options
                case "--engine" -> engine = v != null ? v : next(args, ++i, a);
                case "--batch-size" -> AlloyBatch.batchSize = parseInt(v != null ? v : next(args, ++i, a), a);
                case "--json" -> json = v != null ? v : next(args, ++i, a);
                case "--known-failures" -> known.load(v != null ? v : next(args, ++i, a));
                case "--solutions" -> solutions = v != null ? v : next(args, ++i, a);
                case "--no-check-models" -> checkModels = false;
                case "--no-color" -> color = false;
                case "--verbose" -> verbose = true;
                case "--debug-groups" -> AlloyBatch.verbose = true;
                // options with the names of `alloy exec`
                case "-o", "--output" -> output = v != null ? v : next(args, ++i, a);
                case "-t", "--type" -> type = v != null ? v : next(args, ++i, a);
                case "-c", "--command" -> commandFilter = v != null ? v : next(args, ++i, a);
                case "-r", "--repeat" -> repeat = parseInt(v != null ? v : next(args, ++i, a), a);
                case "-d", "--depth" -> depth = parseInt(v != null ? v : next(args, ++i, a), a);
                case "-y", "--ymmetry", "--symmetry" -> symmetry = parseInt(v != null ? v : next(args, ++i, a), a);
                case "-u", "--unrolls" -> unrolls = parseInt(v != null ? v : next(args, ++i, a), a);
                case "-s", "--solver" -> solver = v != null ? v : next(args, ++i, a);
                case "-n", "--nooverflow" -> noOverflow = true;
                case "-q", "--quiet" -> quiet = true;
                case "-f", "--force" -> { /* earlier output is always replaced */ }
                case "-e", "--evaluator" -> usage("-e/--evaluator (interactive) is not supported by alloy-test");
                case "-h", "--help" -> usage(null);
                default -> {
                    if (a.startsWith("-")) usage("unknown option " + a);
                    paths.add(args[i]);
                }
            }
        }
        if (!engine.equals("incremental") && !engine.equals("baseline")) usage("--engine must be incremental or baseline");
        if (AlloyBatch.batchSize < 0) usage("--batch-size must be >= 0");
        if (!List.of("failed", "all", "none").contains(solutions)) usage("--solutions must be failed, all or none");
        if (!SolutionFiles.TYPES.contains(type)) usage("-t/--type must be one of " + SolutionFiles.TYPES);
        if (repeat < 0) usage("-r/--repeat must be >= 0");
        if (repeat == 0) repeat = Integer.MAX_VALUE;
        if (paths.isEmpty()) usage("no PATH given");
        AlloyBatch.checkModels = checkModels;

        alloyOptions = new A4Options();
        alloyOptions.noOverflow = noOverflow;
        if (unrolls != null) alloyOptions.unrolls = unrolls;
        if (depth != null) alloyOptions.skolemDepth = depth;
        if (symmetry != null) alloyOptions.symmetry = symmetry;
        if (solver != null) {
            Optional<SATFactory> f = SATFactory.find(solver);
            if (f.isEmpty()) usage("no such solver " + solver + "; available: "
                    + SATFactory.getSolvers().stream().map(SATFactory::id).collect(Collectors.joining(", ")));
            alloyOptions.solver = f.get();
        }
        return paths;
    }

    // ---- running ----

    static List<Row> runFile(String file, AlloyBatch.Stats total, long[] solutionNs) {
        List<Row> rows = new ArrayList<>();
        Map<String, String> knownHere = known.of(file);
        CompModule module;
        try {
            module = CompUtil.parseEverything_fromFile(A4Reporter.NOP, null, file);
        } catch (Exception e) {
            rows.add(fileError(file, "parse: " + oneLine(e.toString())));
            return rows;
        }
        List<AlloyBatch.Cmd> all = AlloyBatch.commands(file, module);
        List<AlloyBatch.Cmd> cmds = all.stream().filter(selector()).collect(Collectors.toList());
        boolean temporalModule = AlloyBatch.isTemporal(module);
        boolean base = engine.equals("baseline");
        A4Options opt = alloyOptions.dup();
        try {
            if (base) AlloyBatch.runStandard(cmds, module, opt, total);
            else AlloyBatch.runIncremental(cmds, module, opt, total);
        } catch (Exception e) {
            for (AlloyBatch.Cmd c : cmds) if (c.error == null) c.error = engine + ": " + e;
        }

        for (AlloyBatch.Cmd c : cmds) {
            Boolean answer = base ? c.baseline : c.incremental;
            String err = c.error;
            if (err == null && !base && !c.modelOk) err = "decoded instance does not satisfy the command";
            if (err == null && answer == null) err = "no answer";
            String actual = err != null ? "-" : answer ? "SAT" : "UNSAT";
            String knownReason = knownHere.get(c.command.label);
            Status status;
            if (err != null) status = Status.ERROR;
            else if (c.command.expects < 0) status = Status.NOEXPECT;
            else if ((c.command.expects == 1) == answer) status = knownReason != null ? Status.XPASS : Status.PASS;
            else status = knownReason != null ? Status.XFAIL : Status.FAIL;
            // Trace length of the SAT instance, for temporal commands only.
            boolean temporal = base ? temporalModule || c.command.formula.hasTemporal()
                    : c.temporal || c.engine.equals("fallback") && temporalModule;
            int len = temporal && Boolean.TRUE.equals(answer) && err == null ? (base ? c.baselineLength : c.length) : -1;
            rows.add(new Row(file, c.index, c.command.pos == null ? -1 : c.command.pos.y, c.command.check ? "check" : "run",
                    c.command.label, oneLine(c.command.toString()), c.expect(), actual, status, base ? "baseline" : c.engine,
                    len, (base ? c.baselineNs : c.ns) / 1e6, base ? null : c.unsupported, err, knownReason, List.of()));
        }

        // A known-failures entry whose command is not in the file means the list is stale.
        Set<String> labels = all.stream().map(c -> c.command.label).collect(Collectors.toSet());
        for (String label : knownHere.keySet())
            if (!labels.contains(label))
                rows.add(fileError(file, "known-failures lists '" + label + "', which is not a command in this file"));

        if (output != null) writeOutput(file, module, cmds, rows, opt, solutionNs);
        return rows;
    }

    /** -c/--command as in `alloy exec`: an index, or a glob on the label. */
    static Predicate<AlloyBatch.Cmd> selector() {
        if (commandFilter == null) return c -> true;
        if (commandFilter.matches("[0-9]+")) {
            int index = Integer.parseInt(commandFilter);
            return c -> c.index == index;
        }
        Glob g = new Glob(commandFilter);
        return c -> g.matches(c.command.label);
    }

    /**
     * DIR/&lt;path&gt;/: solution files (solved again with standard Alloy, written as `alloy exec`
     * writes them) and receipt.json. --solutions failed writes solution files for SAT commands
     * that are FAIL, XFAIL or XPASS; all for every SAT command; none for no command.
     */
    static void writeOutput(String file, CompModule module, List<AlloyBatch.Cmd> cmds, List<Row> rows,
                            A4Options opt, long[] solutionNs) {
        File dir = outputDir(file);
        try {
            clearOutput(dir.toPath());
            SolutionFiles writer = new SolutionFiles(type);
            List<SolutionFiles.CommandResult> results = new ArrayList<>();
            for (AlloyBatch.Cmd c : cmds) {
                int i = indexOfRow(rows, c.index);
                Row r = rows.get(i);
                boolean wanted = "SAT".equals(r.actual()) && (solutions.equals("all") || solutions.equals("failed")
                        && (r.status() == Status.FAIL || r.status() == Status.XFAIL || r.status() == Status.XPASS));
                SolutionFiles.Written written = null;
                if (wanted) {
                    long s0 = System.nanoTime();
                    written = writer.write(module, c.command, opt, dir, repeat);
                    solutionNs[0] += System.nanoTime() - s0;
                    if (written == null) {
                        r = r.withStatus(Status.ERROR, "standard Alloy found UNSAT when writing the solution, but "
                                + r.engine() + " found SAT");
                    } else {
                        r = r.withSolutions(written.paths());
                    }
                    rows.set(i, r);
                }
                Boolean sat = r.actual().equals("SAT") ? Boolean.TRUE : r.actual().equals("UNSAT") ? Boolean.FALSE : null;
                results.add(new SolutionFiles.CommandResult(c.command, sat, r.status().name(), r.engine(), written));
            }
            SolutionFiles.writeReceipt(dir, module, Files.readString(Paths.get(file)), opt, repeat, results);
        } catch (Exception e) {
            rows.add(fileError(file, "writing " + dir + ": " + oneLine(e.toString())));
        }
    }

    static int indexOfRow(List<Row> rows, int commandIndex) {
        for (int i = 0; i < rows.size(); i++) if (rows.get(i).index() == commandIndex) return i;
        throw new IllegalStateException("no row for command " + commandIndex);
    }

    /**
     * OUTPUT itself when one .als file is given (as `alloy exec -o`); otherwise
     * OUTPUT/&lt;path of the .als file without .als&gt;, relative to the current directory when possible.
     */
    static File outputDir(String file) {
        if (singleFile) return new File(output);
        Path abs = Paths.get(file).toAbsolutePath().normalize();
        Path cwd = Paths.get("").toAbsolutePath();
        Path rel = abs.startsWith(cwd) ? cwd.relativize(abs) : abs.getFileName();
        String s = rel.toString();
        if (s.endsWith(".als")) s = s.substring(0, s.length() - 4);
        return new File(output, s);
    }

    static Row fileError(String file, String message) {
        return new Row(file, -1, -1, "-", "(file)", "", "-", "-", Status.ERROR, engine, -1, 0, null, message, null, List.of());
    }

    // ---- output ----

    static String progressLine(String file, List<Row> rows) {
        StringBuilder marks = new StringBuilder();
        for (Row r : rows) {
            marks.append(switch (r.status()) {
                case PASS -> paint(".", Status.PASS);
                case FAIL -> paint("F", Status.FAIL);
                case XFAIL -> paint("x", Status.XFAIL);
                case XPASS -> paint("X", Status.XPASS);
                case ERROR -> paint("E", Status.ERROR);
                case NOEXPECT -> paint("?", Status.NOEXPECT);
            });
        }
        boolean bad = rows.stream().anyMatch(Row::failed);
        long n = rows.stream().filter(r -> r.index() >= 0).count();
        return file + " " + marks + " " + (bad ? paint("FAIL", Status.FAIL) : paint("ok", Status.PASS)) + " (" + n + ")";
    }

    static void printDetails(PrintStream out, List<Row> rows) {
        List<Row> shown = rows.stream().filter(r -> r.status() != Status.PASS && r.status() != Status.NOEXPECT).toList();
        if (shown.isEmpty()) return;
        out.println();
        for (Row r : shown) {
            String where = r.file() + (r.line() > 0 ? ":" + r.line() : "");
            String name = r.index() < 0 ? "" : "  " + r.command();
            out.println(paint(String.format("%-5s", r.status()), r.status()) + " " + where + name);
            switch (r.status()) {
                case FAIL, XFAIL -> {
                    String len = r.traceLength() > 0 ? " (trace length " + r.traceLength() + ")" : "";
                    String why = r.status() == Status.XFAIL
                            ? "  [known failure" + (r.knownFailure().isEmpty() ? "" : ": " + r.knownFailure()) + "]" : "";
                    out.println("      expected " + r.expect() + ", got " + r.actual() + len + why);
                }
                case XPASS -> out.println("      matched expect (" + r.expect() + ") but is in --known-failures"
                        + (r.knownFailure().isEmpty() ? "" : " (" + r.knownFailure() + ")") + "; remove it from the list");
                case ERROR -> out.println("      " + r.error());
                default -> { }
            }
            String what = r.kind().equals("check") ? "counterexample" : "instance";
            for (String p : r.solutions()) out.println("      " + what + ": " + p);
            if (r.solutions().isEmpty() && "SAT".equals(r.actual()) && output == null)
                out.println("      (add --output DIR to write the " + what + ")");
            if (r.fallbackReason() != null) out.println("      ran with standard Alloy: " + r.fallbackReason());
        }
    }

    static void printSummary(PrintStream out, List<String> files, List<Row> rows, AlloyBatch.Stats st,
                             double totalMs, double solutionMs) {
        long cmds = rows.stream().filter(r -> r.index() >= 0).count();
        StringBuilder sb = new StringBuilder();
        sb.append(cmds).append(" commands in ").append(files.size()).append(files.size() == 1 ? " file: " : " files: ");
        sb.append(count(rows, Status.PASS)).append(" passed, ");
        sb.append(paintCount(count(rows, Status.FAIL), "failed", Status.FAIL));
        for (var e : List.of(Map.entry(Status.XFAIL, "xfail"), Map.entry(Status.XPASS, "xpass"),
                Map.entry(Status.ERROR, "errors"), Map.entry(Status.NOEXPECT, "without expect"))) {
            long n = count(rows, e.getKey());
            if (n > 0 || e.getKey() == Status.ERROR) sb.append(", ").append(paintCount(n, e.getValue(), e.getKey()));
        }
        out.println();
        out.println(sb);
        long fallback = rows.stream().filter(r -> r.engine().equals("fallback")).count();
        StringBuilder info = new StringBuilder(String.format("%.2fs", totalMs / 1000));
        info.append(", engine ").append(engine);
        if (AlloyBatch.isSat4j(alloyOptions)) info.append(", ").append(st.translations).append(" translations");
        else info.append(", solver ").append(alloyOptions.solver.id());
        if (engine.equals("incremental"))
            info.append(", ").append(st.groups).append(" shared CNFs, ").append(fallback).append(" fallback");
        if (solutionMs > 0) info.append(String.format(", %.2fs writing solutions", solutionMs / 1000));
        out.println("(" + info + ")");
    }

    static String paintCount(long n, String word, Status s) {
        String t = n + " " + word;
        return n > 0 ? paint(t, s) : t;
    }

    static String paint(String text, Status s) {
        if (!color) return text;
        String code = switch (s) {
            case PASS -> "32";            // green
            case FAIL, ERROR -> "31";     // red
            case XPASS -> "35";           // magenta
            case XFAIL, NOEXPECT -> "33"; // yellow
        };
        return "\u001b[" + code + "m" + text + "\u001b[0m";
    }

    static void printTable(PrintStream out, List<Row> rows) {
        out.printf("%-34s %3s %-5s %-28s %-6s %-6s %-8s %-11s %4s %8s%n",
                "file", "#", "kind", "label", "expect", "actual", "result", "engine", "len", "ms");
        for (Row r : rows) {
            out.printf("%-34s %3s %-5s %-28s %-6s %-6s %-8s %-11s %4s %8.1f%n",
                    tail(r.file(), 34), r.index() < 0 ? "-" : String.valueOf(r.index()), r.kind(), tail(r.label(), 28),
                    r.expect(), r.actual(), r.status(), r.engine(), r.traceLength() < 0 ? "-" : String.valueOf(r.traceLength()), r.ms());
        }
    }

    static void writeJson(String path, List<String> files, List<Row> rows, AlloyBatch.Stats st, double totalMs) throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append("{\n  \"tool\": \"alloy-test\",\n  \"version\": ").append(q(property("version")))
          .append(",\n  \"alloyVersion\": ").append(q(alloyVersion())).append(",\n");
        sb.append("  \"engine\": ").append(q(engine)).append(",\n");
        sb.append("  \"batchSize\": ").append(AlloyBatch.batchSize).append(",\n");
        sb.append("  \"options\": {\"solver\": ").append(q(alloyOptions.solver.id()))
          .append(", \"symmetry\": ").append(alloyOptions.symmetry)
          .append(", \"skolemDepth\": ").append(alloyOptions.skolemDepth)
          .append(", \"unrolls\": ").append(alloyOptions.unrolls)
          .append(", \"noOverflow\": ").append(alloyOptions.noOverflow).append("},\n");
        sb.append("  \"files\": [");
        for (int i = 0; i < files.size(); i++) sb.append(i > 0 ? ", " : "").append(q(files.get(i)));
        sb.append("],\n  \"commands\": [\n");
        for (int i = 0; i < rows.size(); i++) {
            Row r = rows.get(i);
            sb.append("    {\"file\": ").append(q(r.file()))
              .append(", \"index\": ").append(r.index())
              .append(", \"line\": ").append(r.line())
              .append(", \"kind\": ").append(q(r.kind()))
              .append(", \"label\": ").append(q(r.label()))
              .append(", \"command\": ").append(q(r.command()))
              .append(", \"expect\": ").append(q(r.expect()))
              .append(", \"actual\": ").append(q(r.actual()))
              .append(", \"result\": ").append(q(r.status().name()))
              .append(", \"engine\": ").append(q(r.engine()))
              .append(", \"traceLength\": ").append(r.traceLength() < 0 ? "null" : String.valueOf(r.traceLength()))
              .append(", \"ms\": ").append(String.format("%.3f", r.ms()))
              .append(", \"knownFailure\": ").append(r.knownFailure() == null ? "null" : q(r.knownFailure()))
              .append(", \"solutions\": [").append(r.solutions().stream().map(AlloyTest::q).collect(Collectors.joining(", "))).append("]")
              .append(", \"fallbackReason\": ").append(r.fallbackReason() == null ? "null" : q(r.fallbackReason()))
              .append(", \"error\": ").append(r.error() == null ? "null" : q(r.error()))
              .append(i + 1 < rows.size() ? "},\n" : "}\n");
        }
        sb.append("  ],\n  \"summary\": {");
        sb.append("\"commands\": ").append(rows.stream().filter(r -> r.index() >= 0).count());
        for (Status s : Status.values()) sb.append(", ").append(q(s.name().toLowerCase())).append(": ").append(count(rows, s));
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

    // ---- helpers ----

    static List<String> alsFiles(Path p) throws IOException {
        if (Files.isRegularFile(p)) return List.of(p.toString());
        if (!Files.isDirectory(p)) usage("not found: " + p);
        try (Stream<Path> s = Files.walk(p)) {
            return s.filter(Files::isRegularFile).filter(x -> x.toString().endsWith(".als"))
                    .map(Path::toString).sorted().toList();
        }
    }

    /**
     * Removes the files an earlier run wrote into dir (receipt.json and *-solution-*), so that
     * no stale solution file is left. Other files and subdirectories are kept: dir may be
     * a directory the user also uses for other things (e.g. -o .).
     */
    static void clearOutput(Path dir) throws IOException {
        if (!Files.isDirectory(dir)) return;
        try (Stream<Path> s = Files.list(dir)) {
            for (Path x : s.filter(Files::isRegularFile).toList()) {
                String n = x.getFileName().toString();
                if (n.equals("receipt.json") || n.matches(".+-solution-\\d+\\.(txt|md|json|xml)")) Files.delete(x);
            }
        }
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

    static long count(List<Row> rows, Status s) { return rows.stream().filter(r -> r.status() == s).count(); }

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
                  PATH                    .als file or directory (searched recursively)

                runner options:
                  --engine E              incremental (default, shared CNF) or baseline (standard Alloy)
                  --batch-size N          max commands per shared CNF (0 = whole group, default)
                  --known-failures FILE   commands expected not to match expect (XFAIL); repeatable.
                                          Lines: <file> <command label> [reason]
                  --solutions WHICH       solution files with --output: failed (default; SAT commands
                                          that are FAIL, XFAIL or XPASS), all (every SAT command), none
                  --json FILE             write all results as JSON
                  --verbose               print a table of every command
                  --no-color              no ANSI colors (also off when NO_COLOR is set or not a terminal)
                  --no-check-models       skip evaluating decoded instances (incremental)

                Alloy options (names of `alloy exec`):
                  -o, --output DIR        write receipt.json and solution files in the format of
                                          `alloy exec --output`: into DIR for one .als file, else into
                                          DIR/<path of the .als without .als>/
                  -t, --type T            solution file type: none, text, table (default), json, xml
                  -c, --command C         only the command with this index, or labels matching this glob
                  -r, --repeat N          solutions per command in solution files (0 = all; default 1)
                  -s, --solver S          SAT solver (default sat4j; others run every command with standard Alloy)
                  -y, --ymmetry N         symmetry breaking (default 20)
                  -d, --depth N           skolem depth (default 0)
                  -u, --unrolls N         recursion unrolls (default -1)
                  -n, --nooverflow        exclude models with arithmetic overflow
                  -q, --quiet             no per-file progress lines
                  -f, --force             accepted; receipt.json and solution files of earlier runs
                                          are always replaced

                exit code: 0 no FAIL/XPASS/ERROR, 1 otherwise, 2 usage error""");
        System.exit(problem == null ? 0 : 2);
    }

    private AlloyTest() {}
}
