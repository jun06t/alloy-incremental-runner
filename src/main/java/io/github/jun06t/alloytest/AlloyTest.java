package io.github.jun06t.alloytest;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import aQute.libg.glob.Glob;
import edu.mit.csail.sdg.alloy4.A4Reporter;
import edu.mit.csail.sdg.alloy4.Version;
import edu.mit.csail.sdg.parser.CompModule;
import edu.mit.csail.sdg.parser.CompUtil;
import edu.mit.csail.sdg.translator.A4Options;
import edu.mit.csail.sdg.translator.A4Solution;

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
 * standard Alloy ({@code fallback}). Commands for which sharing would not save time run
 * with standard Alloy too ({@code standard}; see {@link AlloyBatch}).
 *
 * <p>Results: PASS, FAIL, XFAIL / XPASS (with {@code --known-failures}), ERROR (no answer;
 * never treated as UNSAT), NOEXPECT (no expect value). Exit code 1 on FAIL, XPASS or ERROR,
 * 2 on usage errors, else 0.
 *
 * <p>Alloy options use the names of {@code alloy exec}. With {@code --output DIR},
 * receipt.json and solution files are written in the format of {@code alloy exec --output},
 * by default only for SAT commands that are FAIL, XFAIL or XPASS. A command answered by
 * standard Alloy has its solution files written from that solution; one answered on the
 * shared CNF is solved again with standard Alloy. See {@link CliOptions} and
 * {@link TestReport}.
 */
public final class AlloyTest {

    enum Status { PASS, FAIL, XFAIL, XPASS, ERROR, NOEXPECT }

    /** The result of one command, or of a whole file (index -1) when the file cannot be run. */
    record Row(String file, int index, int line, String kind, String label, String command, String expect,
               String actual, Status status, AlloyBatch.Engine engine, int traceLength, double ms,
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

        boolean isCommand() { return index >= 0; }
    }

    /** Alloy version whose internals AlloyFrame reads; other versions are refused. */
    static final String ALLOY_VERSION = "6.2.0";

    private final CliOptions options;
    /** One .als file given: write into DIR itself, as {@code alloy exec -o DIR file.als} does. */
    private final boolean singleFile;
    /** Output directories given to files so far (see {@link #outputDir}). */
    private final Set<Path> outputDirs = new HashSet<>();
    private final AlloyBatch.Stats stats = new AlloyBatch.Stats();
    private long solutionNs;

    private AlloyTest(CliOptions options, boolean singleFile) {
        this.options = options;
        this.singleFile = singleFile;
    }

    public static void main(String[] args) throws IOException {
        System.exit(run(args));
    }

    /** Runs the CLI and returns the exit code. */
    static int run(String... args) throws IOException {
        return run(AlloyBatch.Settings.fromEnv(), System.out, System.err, args);
    }

    /** Runs the CLI with the given engine settings and output streams (for tests), and returns the exit code. */
    static int run(AlloyBatch.Settings base, PrintStream out, PrintStream err, String... args) throws IOException {
        // Kodkod logs through slf4j-simple at INFO; keep stderr quiet unless asked otherwise.
        if (System.getProperty("org.slf4j.simpleLogger.defaultLogLevel") == null)
            System.setProperty("org.slf4j.simpleLogger.defaultLogLevel", "warn");
        if (args.length == 1 && ("--version".equals(args[0]) || "version".equals(args[0]))) {
            out.println("alloy-test " + property("version") + " (commit " + property("commit") + ")");
            out.println("Alloy " + alloyVersion() + " (required: " + ALLOY_VERSION + ")");
            return 0;
        }
        String found = alloyVersion();
        if (!ALLOY_VERSION.equals(found)) {
            err.println("alloy-test: needs Alloy " + ALLOY_VERSION + " on the classpath, found " + found
                    + ". It reads Alloy internals that differ between versions.");
            return 2;
        }
        try {
            CliOptions options = CliOptions.parse(base, args);
            List<String> files = new ArrayList<>();
            for (String p : options.paths()) files.addAll(alsFiles(Path.of(p)));
            if (files.isEmpty()) throw new CliOptions.UsageException("no .als files under " + options.paths());
            boolean single = options.paths().size() == 1 && Files.isRegularFile(Path.of(options.paths().get(0)));
            Thread timeout = startTimeout(options.timeoutMs(), err);
            try {
                return new AlloyTest(options, single).runAll(files, out);
            } finally {
                if (timeout != null) timeout.interrupt();
            }
        } catch (CliOptions.UsageException e) {
            if (!e.help()) err.println("alloy-test: " + TestReport.shown(e.getMessage()));
            err.println(CliOptions.USAGE);
            return e.help() ? 0 : 2;
        }
    }

    /**
     * --timeout: ends the process with exit code 1 when the run takes longer. Parsing,
     * translating, solving and writing solutions have no time limit of their own and
     * cannot be interrupted, so the process is ended; no report is written.
     */
    private static Thread startTimeout(long ms, PrintStream err) {
        if (ms <= 0) return null;
        Thread t = new Thread(() -> {
            try {
                Thread.sleep(ms);
            } catch (InterruptedException e) {
                return;   // the run finished in time
            }
            err.println("alloy-test: stopped: the run took longer than --timeout (" + ms / 1000.0 + " s)");
            err.flush();
            Runtime.getRuntime().halt(1);
        }, "alloy-test-timeout");
        t.setDaemon(true);
        t.start();
        return t;
    }

    private int runAll(List<String> files, PrintStream out) throws IOException {
        TestReport report = new TestReport(options, out);
        List<Row> rows = new ArrayList<>();
        long t0 = System.nanoTime();
        for (String file : files) {
            List<Row> fileRows = runFile(file);
            rows.addAll(fileRows);
            if (!options.quiet() && !options.verbose()) report.progressLine(file, fileRows);
        }
        double totalMs = (System.nanoTime() - t0) / 1e6;

        if (options.verbose()) report.table(rows);
        report.details(rows);
        report.summary(files, rows, stats, totalMs, solutionNs / 1e6);
        if (options.json() != null) report.writeJson(options.json(), files, rows, stats, totalMs, property("version"), alloyVersion());
        return rows.stream().anyMatch(Row::failed) ? 1 : 0;
    }

    // ---- running ----

    private List<Row> runFile(String file) {
        List<Row> rows = new ArrayList<>();
        Map<String, String> knownHere = options.known().of(file);
        CompModule module;
        try {
            module = CompUtil.parseEverything_fromFile(A4Reporter.NOP, null, file);
        } catch (RuntimeException e) {   // Alloy reports syntax and type errors as Err (unchecked)
            rows.add(fileError(file, "parse: " + oneLine(e.toString())));
            return rows;
        }
        List<AlloyBatch.Cmd> all = AlloyBatch.commands(file, module);
        List<AlloyBatch.Cmd> cmds = all.stream().filter(selector()).collect(Collectors.toList());
        boolean temporalModule = AlloyBatch.isTemporal(module);
        boolean base = options.engine() == AlloyBatch.Engine.BASELINE;
        A4Options opt = options.alloy().dup();
        Output output = null;
        if (options.output() != null) {
            try {
                File dir = outputDir(file);
                clearOutput(dir.toPath());
                output = new Output(dir, new SolutionFiles(options.type()));
            } catch (Exception e) {   // reflection and I/O errors, or no safe directory: the file gets an ERROR row
                rows.add(fileError(file, "output: " + oneLine(e.toString())));
            }
        }
        if (output != null) {
            // Commands that share a label write the same file names; alloy exec keeps the last one
            // in the file, so those are written in file order by writeOutput.
            Map<String, Long> perLabel = cmds.stream().collect(Collectors.groupingBy(c -> c.command.label, Collectors.counting()));
            Output o = output;
            for (AlloyBatch.Cmd c : cmds)
                if (perLabel.get(c.command.label) == 1 && wantsSolutionIfSat(c, knownHere.containsKey(c.command.label)))
                    c.onSat = s -> o.writeNow(module, c, s);
        }
        try {
            if (base) AlloyBatch.runStandard(cmds, module, opt, stats);
            else AlloyBatch.runIncremental(cmds, module, opt, stats, options.settings());
        } catch (RuntimeException e) {   // never drop commands: each one without an answer is an ERROR
            for (AlloyBatch.Cmd c : cmds) if (c.error == null) c.error = CliOptions.label(options.engine()) + ": " + oneLine(e.toString());
        }

        for (AlloyBatch.Cmd c : cmds) rows.add(row(file, c, base, temporalModule, knownHere.get(c.command.label)));

        // A known-failures entry whose command is not in the file means the list is stale.
        Set<String> labels = all.stream().map(c -> c.command.label).collect(Collectors.toSet());
        for (String label : knownHere.keySet())
            if (!labels.contains(label))
                rows.add(fileError(file, "known-failures lists '" + label + "', which is not a command in this file"));

        if (output != null) writeOutput(file, module, cmds, rows, opt, output);
        return rows;
    }

    private static Row row(String file, AlloyBatch.Cmd c, boolean base, boolean temporalModule, String knownReason) {
        Boolean answer = base ? c.baseline : c.incremental;
        String err = c.error;
        if (err == null && !base && !c.modelOk) err = "decoded instance does not satisfy the command";
        if (err == null && answer == null) err = "no answer";
        String actual = err != null ? "-" : answer ? "SAT" : "UNSAT";
        Status status;
        if (err != null) status = Status.ERROR;
        else if (c.command.expects < 0) status = Status.NOEXPECT;
        else if ((c.command.expects == 1) == answer) status = knownReason != null ? Status.XPASS : Status.PASS;
        else status = knownReason != null ? Status.XFAIL : Status.FAIL;
        // Trace length of the SAT instance, for temporal commands only.
        boolean temporal = base ? temporalModule || c.command.formula.hasTemporal()
                : c.temporal || (c.engine != AlloyBatch.Engine.INCREMENTAL && temporalModule);
        int len = temporal && Boolean.TRUE.equals(answer) && err == null ? (base ? c.baselineLength : c.length) : -1;
        return new Row(file, c.index, c.command.pos == null ? -1 : c.command.pos.y, c.command.check ? "check" : "run",
                c.command.label, oneLine(c.command.toString()), c.expect(), actual, status,
                base ? AlloyBatch.Engine.BASELINE : c.engine, len, (base ? c.baselineNs : c.ns) / 1e6,
                base ? null : c.unsupported, err, knownReason, List.of());
    }

    /** -c/--command as in {@code alloy exec}: an index, or a glob on the label. */
    private Predicate<AlloyBatch.Cmd> selector() {
        String filter = options.commandFilter();
        if (filter == null) return c -> true;
        if (filter.matches("[0-9]+")) {
            int index = Integer.parseInt(filter);
            return c -> c.index == index;
        }
        Glob g = new Glob(filter);
        return c -> g.matches(c.command.label);
    }

    /** True if --solutions asks for the solution files of this command when it is SAT (as {@link #wantsSolution}). */
    private boolean wantsSolutionIfSat(AlloyBatch.Cmd c, boolean known) {
        return switch (options.solutions()) {
            case ALL -> true;
            case NONE -> false;
            // a SAT answer is FAIL or XFAIL for expect 0, XPASS for expect 1 with a known failure
            case FAILED -> c.command.expects == 0 || (c.command.expects == 1 && known);
        };
    }

    /**
     * The output directory of one file and the solution files already written from the
     * solutions standard Alloy found while answering commands, so those commands are not
     * solved again and their translations are not kept until the end of the file.
     */
    private final class Output {
        final File dir;
        final SolutionFiles writer;
        final Map<Integer, SolutionFiles.Written> written = new HashMap<>();

        Output(File dir, SolutionFiles writer) {
            this.dir = dir;
            this.writer = writer;
        }

        void writeNow(CompModule module, AlloyBatch.Cmd c, A4Solution s) {
            long s0 = System.nanoTime();
            try {
                written.put(c.index, writer.write(module, c.command, s, dir, options.repeat()));
            } catch (Exception e) {   // Alloy and I/O errors: writeOutput solves the command again and reports them
                written.remove(c.index);
            }
            solutionNs += System.nanoTime() - s0;
        }
    }

    /** True if --solutions asks for the solution files of this row. */
    private boolean wantsSolution(Row r) {
        if (!"SAT".equals(r.actual())) return false;
        return switch (options.solutions()) {
            case ALL -> true;
            case NONE -> false;
            case FAILED -> r.status() == Status.FAIL || r.status() == Status.XFAIL || r.status() == Status.XPASS;
        };
    }

    /**
     * receipt.json and the solution files (written as {@code alloy exec} writes them) of one
     * file. Commands without solution files from {@link Output#writeNow} are solved again
     * with standard Alloy.
     */
    private void writeOutput(String file, CompModule module, List<AlloyBatch.Cmd> cmds, List<Row> rows, A4Options opt,
                             Output output) {
        File dir = output.dir;
        try {
            SolutionFiles writer = output.writer;
            List<SolutionFiles.CommandResult> results = new ArrayList<>();
            for (AlloyBatch.Cmd c : cmds) {
                int i = indexOfRow(rows, c.index);
                Row r = rows.get(i);
                SolutionFiles.Written written = null;
                if (wantsSolution(r)) {
                    long s0 = System.nanoTime();
                    written = output.written.containsKey(c.index) ? output.written.get(c.index)
                            : writer.write(module, c.command, opt, dir, options.repeat());
                    solutionNs += System.nanoTime() - s0;
                    r = written == null
                            ? r.withStatus(Status.ERROR, "standard Alloy found UNSAT when writing the solution, but "
                                    + r.engine().label() + " found SAT")
                            : r.withSolutions(written.paths());
                    rows.set(i, r);
                }
                Boolean sat = switch (r.actual()) {
                    case "SAT" -> Boolean.TRUE;
                    case "UNSAT" -> Boolean.FALSE;
                    default -> null;
                };
                results.add(new SolutionFiles.CommandResult(c.command, sat, r.status().name(), r.engine().label(), written));
            }
            SolutionFiles.writeReceipt(dir, module, Files.readString(Path.of(file)), opt, options.repeat(), results);
        } catch (Exception e) {   // reflection, I/O and Alloy errors: the file gets an ERROR row
            rows.add(fileError(file, "writing " + dir + ": " + oneLine(e.toString())));
        }
    }

    private static int indexOfRow(List<Row> rows, int commandIndex) {
        for (int i = 0; i < rows.size(); i++) if (rows.get(i).index() == commandIndex) return i;
        throw new IllegalStateException("no row for command " + commandIndex);
    }

    /**
     * OUTPUT itself when one .als file is given (as {@code alloy exec -o}); otherwise
     * OUTPUT/&lt;path of the .als file without .als&gt;, relative to the current directory when possible.
     *
     * <p>The directory is always below OUTPUT, since files are deleted from it and written
     * into it: a file whose name without .als is empty, "." or ".." has no directory, a
     * directory is used by one file only, and no symbolic link below OUTPUT is followed.
     */
    private File outputDir(String file) throws IOException {
        if (singleFile) return options.output().toFile();
        Path abs = Path.of(file).toAbsolutePath().normalize();
        Path cwd = Path.of("").toAbsolutePath();
        Path rel = abs.startsWith(cwd) ? cwd.relativize(abs) : abs.getFileName();
        String name = rel.getFileName().toString();
        if (name.endsWith(".als")) name = name.substring(0, name.length() - ".als".length());
        if (name.isEmpty() || ".".equals(name) || "..".equals(name))
            throw new IOException("the file name gives no output directory under " + options.output());
        Path dir = options.output().resolve(rel.resolveSibling(name));
        for (Path p = dir; p != null && !p.equals(options.output()); p = p.getParent())
            if (Files.isSymbolicLink(p)) throw new IOException(p + " is a symbolic link");
        if (!outputDirs.add(dir.toAbsolutePath().normalize()))
            throw new IOException(dir + " is already the output directory of another file");
        return dir.toFile();
    }

    private Row fileError(String file, String message) {
        return new Row(file, -1, -1, "-", "(file)", "", "-", "-", Status.ERROR, options.engine(), -1, 0, null, message,
                null, List.of());
    }

    // ---- helpers ----

    private static List<String> alsFiles(Path p) throws IOException, CliOptions.UsageException {
        if (Files.isRegularFile(p)) return List.of(p.toString());
        if (!Files.isDirectory(p)) throw new CliOptions.UsageException("not found: " + p);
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
    private static void clearOutput(Path dir) throws IOException {
        if (!Files.isDirectory(dir)) return;
        try (Stream<Path> s = Files.list(dir)) {
            for (Path x : s.filter(Files::isRegularFile).toList()) {
                String n = x.getFileName().toString();
                if ("receipt.json".equals(n) || n.matches(".+-solution-\\d+\\.(txt|md|json|xml)")) Files.delete(x);
            }
        }
    }

    /** Short version of the Alloy jar on the classpath, or a description of why it is missing. */
    static String alloyVersion() {
        try {
            return Version.getShortversion();
        } catch (LinkageError e) {
            return "none (" + e.getClass().getSimpleName() + ")";
        }
    }

    /** A value from alloy-test.properties in the release jar, or "dev" when run from sources. */
    static String property(String key) {
        try (InputStream in = AlloyTest.class.getResourceAsStream("/alloy-test.properties")) {
            if (in == null) return "dev";
            Properties p = new Properties();
            p.load(in);
            return p.getProperty(key, "unknown");
        } catch (IOException e) {
            return "unknown";
        }
    }

    static String oneLine(String s) { return s.replaceAll("\\s+", " ").trim(); }
}
