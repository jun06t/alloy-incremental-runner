package io.github.jun06t.alloytest;

import java.util.ArrayList;
import java.util.List;

/**
 * Steps 3-4: runs both engines on .als files and prints a table that compares every
 * command's answer from standard Alloy with the one from the shared CNF.
 *
 * <pre>
 * CompareEngines [--corrupt-mapping] [--batch-size=N] file.als...
 * </pre>
 *
 * Exit code 1 if any answer differs from standard Alloy, differs from its expect, or
 * fails. {@code --corrupt-mapping} is the negative control: the run must then fail.
 * The same checks run as JUnit tests ({@code EngineComparisonTest}); this tool is for
 * benchmarks/run.sh, benchmarks/order_check.py and looking at single files.
 */
public final class CompareEngines {

    public static void main(String[] args) {
        List<String> files = new ArrayList<>();
        AlloyBatch.Settings settings = AlloyBatch.Settings.fromEnv();
        for (String a : args) {
            if ("--corrupt-mapping".equals(a)) settings = settings.withCorruptMapping(true);
            else if (a.startsWith("--batch-size=")) settings = settings.withBatchSize(Integer.parseInt(a.substring(13)));
            else files.add(a);
        }
        if (settings.corruptMapping()) System.out.println("NEGATIVE CONTROL: selector mapping is rotated on purpose");
        if (files.isEmpty()) {
            System.err.println("usage: CompareEngines [--corrupt-mapping] [--batch-size=N] file.als...");
            System.exit(2);
        }
        List<AlloyBatch.Cmd> all = new ArrayList<>();
        int standard = 0;
        int shared = 0;
        for (String file : files) {
            System.out.println("== " + file);
            AlloyBatch.Comparison c = AlloyBatch.compare(file, settings);
            all.addAll(c.commands());
            standard += c.standardTranslations();
            shared += c.sharedTranslations();
        }

        System.out.println();
        String format = "%-22s %3s %-6s %-24s %-6s %-8s %-11s %-7s %-12s %-5s %s%n";
        System.out.printf(format, "file", "#", "kind", "label", "expect", "baseline", "incremental", "length", "engine",
                "model", "result");
        int fail = 0;
        for (AlloyBatch.Cmd c : all) {
            String len = c.baselineLength < 0 && c.length < 0 ? "-" : length(c.baselineLength) + "/" + length(c.length);
            System.out.printf(format, shortName(c.file), c.index, c.command.check ? "check" : "run", c.command.label,
                    c.expect(), sat(c.baseline), sat(c.incremental), len, c.engine.label(), c.modelOk ? "ok" : "NG",
                    c.pass() ? "PASS" : "FAIL");
            if (c.error != null) System.out.println("    error: " + c.error);
            if (c.unsupported != null) System.out.println("    fallback reason: " + c.unsupported);
            if (!c.pass()) fail++;
        }
        System.out.println();
        System.out.println("length: trace length of the SAT instance, standard/shared (temporal only)");
        System.out.println("translations: standard=" + standard + " shared=" + shared + " (plus "
                + all.stream().filter(c -> c.engine != AlloyBatch.Engine.INCREMENTAL).count() + " fallback)");
        if (fail > 0) {
            System.out.println("FAIL: " + fail + " of " + all.size() + " commands");
            System.exit(1);
        }
        System.out.println("OK: all " + all.size() + " commands match standard Alloy and their expect");
    }

    private static String length(int n) { return n < 0 ? "-" : String.valueOf(n); }

    private static String sat(Boolean b) {
        if (b == null) return "-";
        return b ? "SAT" : "UNSAT";
    }

    private static String shortName(String path) {
        int i = path.lastIndexOf('/');
        return i < 0 ? path : path.substring(i + 1);
    }

    private CompareEngines() {}
}
