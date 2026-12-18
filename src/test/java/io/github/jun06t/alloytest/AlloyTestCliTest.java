package io.github.jun06t.alloytest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import aQute.lib.json.JSONCodec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The alloy-test CLI, run in this JVM: exit codes, the stdout report, --json,
 * --known-failures and --output.
 */
class AlloyTestCliTest {

    static final String[] FIXTURES = {"fixtures/static", "fixtures/temporal"};
    static final String[] MODELS = {"benchmarks/models/static-020.als", "benchmarks/models/domain-020.als",
            "benchmarks/models/temporal-020.als"};
    static final String LIBRARY = "fixtures/runner/library.als";
    static final String KNOWN = "fixtures/runner/known-failures.txt";

    @TempDir
    Path tmp;

    /** Exit code and what the CLI printed. */
    record Result(int exit, String out, String err) {}

    static Result run(AlloyBatch.Settings settings, String... args) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int exit;
        try (PrintStream o = new PrintStream(out, true, StandardCharsets.UTF_8);
             PrintStream e = new PrintStream(err, true, StandardCharsets.UTF_8)) {
            exit = AlloyTest.run(settings, o, e, args);
        }
        return new Result(exit, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
    }

    static Result run(String... args) throws IOException {
        return run(EngineComparisonTest.DEFAULT, args);
    }

    static String[] args(Object... parts) {
        List<String> all = new ArrayList<>();
        for (Object p : parts) {
            if (p instanceof String[] a) all.addAll(List.of(a));
            else all.add(String.valueOf(p));
        }
        return all.toArray(String[]::new);
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> json(Path file) throws Exception {
        return (Map<String, Object>) new JSONCodec().dec().from(file.toFile()).get();
    }

    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> commands(Map<String, Object> report) {
        return (List<Map<String, Object>>) report.get("commands");
    }

    @SuppressWarnings("unchecked")
    static long summary(Map<String, Object> report, String key) {
        return ((Number) ((Map<String, Object>) report.get("summary")).get(key)).longValue();
    }

    /** What must be the same for both engines: file, index, answer, result, trace length. */
    static List<List<Object>> answers(Map<String, Object> report) {
        return commands(report).stream()
                .map(c -> List.of(c.get("file"), c.get("index"), c.get("actual"), c.get("result"),
                        String.valueOf(c.get("traceLength"))))
                .toList();
    }

    @Test
    void enginesGiveTheSameResultsAndSharedCnfTranslatesLess() throws Exception {
        Path inc = tmp.resolve("inc.json");
        Path base = tmp.resolve("base.json");
        assertEquals(0, run(args("run", "--engine", "incremental", "--json", inc, FIXTURES, MODELS)).exit());
        assertEquals(0, run(args("run", "--engine", "baseline", "--json", base, FIXTURES, MODELS)).exit());
        Map<String, Object> a = json(inc);
        Map<String, Object> b = json(base);
        assertEquals(answers(b), answers(a));
        assertTrue(summary(a, "translations") < summary(b, "translations"),
                "translations: incremental " + summary(a, "translations") + ", baseline " + summary(b, "translations"));
    }

    /** Alloy options reach both engines, and the engines still agree. */
    @ParameterizedTest
    @ValueSource(strings = {"-y 0", "-d 1", "-n", "-u 2"})
    void alloyOptionsKeepTheEnginesInAgreement(String options) throws Exception {
        String[] opts = options.split(" ");
        Path inc = tmp.resolve("inc.json");
        Path base = tmp.resolve("base.json");
        run(args("run", opts, "--engine", "incremental", "--json", inc, FIXTURES));
        run(args("run", opts, "--engine", "baseline", "--json", base, FIXTURES));
        Map<String, Object> a = json(inc);
        Map<String, Object> b = json(base);
        assertEquals(answers(b), answers(a));
        assertEquals(b.get("options"), a.get("options"));
    }

    @Test
    void wrongExpectIsOneFail() throws Exception {
        Path report = tmp.resolve("r.json");
        assertEquals(1, run("run", "--json", report.toString(), "benchmarks/sanity/expect-mismatch.als").exit());
        assertEquals(1, summary(json(report), "fail"));
        assertEquals(0, summary(json(report), "error"));
    }

    /** A parse error is an ERROR row for the file, never an UNSAT answer. */
    @Test
    void parseErrorIsAnError() throws Exception {
        Path report = tmp.resolve("r.json");
        assertEquals(1, run("run", "--json", report.toString(), "fixtures/errors/parse-error.als").exit());
        assertEquals(List.of("ERROR"), commands(json(report)).stream().map(c -> c.get("result")).toList());
    }

    @Test
    void failedSharedCnfFallsBackAndPasses() throws Exception {
        Path report = tmp.resolve("r.json");
        Result r = run(EngineComparisonTest.DEFAULT.withFailShared(true), args("run", "--json", report, FIXTURES));
        assertEquals(0, r.exit(), r.out());
        Map<String, Object> j = json(report);
        // Groups of one run with standard Alloy by rule 1 (standard); every other command falls back.
        assertEquals(summary(j, "commands"), summary(j, "fallback") + summary(j, "standard"));
        assertTrue(summary(j, "fallback") > 0);
        assertEquals(0, summary(j, "fail") + summary(j, "error"));
    }

    @Test
    void knownFailuresGiveXfailAndXpassAndFailedSolutionFiles() throws Exception {
        Path out = tmp.resolve("out");
        Path report = tmp.resolve("r.json");
        Result r = run("run", "--no-color", "--known-failures", KNOWN, "-o", out.toString(), "--json", report.toString(),
                LIBRARY);
        assertEquals(1, r.exit());
        assertTrue(r.out().contains(LIBRARY + " F.xX.F FAIL (6)"), r.out());
        assertTrue(r.out().contains("6 commands in 1 file: 2 passed, 2 failed, 1 xfail, 1 xpass, 0 errors"), r.out());

        Map<String, Object> results = new LinkedHashMap<>();
        for (Map<String, Object> c : commands(json(report))) results.put((String) c.get("label"), c.get("result"));
        assertEquals(Map.of("EveryBookHasLoan", "FAIL", "NoDoubleLoan", "PASS", "LoanExists", "XFAIL",
                "NoLoanAtAll", "XPASS", "OverdueNeedsLoan", "PASS", "ImpossibleLoan", "FAIL"), results);
        assertEquals(0, summary(json(report), "fallback"));

        // --solutions failed (default): solution files only for SAT commands that are FAIL, XFAIL or XPASS
        assertEquals(List.of("EveryBookHasLoan-solution-0.md", "LoanExists-solution-0.md", "NoLoanAtAll-solution-0.md",
                "receipt.json"), names(out));
        Map<String, Object> satisfiable = new LinkedHashMap<>();
        @SuppressWarnings("unchecked")
        Map<String, Map<String, Object>> receiptCommands = (Map<String, Map<String, Object>>) json(out.resolve("receipt.json")).get("commands");
        receiptCommands.forEach((label, c) -> {
            @SuppressWarnings("unchecked")
            Map<String, Object> extra = (Map<String, Object>) c.get("alloyTest");
            satisfiable.put(label, extra.get("satisfiable"));
        });
        assertEquals(Map.of("EveryBookHasLoan", true, "NoDoubleLoan", false, "LoanExists", true, "NoLoanAtAll", true,
                "OverdueNeedsLoan", false, "ImpossibleLoan", false), satisfiable);
    }

    /** A known-failures entry for a command that is not in the file is an ERROR. */
    @Test
    void staleKnownFailureIsAnError() throws Exception {
        Path list = tmp.resolve("stale.txt");
        Files.writeString(list, LIBRARY + " NoSuchCommand stale\n");
        Path report = tmp.resolve("r.json");
        assertEquals(1, run("run", "--known-failures", list.toString(), "--json", report.toString(), "-c", "No*", LIBRARY).exit());
        Map<String, Object> j = json(report);
        assertEquals(List.of(2L, 2L, 1L), List.of(summary(j, "commands"), summary(j, "pass"), summary(j, "error")));
    }

    private static final String MODEL = "sig A {}\nrun {some A} for 2 expect 1\n";

    /** Control characters of a file name and of a known-failures reason are printed as \\uXXXX. */
    @Test
    void controlCharactersAreEscaped() throws Exception {
        Path dir = Files.createDirectories(tmp.resolve("control"));
        Path model = dir.resolve("a\u001b[2J\nFAKE ok.als");
        Files.writeString(model, "sig A {}\nrun r {some A} for 2 expect 0\n");
        Path known = dir.resolve("known.txt");
        // The list names the file by a path without white space: a link to the model.
        Path link = dir.resolve("link.als");
        Files.createSymbolicLink(link, model);
        Files.writeString(known, link + " r why\u001b[31m\n");
        Result r = run("run", "--no-color", "--verbose", "--known-failures", known.toString(), model.toString(), link.toString());
        assertEquals(1, r.exit, r.out);
        assertFalse(r.out.contains("\u001b"), r.out);
        assertFalse(r.out.contains("\nFAKE ok"), r.out);
        assertTrue(r.out.contains("a\\u001b[2J\\u000aFAKE ok.als"), r.out);
        assertTrue(r.out.contains("[known failure: why\\u001b[31m]"), r.out);
        assertEquals("a\\u202eb", TestReport.shown("a\u202eb"));
        assertEquals("plain", TestReport.shown("plain"));
    }

    @Test
    void timeoutNeedsPositiveSeconds() throws Exception {
        for (String v : List.of("0", "-1", "soon")) {
            Result r = run("run", "--timeout", v, "fixtures/static/owner.als");
            assertEquals(2, r.exit, v);
            assertTrue(r.err.contains("--timeout needs a number of seconds greater than 0"), r.err);
        }
        assertEquals(0, run("run", "--timeout=600", "fixtures/static/owner.als").exit);
    }

    /** A file named "...als" would get OUTPUT/.. as its directory: nothing is deleted or written there. */
    @Test
    void outputDirectoryNeverLeavesOutput() throws Exception {
        Path models = Files.createDirectories(tmp.resolve("escape/models"));
        Files.writeString(models.resolve("a.als"), MODEL);
        Files.writeString(models.resolve("...als"), MODEL);
        Files.writeString(models.resolve(".als"), MODEL);
        Path parent = Files.createDirectories(tmp.resolve("escape/outroot"));
        Files.writeString(parent.resolve("receipt.json"), "keep");
        Files.writeString(parent.resolve("x-solution-0.txt"), "keep");
        Path out = parent.resolve("out");
        Result r = run("run", "--no-color", "--solutions", "all", "-t", "text", "-o", out.toString(), models.toString());
        assertEquals(1, r.exit, r.out);
        assertTrue(r.out.contains("3 commands in 3 files: 3 passed, 0 failed, 2 errors"), r.out);
        assertTrue(r.out.contains("the file name gives no output directory under"), r.out);
        assertEquals("keep", Files.readString(parent.resolve("receipt.json")));
        assertEquals("keep", Files.readString(parent.resolve("x-solution-0.txt")));
        assertEquals(List.of("receipt.json", "run$1-solution-0.txt"), names(out.resolve("a")));
        assertEquals(List.of("a"), names(out));
    }

    /** Files outside the current directory are named by their file name: the second x.als does not replace the first. */
    @Test
    void outputDirectoryIsUsedByOneFile() throws Exception {
        Path a = Files.createDirectories(tmp.resolve("same/a"));
        Path b = Files.createDirectories(tmp.resolve("same/b"));
        Files.writeString(a.resolve("x.als"), MODEL);
        Files.writeString(b.resolve("x.als"), "sig B {}\nrun {some B} for 2 expect 1\n");
        Path out = tmp.resolve("same/out");
        Result r = run("run", "--no-color", "--solutions", "all", "-t", "text", "-o", out.toString(), a.toString(), b.toString());
        assertEquals(1, r.exit, r.out);
        assertTrue(r.out.contains("is already the output directory of another file"), r.out);
        assertTrue(Files.readString(out.resolve("x/receipt.json")).contains("\"A\""));
    }

    /** A symbolic link below OUTPUT is not followed. */
    @Test
    void outputDirectoryDoesNotFollowLinks() throws Exception {
        Path models = Files.createDirectories(tmp.resolve("link/models"));
        Files.writeString(models.resolve("a.als"), MODEL);
        Path elsewhere = Files.createDirectories(tmp.resolve("link/elsewhere"));
        Path out = Files.createDirectories(tmp.resolve("link/out"));
        Files.createSymbolicLink(out.resolve("a"), elsewhere);
        Result r = run("run", "--no-color", "--solutions", "all", "-o", out.toString(), models.toString());
        assertEquals(1, r.exit, r.out);
        assertTrue(r.out.contains("is a symbolic link"), r.out);
        assertEquals(List.of(), names(elsewhere));
    }

    /** The "/" of a qualified label (L/p) does not make a subdirectory. */
    @Test
    void qualifiedLabelStaysInOutputDirectory() throws Exception {
        Path dir = Files.createDirectories(tmp.resolve("qualified/sub"));
        Files.writeString(dir.resolve("lib.als"), "module sub/lib\nsig A {}\npred p { some A }\n");
        Path main = dir.resolveSibling("main.als");
        Files.writeString(main, "open sub/lib as L\nrun L/p for 3 expect 1\n");
        Path out = tmp.resolve("qualified/out");
        Result r = run("run", "--no-color", "--solutions", "all", "-t", "text", "-o", out.toString(), main.toString());
        assertEquals(0, r.exit, r.out);
        assertEquals(List.of("L.p-solution-0.txt", "receipt.json"), names(out));
    }

    /** Several files: one directory per file; a rerun replaces only receipt.json and solution files. */
    @Test
    void outputDirectoryPerFileKeepsOtherFiles() throws Exception {
        Path out = tmp.resolve("multi");
        Path library = out.resolve("fixtures/runner/library");
        Files.createDirectories(library);
        Files.createFile(out.resolve("keep.txt"));
        Files.createFile(library.resolve("Old-solution-0.md"));
        run("run", "--known-failures", KNOWN, "-o", out.toString(), "fixtures/runner", "fixtures/static/owner.als");
        assertEquals(List.of("EveryBookHasLoan-solution-0.md", "LoanExists-solution-0.md", "NoLoanAtAll-solution-0.md",
                "receipt.json"), names(library));
        assertEquals(List.of("receipt.json"), names(out.resolve("fixtures/static/owner")));
        assertTrue(Files.exists(out.resolve("keep.txt")));
    }

    /**
     * Solution files written from the solution standard Alloy found while answering a command
     * (engine standard) equal those of a command solved again after the shared CNF answered it.
     * -r 3 also checks the next solutions and traces.
     */
    @ParameterizedTest
    @ValueSource(strings = {"text", "xml", "json"})
    void solutionsOfStandardAnswersEqualSolvedAgain(String type) throws Exception {
        Path reused = tmp.resolve("reused");
        Path again = tmp.resolve("again");
        Path report = tmp.resolve("r.json");
        String[] common = args("run", "--solutions", "all", "-r", "3", "-t", type, FIXTURES, LIBRARY);
        run(args(common, "--min-shared-ms", Integer.MAX_VALUE, "-o", reused.toString(), "--json", report.toString()));
        assertEquals(0, summary(json(report), "groups"));
        run(args(common, "-o", again.toString(), "--json", report.toString()));
        assertTrue(summary(json(report), "groups") > 0);

        Map<String, String> a = solutionFiles(reused);
        assertTrue(a.size() > 10, a.keySet().toString());
        assertEquals(a, solutionFiles(again));
    }

    /**
     * jobs.als has four commands labelled NothingEverDone, with 4, 2, 3 and 1 steps. As with alloy exec,
     * the solution file is that of the last SAT command in the file (3 steps). With the probe (rule 2),
     * standard Alloy answers the 4-step command first and the shared CNF the 3-step one, so writing
     * as soon as standard Alloy answers would leave the 4-step solution. The xml type names the command.
     */
    @Test
    void sharedLabelKeepsTheSolutionOfTheLastCommand() throws Exception {
        Path out = tmp.resolve("jobs");
        run(EngineComparisonTest.DEFAULT.withMinSharedMs(1), "run", "--solutions", "all", "-t", "xml",
                "-o", out.toString(), "fixtures/temporal/jobs.als");
        String xml = Files.readString(out.resolve("NothingEverDone-solution-0.xml"));
        assertTrue(xml.contains("but 3 steps") && !xml.contains("but 4 steps"), xml);
    }

    /** Fields of JSON solution files that change on every run (as in scripts/compare_exec_output.py). */
    static final String VOLATILE = "(\"(?:duration|localtime|utctime|timezone|timestamp)\"):(?:\"[^\"]*\"|[0-9]+)";

    /** Relative path to content of every solution file under dir, without the fields that change on every run. */
    static Map<String, String> solutionFiles(Path dir) throws IOException {
        Map<String, String> files = new java.util.TreeMap<>();
        try (Stream<Path> s = Files.walk(dir)) {
            for (Path p : s.filter(p -> p.getFileName().toString().contains("-solution-")).toList())
                files.put(dir.relativize(p).toString(), Files.readString(p).replaceAll(VOLATILE, "$1:0"));
        }
        return files;
    }

    /** One .als file: receipt.json goes into DIR itself, as with alloy exec. */
    @Test
    void outputForOneFileGoesIntoDir() throws Exception {
        Path out = tmp.resolve("one");
        run("run", "-o", out.toString(), "fixtures/static/owner.als");
        assertEquals(List.of("receipt.json"), names(out));
    }

    /**
     * rooms.als: two checks declare a variable over a set (all rs: set Room, all r: lone Room) in a
     * temporal model. They run with standard Alloy; the other two checks of the group share the CNF,
     * and nothing falls back.
     */
    @Test
    void higherOrderGoalsRunWithStandardAlloyAndTheOthersShare() throws Exception {
        Path report = tmp.resolve("r.json");
        Result r = run("run", "--no-color", "--json", report.toString(), "fixtures/temporal/rooms.als");
        assertEquals(0, r.exit(), r.out());
        assertEquals(Map.of("SwitchedRoomsAreOn", "standard UNSAT", "OneRoomIsOn", "standard UNSAT",
                "OnStaysOn", "incremental UNSAT", "OnGrows", "incremental UNSAT", "NeverOn", "standard SAT 1",
                "SomeRoomTurnsOn", "incremental SAT 2"), outcomes(json(report)));
        assertEquals(0, summary(json(report), "fallback"));
        assertEquals(1, summary(json(report), "groups"));
    }

    /**
     * rooms_fact.als: a fact declares a variable over a set. Checking a SAT answer of the shared
     * CNF evaluates it and fails; that command runs with standard Alloy (fallback), and the UNSAT
     * commands keep their answers from the shared CNF.
     */
    @Test
    void failedCheckOfOneAnswerFallsBackForThatCommandOnly() throws Exception {
        Path report = tmp.resolve("r.json");
        Result r = run("run", "--no-color", "--json", report.toString(), "fixtures/temporal/rooms_fact.als");
        assertEquals(0, r.exit(), r.out());
        assertEquals(Map.of("OnStaysOn", "incremental UNSAT", "OnGrows", "incremental UNSAT",
                "SomeRoomTurnsOn", "fallback SAT 2", "AllRoomsOn", "fallback SAT 1"), outcomes(json(report)));
        assertEquals(1, summary(json(report), "groups"));
    }

    /** Label to "engine actual [traceLength]" for every command of a --json report. */
    static Map<String, String> outcomes(Map<String, Object> report) {
        Map<String, String> m = new LinkedHashMap<>();
        for (Map<String, Object> c : commands(report)) {
            Object len = c.get("traceLength");
            String suffix = len == null || ((Number) len).intValue() < 0 ? "" : " " + len;
            m.put((String) c.get("label"), c.get("engine") + " " + c.get("actual") + suffix);
        }
        return m;
    }

    @ParameterizedTest
    @ValueSource(strings = {"run --engine nope fixtures", "run -e fixtures/static", "run -s no-such-solver fixtures/static",
            "run -r x fixtures/static", "run --min-shared-ms -1 fixtures/static", "run --solutions some fixtures/static", "run", "exec fixtures/static",
            "run no-such-dir"})
    void usageErrorsExitWith2(String line) throws IOException {
        Result r = run(line.split(" "));
        assertEquals(2, r.exit(), r.err());
        assertTrue(r.err().contains("usage: alloy-test run"), r.err());
    }

    /** --min-shared-ms: with a huge threshold every command runs with standard Alloy, with the same results. */
    @Test
    void minSharedMsSendsCheapGroupsToStandardAlloy() throws Exception {
        Path shared = tmp.resolve("shared.json");
        Path standard = tmp.resolve("standard.json");
        assertEquals(0, run(args("run", "--json", shared, FIXTURES)).exit());
        assertEquals(0, run(args("run", "--min-shared-ms", "100000000", "--json", standard, FIXTURES)).exit());
        Map<String, Object> a = json(shared);
        Map<String, Object> b = json(standard);
        assertEquals(answers(a), answers(b));
        assertEquals(summary(b, "commands"), summary(b, "standard"));
        assertTrue(summary(a, "standard") < summary(a, "commands"));
    }

    /** --no-solve-limit with --min-shared-ms 0: only groups of one run with standard Alloy. */
    @Test
    void noSolveLimitSharesEveryGroupOfTwoOrMore() throws Exception {
        Path limited = tmp.resolve("limited.json");
        Path free = tmp.resolve("free.json");
        assertEquals(0, run(args("run", "--min-shared-ms", "100", "--json", limited, FIXTURES)).exit());
        assertEquals(0, run(args("run", "--min-shared-ms", "0", "--no-solve-limit", "--json", free, FIXTURES)).exit());
        assertEquals(answers(json(limited)), answers(json(free)));
        Map<String, Object> f = json(free);
        assertTrue(summary(f, "standard") < summary(f, "commands") / 2, "most commands should be shared");
    }

    @Test
    void helpExitsWith0() throws IOException {
        assertEquals(0, run("run", "--help").exit());
    }

    @Test
    void versionNamesTheAlloyVersion() throws IOException {
        Result r = run("--version");
        assertEquals(0, r.exit());
        assertTrue(r.out().contains("Alloy 6.2.0"), r.out());
    }

    static List<String> names(Path dir) throws IOException {
        try (Stream<Path> s = Files.list(dir)) {
            return s.map(p -> p.getFileName().toString()).sorted().toList();
        }
    }
}
