package io.github.jun06t.alloytest;

import java.io.Console;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.stream.Collectors;

import edu.mit.csail.sdg.translator.A4Options;
import kodkod.engine.satlab.SATFactory;

/**
 * The options of {@code alloy-test run}, parsed once and not changed afterwards.
 *
 * @param paths         .als files and directories to run
 * @param engine        {@link AlloyBatch.Engine#INCREMENTAL} or {@link AlloyBatch.Engine#BASELINE}
 * @param settings      how AlloyBatch runs (batch size, model checks, debug output)
 * @param json          --json FILE, or null
 * @param output        -o/--output DIR, or null
 * @param solutions     which commands get solution files with --output
 * @param type          -t/--type: solution file type, as in {@code alloy exec}
 * @param commandFilter -c/--command: an index or a glob on the label, or null
 * @param repeat        -r/--repeat: solutions per command (0 is turned into Integer.MAX_VALUE)
 * @param timeoutMs     --timeout in milliseconds, or 0 for no limit
 * @param quiet         -q: no per-file lines
 * @param verbose       --verbose: a table of every command
 * @param color         ANSI colors (terminal, no NO_COLOR, no --no-color)
 * @param known         --known-failures lists
 * @param alloy         Alloy options from -s -y -d -u -n; copy with dup() before use
 */
record CliOptions(List<String> paths, AlloyBatch.Engine engine, AlloyBatch.Settings settings, Path json, Path output,
                  Solutions solutions, String type, String commandFilter, int repeat, long timeoutMs, boolean quiet,
                  boolean verbose,
                  boolean color, KnownFailures known, A4Options alloy) {

    /** --solutions: which SAT commands get solution files with --output. */
    enum Solutions {
        /** SAT commands that are FAIL, XFAIL or XPASS (default). */
        FAILED,
        /** Every SAT command, as {@code alloy exec}. */
        ALL,
        /** None; only receipt.json. */
        NONE
    }

    /** Wrong arguments (exit code 2), or a request for help (message null, exit code 0). */
    static final class UsageException extends Exception {
        private static final long serialVersionUID = 1L;

        UsageException(String message) { super(message); }

        boolean help() { return getMessage() == null; }
    }

    static final String USAGE = """
            usage: alloy-test run [options] PATH...
                   alloy-test --version
              PATH                    .als file or directory (searched recursively)

            runner options:
              --engine E              incremental (default, shared CNF) or baseline (standard Alloy)
              --batch-size N          max commands per shared CNF (0 = whole group, default)
              --min-shared-ms MS      share a CNF only if translating it takes at least MS ms
                                      (default 100; 0 = always); else run with standard Alloy
              --no-solve-limit        keep solving on the shared CNF even when a solve takes longer
                                      than the translation (default: re-solve with standard Alloy)
              --known-failures FILE   commands expected not to match expect (XFAIL); repeatable.
                                      Lines: <file> <command label> [reason]
              --solutions WHICH       solution files with --output: failed (default; SAT commands
                                      that are FAIL, XFAIL or XPASS), all (every SAT command), none
              --json FILE             write all results as JSON
              --timeout SECONDS       stop the whole run after SECONDS (exit code 1; default: no limit)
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

            exit code: 0 no FAIL/XPASS/ERROR, 1 otherwise, 2 usage error""";

    /**
     * Parses {@code run [options] PATH...}; the options change {@code base}. Call it after the
     * log level is set: A4Options loads the solvers.
     */
    static CliOptions parse(AlloyBatch.Settings base, String... args) throws UsageException, IOException {
        if (args.length == 0 || !"run".equals(args[0])) throw new UsageException("expected the subcommand 'run'");
        Parser p = new Parser(base.withVerbose(false));
        for (int i = 1; i < args.length; i++) i = p.option(args, i);
        return p.build();
    }

    /** Collects options; one instance per parse. */
    private static final class Parser {
        private final List<String> paths = new ArrayList<>();
        private final KnownFailures known = new KnownFailures();
        private AlloyBatch.Settings settings;
        private String engine = "incremental";
        private String solutions = "failed";
        private String type = "table";
        private String json;
        private String output;
        private String commandFilter;
        private String solver;
        private Integer depth;
        private Integer unrolls;
        private Integer symmetry;
        private int repeat = 1;
        private long timeoutMs;
        private boolean noOverflow;
        private boolean quiet;
        private boolean verbose;
        private boolean color = true;

        Parser(AlloyBatch.Settings settings) {
            this.settings = settings;
        }

        /** Reads the option at args[i]; returns the index of the last argument it used. */
        int option(String[] args, int i) throws UsageException, IOException {
            String a = args[i];
            String inline = null;
            int eq = a.indexOf('=');
            if (a.startsWith("--") && eq > 0) {
                inline = a.substring(eq + 1);
                a = a.substring(0, eq);
            }
            // Options with a value take it after '=' or from the next argument.
            boolean takesValue = switch (a) {
                case "--engine", "--batch-size", "--min-shared-ms", "--json", "--known-failures", "--solutions", "--timeout",
                     "-o", "--output",
                     "-t", "--type", "-c", "--command", "-r", "--repeat", "-d", "--depth", "-y", "--ymmetry",
                     "--symmetry", "-u", "--unrolls", "-s", "--solver" -> true;
                default -> false;
            };
            int last = i;
            String v = inline;
            if (takesValue && v == null) {
                if (i + 1 >= args.length) throw new UsageException(a + " needs a value");
                last = i + 1;
                v = args[last];
            }
            switch (a) {
                // runner options
                case "--engine" -> engine = v;
                case "--batch-size" -> settings = settings.withBatchSize(number(v, a));
                case "--min-shared-ms" -> settings = settings.withMinSharedMs(number(v, a));
                case "--no-solve-limit" -> settings = settings.withSolveLimit(false);
                case "--json" -> json = v;
                case "--timeout" -> timeoutMs = seconds(v, a);
                case "--known-failures" -> known.load(v);
                case "--solutions" -> solutions = v;
                case "--no-check-models" -> settings = settings.withCheckModels(false);
                case "--no-color" -> color = false;
                case "--verbose" -> verbose = true;
                case "--debug-groups" -> settings = settings.withVerbose(true);
                // options with the names of `alloy exec`
                case "-o", "--output" -> output = v;
                case "-t", "--type" -> type = v;
                case "-c", "--command" -> commandFilter = v;
                case "-r", "--repeat" -> repeat = number(v, a);
                case "-d", "--depth" -> depth = number(v, a);
                case "-y", "--ymmetry", "--symmetry" -> symmetry = number(v, a);
                case "-u", "--unrolls" -> unrolls = number(v, a);
                case "-s", "--solver" -> solver = v;
                case "-n", "--nooverflow" -> noOverflow = true;
                case "-q", "--quiet" -> quiet = true;
                case "-f", "--force" -> { /* earlier output is always replaced */ }
                case "-e", "--evaluator" -> throw new UsageException("-e/--evaluator (interactive) is not supported by alloy-test");
                case "-h", "--help" -> throw new UsageException(null);
                default -> {
                    if (a.startsWith("-")) throw new UsageException("unknown option " + a);
                    paths.add(args[i]);
                }
            }
            return last;
        }

        CliOptions build() throws UsageException {
            AlloyBatch.Engine e = switch (engine) {
                case "incremental" -> AlloyBatch.Engine.INCREMENTAL;
                case "baseline" -> AlloyBatch.Engine.BASELINE;
                default -> throw new UsageException("--engine must be incremental or baseline");
            };
            Solutions sol = switch (solutions) {
                case "failed" -> Solutions.FAILED;
                case "all" -> Solutions.ALL;
                case "none" -> Solutions.NONE;
                default -> throw new UsageException("--solutions must be failed, all or none");
            };
            if (settings.batchSize() < 0) throw new UsageException("--batch-size must be >= 0");
            if (settings.minSharedMs() < 0) throw new UsageException("--min-shared-ms must be >= 0");
            if (!SolutionFiles.TYPES.contains(type)) throw new UsageException("-t/--type must be one of " + SolutionFiles.TYPES);
            if (repeat < 0) throw new UsageException("-r/--repeat must be >= 0");
            if (paths.isEmpty()) throw new UsageException("no PATH given");

            A4Options alloy = new A4Options();
            alloy.noOverflow = noOverflow;
            if (unrolls != null) alloy.unrolls = unrolls;
            if (depth != null) alloy.skolemDepth = depth;
            if (symmetry != null) alloy.symmetry = symmetry;
            if (solver != null) {
                Optional<SATFactory> f = SATFactory.find(solver);
                if (f.isEmpty()) throw new UsageException("no such solver " + solver + "; available: "
                        + SATFactory.getSolvers().stream().map(SATFactory::id).collect(Collectors.joining(", ")));
                alloy.solver = f.get();
            }
            return new CliOptions(List.copyOf(paths), e, settings, json == null ? null : Path.of(json),
                    output == null ? null : Path.of(output), sol, type, commandFilter,
                    repeat == 0 ? Integer.MAX_VALUE : repeat, timeoutMs, quiet, verbose,
                    color && isTerminal() && System.getenv("NO_COLOR") == null, known, alloy);
        }

        /** A positive number of seconds (fractions allowed), in milliseconds. */
        private static long seconds(String s, String option) throws UsageException {
            UsageException u = new UsageException(option + " needs a number of seconds greater than 0, got '" + s + "'");
            try {
                double d = Double.parseDouble(s);
                if (d > 0 && d <= Integer.MAX_VALUE) return Math.max(1, Math.round(d * 1000));
            } catch (NumberFormatException e) {
                u.initCause(e);
            }
            throw u;
        }

        private static int number(String s, String option) throws UsageException {
            try {
                return Integer.parseInt(s);
            } catch (NumberFormatException e) {
                UsageException u = new UsageException(option + " needs a number, got '" + s + "'");
                u.initCause(e);
                throw u;
            }
        }
    }

    /**
     * True if the output goes to a terminal. Since JDK 22, System.console() is not null
     * even when the output is piped, and Console.isTerminal() tells; the jar targets
     * Java 17, so that method is looked up by reflection.
     */
    @SuppressWarnings("SystemConsoleNull")   // the null check is right on JDK 17-21
    static boolean isTerminal() {
        Console console = System.console();
        if (console == null) return false;
        try {
            return (Boolean) Console.class.getMethod("isTerminal").invoke(console);
        } catch (NoSuchMethodException e) {
            return true;    // JDK 17-21: a console exists only on a terminal
        } catch (ReflectiveOperationException e) {
            return false;
        }
    }

    /** Lower-case name of an enum constant, as written in options and output. */
    static String label(Enum<?> e) { return e.name().toLowerCase(Locale.ROOT); }
}
