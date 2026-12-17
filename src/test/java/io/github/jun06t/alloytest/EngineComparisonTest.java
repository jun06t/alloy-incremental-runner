package io.github.jun06t.alloytest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Steps 3-4: both engines on the same files, compared command by command. A command
 * passes only if the shared CNF gives the same answer (and trace length) as standard
 * Alloy, its decoded instance satisfies the command, and the answer matches expect.
 */
class EngineComparisonTest {

    /**
     * Default settings without per-group output, and with rules 2 and 3 off, so that every group
     * of two or more commands is answered on its shared CNF (the fixtures translate in a few ms).
     */
    static final AlloyBatch.Settings DEFAULT =
            new AlloyBatch.Settings(false, true, 0, false, true, false, false, false, 0, false, -1);

    static Stream<String> fixtures() throws IOException {
        return Stream.concat(alsFiles("fixtures/static"), alsFiles("fixtures/temporal"));
    }

    static Stream<String> alsFiles(String dir) throws IOException {
        try (Stream<Path> s = Files.list(Path.of(dir))) {
            List<String> files = s.map(Path::toString).filter(f -> f.endsWith(".als")).sorted().toList();
            return files.stream();
        }
    }

    @ParameterizedTest
    @MethodSource("fixtures")
    void enginesAgreeOnFixtures(String file) {
        assertNoFailures(AlloyBatch.compare(file, DEFAULT));
    }

    @ParameterizedTest
    @ValueSource(strings = {"benchmarks/models/static-020.als", "benchmarks/models/domain-020.als",
            "benchmarks/models/temporal-020.als"})
    void enginesAgreeOnBenchmarkModels(String file) {
        AlloyBatch.Comparison c = AlloyBatch.compare(file, DEFAULT);
        assertNoFailures(c);
        assertTrue(c.sharedTranslations() < c.standardTranslations(),
                "shared CNF should translate less: " + c.sharedTranslations() + " vs " + c.standardTranslations());
    }

    @ParameterizedTest
    @MethodSource("fixtures")
    void batchesOfTwoAgree(String file) {
        assertNoFailures(AlloyBatch.compare(file, DEFAULT.withBatchSize(2)));
    }

    /** If every shared CNF fails, every command runs with standard Alloy and still passes. */
    @ParameterizedTest
    @MethodSource("fixtures")
    void failedSharedCnfFallsBackToStandardAlloy(String file) {
        AlloyBatch.Comparison c = AlloyBatch.compare(file, DEFAULT.withFailShared(true));
        assertNoFailures(c);
        assertEquals(0, countEngine(c, AlloyBatch.Engine.INCREMENTAL), "no command should be answered on a shared CNF");
    }

    /** Rule 1: a group of one command is not shared. */
    @ParameterizedTest
    @MethodSource("fixtures")
    void groupsOfOneRunWithStandardAlloy(String file) {
        AlloyBatch.Comparison c = AlloyBatch.compare(file, DEFAULT.withBatchSize(1));
        assertNoFailures(c);
        assertEquals(0, countEngine(c, AlloyBatch.Engine.INCREMENTAL));
    }

    /** Rule 2: when standard Alloy is quicker than the threshold for one command, the group runs with it. */
    @ParameterizedTest
    @MethodSource("fixtures")
    void cheapSharedTranslationRunsWithStandardAlloy(String file) {
        AlloyBatch.Comparison c = AlloyBatch.compare(file, DEFAULT.withMinSharedMs(Integer.MAX_VALUE));
        assertNoFailures(c);
        assertEquals(0, countEngine(c, AlloyBatch.Engine.INCREMENTAL));
    }

    /** Rule 3: a command whose solves are over the limit is answered again by standard Alloy. */
    @ParameterizedTest
    @MethodSource("fixtures")
    void solveOverTheLimitRunsWithStandardAlloy(String file) {
        AlloyBatch.Comparison c = AlloyBatch.compare(file, DEFAULT.withExpireFromLength(0));
        assertNoFailures(c);
        assertEquals(0, countEngine(c, AlloyBatch.Engine.INCREMENTAL));
    }

    /**
     * Rule 3 at a later trace length: commands SAT at length 1 keep their shared-CNF answer, the
     * others are answered by standard Alloy from the shortest length on, with the same answers
     * and trace lengths.
     */
    @Test
    void solveOverTheLimitAtALaterLengthKeepsAnswersAndLengths() throws IOException {
        long shared = 0;
        long standard = 0;
        for (String file : alsFiles("fixtures/temporal").toList()) {
            AlloyBatch.Comparison c = AlloyBatch.compare(file, DEFAULT.withExpireFromLength(2));
            assertNoFailures(c);
            shared += countEngine(c, AlloyBatch.Engine.INCREMENTAL);
            standard += countEngine(c, AlloyBatch.Engine.STANDARD);
        }
        assertTrue(shared > 0, "some commands should be SAT at length 1 on the shared CNF");
        assertTrue(standard > 0, "some commands should go on to length 2 and be handed over");
    }

    /** Rules 2 and 3 measure the first command of each chunk with standard Alloy; a chunk of two then leaves one. */
    @ParameterizedTest
    @MethodSource("fixtures")
    void measuredChunkOfTwoLeavesOneForStandardAlloy(String file) {
        AlloyBatch.Comparison c = AlloyBatch.compare(file, DEFAULT.withSolveLimit(true).withBatchSize(2));
        assertNoFailures(c);
        assertEquals(0, countEngine(c, AlloyBatch.Engine.INCREMENTAL));
    }

    /** The default rules (as the CLI runs them) change which engine answers, never the answer. */
    @ParameterizedTest
    @MethodSource("fixtures")
    void defaultRulesKeepTheAnswers(String file) {
        assertNoFailures(AlloyBatch.compare(file, DEFAULT.withMinSharedMs(AlloyBatch.Settings.MIN_SHARED_MS)
                .withSolveLimit(true)));
    }

    static long countEngine(AlloyBatch.Comparison c, AlloyBatch.Engine engine) {
        return c.commands().stream().filter(x -> x.engine == engine).count();
    }

    /** Negative control: with the selector mapping rotated, the comparison must find wrong answers. */
    @Test
    void corruptedSelectorMappingIsDetected() throws IOException {
        long failures = fixtures()
                .mapToLong(f -> AlloyBatch.compare(f, DEFAULT.withCorruptMapping(true)).failures().size())
                .sum();
        assertTrue(failures > 0, "a corrupted selector mapping must give wrong answers");
    }

    /** One expect value is flipped on purpose: the engines agree, and exactly that command fails. */
    @Test
    void wrongExpectIsReported() {
        AlloyBatch.Comparison c = AlloyBatch.compare("benchmarks/sanity/expect-mismatch.als", DEFAULT);
        List<AlloyBatch.Cmd> failures = c.failures();
        assertEquals(1, failures.size(), describe(failures));
        AlloyBatch.Cmd f = failures.get(0);
        assertEquals(f.baseline, f.incremental, "the engines must agree");
        assertNull(f.error, "no error expected");
    }

    static void assertNoFailures(AlloyBatch.Comparison c) {
        List<AlloyBatch.Cmd> failures = c.failures();
        assertTrue(failures.isEmpty(), describe(failures));
    }

    static String describe(List<AlloyBatch.Cmd> cmds) {
        return cmds.stream()
                .map(c -> c.file + " #" + c.index + " " + c.command.label + ": expect " + c.expect()
                        + ", standard " + c.baseline + ", shared " + c.incremental
                        + ", length " + c.baselineLength + "/" + c.length + ", model " + (c.modelOk ? "ok" : "NG")
                        + (c.error == null ? "" : ", error " + c.error))
                .collect(Collectors.joining("\n", "failing commands:\n", ""));
    }
}
