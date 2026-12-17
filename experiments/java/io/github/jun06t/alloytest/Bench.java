package io.github.jun06t.alloytest;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.ToLongFunction;

import edu.mit.csail.sdg.alloy4.A4Reporter;
import edu.mit.csail.sdg.parser.CompModule;
import edu.mit.csail.sdg.parser.CompUtil;
import edu.mit.csail.sdg.translator.A4Options;

/**
 * Step 5: time one engine on one Alloy file in this JVM.
 *
 * <pre>
 * Bench --engine=standard|incremental [--warmup=2] [--runs=5] [--batch-size=N] file.als
 * </pre>
 *
 * Each run parses the file once (parse time is reported separately) and runs
 * every command with the chosen engine:
 * <ul>
 * <li>standard: {@code TranslateAlloyToKodkod.execute_command} per command, Alloy's
 *     default SAT4J solver (counted and timed by CountingSat4jFactory)</li>
 * <li>incremental: shared CNFs per group of commands with identical bounds and
 *     options (AlloyBatch.runIncremental), without model checks</li>
 * </ul>
 * Warmup runs are not reported. The output is one JSON line with the median of
 * each timing over the measured runs, the counters of the last run, and the
 * answers ("S"/"U"/"E" per command) so that engines can be compared.
 */
public final class Bench {

    record Run(long parseNs, AlloyBatch.Stats st) {}

    public static void main(String[] args) throws Exception {
        String engine = null;
        String file = null;
        int warmup = 2;
        int runs = 5;
        Integer skolemDepth = null;
        // Step 5 measures the shared CNF itself, so rules 2 and 3 (standard Alloy when sharing would
        // not save time) are off: every group of two or more commands shares one CNF.
        AlloyBatch.Settings settings = AlloyBatch.Settings.fromEnv().withVerbose(false).withCheckModels(false)
                .withMinSharedMs(0).withSolveLimit(false);
        for (String a : args) {
            if (a.startsWith("--engine=")) engine = a.substring(9);
            else if (a.startsWith("--warmup=")) warmup = Integer.parseInt(a.substring(9));
            else if (a.startsWith("--runs=")) runs = Integer.parseInt(a.substring(7));
            else if (a.startsWith("--batch-size=")) settings = settings.withBatchSize(Integer.parseInt(a.substring(13)));
            else if (a.startsWith("--skolem-depth=")) skolemDepth = Integer.parseInt(a.substring(15));
            else file = a;
        }
        if (file == null || !("standard".equals(engine) || "incremental".equals(engine))) {
            System.err.println("usage: Bench --engine=standard|incremental [--warmup=2] [--runs=5] [--batch-size=N] file.als");
            System.exit(2);
        }

        List<Run> measured = new ArrayList<>();
        String answers = "";
        int commands = 0;
        int sat = 0;
        int unsat = 0;
        int errors = 0;
        for (int i = 0; i < warmup + runs; i++) {
            long p0 = System.nanoTime();
            CompModule module = CompUtil.parseEverything_fromFile(A4Reporter.NOP, null, file);
            long parseNs = System.nanoTime() - p0;
            List<AlloyBatch.Cmd> cmds = AlloyBatch.commands(file, module);
            AlloyBatch.Stats st = new AlloyBatch.Stats();
            A4Options opt = new A4Options();
            if (skolemDepth != null) opt.skolemDepth = skolemDepth;
            if ("standard".equals(engine)) AlloyBatch.runStandard(cmds, module, opt, st);
            else AlloyBatch.runIncremental(cmds, module, opt, st, settings);
            if (i >= warmup) measured.add(new Run(parseNs, st));

            StringBuilder sb = new StringBuilder();
            commands = cmds.size();
            sat = 0;
            unsat = 0;
            errors = 0;
            for (AlloyBatch.Cmd c : cmds) {
                Boolean r = "standard".equals(engine) ? c.baseline : c.incremental;
                if (c.error != null || r == null) { sb.append('E'); errors++; }
                else if (r) { sb.append('S'); sat++; }
                else { sb.append('U'); unsat++; }
            }
            answers = sb.toString();
        }
        AlloyBatch.Stats last = measured.get(measured.size() - 1).st();
        System.out.println("{"
                + q("file") + ":" + q(file) + ","
                + q("engine") + ":" + q(engine) + ","
                + q("batchSize") + ":" + settings.batchSize() + ","
                + q("warmup") + ":" + warmup + "," + q("runs") + ":" + runs + ","
                + q("commands") + ":" + commands + "," + q("sat") + ":" + sat + "," + q("unsat") + ":" + unsat + ","
                + q("errors") + ":" + errors + ","
                + q("translations") + ":" + last.translations + "," + q("groups") + ":" + last.groups + ","
                + q("fallback") + ":" + last.fallback + ","
                + q("maxVars") + ":" + last.maxVars + "," + q("maxClauses") + ":" + last.maxClauses + ","
                + q("parseMs") + ":" + ms(median(measured, Run::parseNs)) + ","
                + q("prepMs") + ":" + ms(median(measured, r -> r.st().prepNs)) + ","
                + q("translateMs") + ":" + ms(median(measured, r -> r.st().translateNs)) + ","
                + q("solveMs") + ":" + ms(median(measured, r -> r.st().solveNs)) + ","
                + q("totalMs") + ":" + ms(median(measured, r -> r.st().totalNs)) + ","
                + q("totalMsAll") + ":" + Arrays.toString(measured.stream().mapToLong(r -> r.st().totalNs).map(x -> x / 1_000_000).toArray()) + ","
                + q("answers") + ":" + q(answers)
                + "}");
    }

    static long median(List<Run> runs, ToLongFunction<Run> f) {
        long[] v = runs.stream().mapToLong(f).sorted().toArray();
        int n = v.length;
        return n % 2 == 1 ? v[n / 2] : (v[n / 2 - 1] + v[n / 2]) / 2;
    }

    static String ms(long ns) { return String.format("%.1f", ns / 1e6); }

    static String q(String s) { return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""; }

    private Bench() {}
}
