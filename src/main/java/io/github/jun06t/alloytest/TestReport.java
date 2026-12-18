package io.github.jun06t.alloytest;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import aQute.lib.json.JSONCodec;

/**
 * What {@code alloy-test run} prints: one line per file, the details of the commands that
 * need attention, a summary, and optionally a table of every command and a JSON report.
 */
final class TestReport {
    private final CliOptions options;
    private final PrintStream out;

    TestReport(CliOptions options, PrintStream out) {
        this.options = options;
        this.out = out;
    }

    /** {@code file .F.x ok (4)}: one mark per command. */
    void progressLine(String file, List<AlloyTest.Row> rows) {
        StringBuilder marks = new StringBuilder(rows.size() * 10);
        for (AlloyTest.Row r : rows) {
            String mark = switch (r.status()) {
                case PASS -> ".";
                case FAIL -> "F";
                case XFAIL -> "x";
                case XPASS -> "X";
                case ERROR -> "E";
                case NOEXPECT -> "?";
            };
            marks.append(paint(mark, r.status()));
        }
        boolean bad = rows.stream().anyMatch(AlloyTest.Row::failed);
        long n = rows.stream().filter(AlloyTest.Row::isCommand).count();
        out.println(shown(file) + " " + marks + " "
                + (bad ? paint("FAIL", AlloyTest.Status.FAIL) : paint("ok", AlloyTest.Status.PASS)) + " (" + n + ")");
    }

    /** Every command that is not PASS or NOEXPECT, with what went wrong and where its solution file is. */
    void details(List<AlloyTest.Row> rows) {
        List<AlloyTest.Row> shown = rows.stream()
                .filter(r -> r.status() != AlloyTest.Status.PASS && r.status() != AlloyTest.Status.NOEXPECT).toList();
        if (shown.isEmpty()) return;
        out.println();
        for (AlloyTest.Row r : shown) {
            String where = shown(r.file()) + (r.line() > 0 ? ":" + r.line() : "");
            String name = r.isCommand() ? "  " + shown(r.command()) : "";
            out.println(paint(String.format("%-5s", r.status()), r.status()) + " " + where + name);
            String reason = r.knownFailure() == null || r.knownFailure().isEmpty() ? "" : shown(r.knownFailure());
            switch (r.status()) {
                case FAIL, XFAIL -> {
                    String len = r.traceLength() > 0 ? " (trace length " + r.traceLength() + ")" : "";
                    String why = r.status() == AlloyTest.Status.XFAIL
                            ? "  [known failure" + (reason.isEmpty() ? "" : ": " + reason) + "]" : "";
                    out.println("      expected " + r.expect() + ", got " + r.actual() + len + why);
                }
                case XPASS -> out.println("      matched expect (" + r.expect() + ") but is in --known-failures"
                        + (reason.isEmpty() ? "" : " (" + reason + ")") + "; remove it from the list");
                case ERROR -> out.println("      " + shown(r.error()));
                default -> { /* PASS and NOEXPECT are not shown */ }
            }
            String what = "check".equals(r.kind()) ? "counterexample" : "instance";
            for (String p : r.solutions()) out.println("      " + what + ": " + shown(p));
            if (r.solutions().isEmpty() && "SAT".equals(r.actual()) && options.output() == null)
                out.println("      (add --output DIR to write the " + what + ")");
            if (r.fallbackReason() != null) out.println("      ran with standard Alloy: " + shown(r.fallbackReason()));
        }
    }

    /** {@code N commands in M files: ...} and a line with time, engine and translations. */
    void summary(List<String> files, List<AlloyTest.Row> rows, AlloyBatch.Stats st, double totalMs, double solutionMs) {
        long cmds = rows.stream().filter(AlloyTest.Row::isCommand).count();
        StringBuilder sb = new StringBuilder(128)
                .append(cmds).append(" commands in ").append(files.size()).append(files.size() == 1 ? " file: " : " files: ")
                .append(count(rows, AlloyTest.Status.PASS)).append(" passed, ")
                .append(paintCount(count(rows, AlloyTest.Status.FAIL), "failed", AlloyTest.Status.FAIL));
        for (var e : List.of(Map.entry(AlloyTest.Status.XFAIL, "xfail"), Map.entry(AlloyTest.Status.XPASS, "xpass"),
                Map.entry(AlloyTest.Status.ERROR, "errors"), Map.entry(AlloyTest.Status.NOEXPECT, "without expect"))) {
            long n = count(rows, e.getKey());
            if (n > 0 || e.getKey() == AlloyTest.Status.ERROR) sb.append(", ").append(paintCount(n, e.getValue(), e.getKey()));
        }
        out.println();
        out.println(sb);
        long fallback = rows.stream().filter(r -> r.engine() == AlloyBatch.Engine.FALLBACK).count();
        long standard = rows.stream().filter(r -> r.engine() == AlloyBatch.Engine.STANDARD).count();
        StringBuilder info = new StringBuilder(128).append(String.format("%.2fs", totalMs / 1000))
                .append(", engine ").append(CliOptions.label(options.engine()));
        if (AlloyBatch.isSat4j(options.alloy())) info.append(", ").append(st.translations).append(" translations");
        else info.append(", solver ").append(options.alloy().solver.id());
        if (options.engine() == AlloyBatch.Engine.INCREMENTAL)
            info.append(", ").append(st.groups).append(" shared CNFs, ").append(standard).append(" standard, ")
                    .append(fallback).append(" fallback");
        if (solutionMs > 0) info.append(String.format(", %.2fs writing solutions", solutionMs / 1000));
        out.println("(" + info + ")");
    }

    /** --verbose: one line per command. */
    void table(List<AlloyTest.Row> rows) {
        String format = "%-34s %3s %-5s %-28s %-6s %-6s %-8s %-11s %4s %8s%n";
        out.printf(format, "file", "#", "kind", "label", "expect", "actual", "result", "engine", "len", "ms");
        for (AlloyTest.Row r : rows) {
            out.printf(format, tail(shown(r.file()), 34), r.isCommand() ? String.valueOf(r.index()) : "-", r.kind(),
                    tail(shown(r.label()), 28), r.expect(), r.actual(), r.status(), r.engine().label(),
                    r.traceLength() < 0 ? "-" : String.valueOf(r.traceLength()), String.format("%.1f", r.ms()));
        }
    }

    /** --json FILE: options, every row and the summary counts. */
    void writeJson(Path path, List<String> files, List<AlloyTest.Row> rows, AlloyBatch.Stats st, double totalMs,
                   String version, String alloyVersion) throws IOException {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("tool", "alloy-test");
        json.put("version", version);
        json.put("alloyVersion", alloyVersion);
        json.put("engine", CliOptions.label(options.engine()));
        json.put("batchSize", options.settings().batchSize());
        Map<String, Object> alloy = new LinkedHashMap<>();
        alloy.put("solver", options.alloy().solver.id());
        alloy.put("symmetry", options.alloy().symmetry);
        alloy.put("skolemDepth", options.alloy().skolemDepth);
        alloy.put("unrolls", options.alloy().unrolls);
        alloy.put("noOverflow", options.alloy().noOverflow);
        json.put("options", alloy);
        json.put("files", files);
        List<Map<String, Object>> commands = new ArrayList<>();
        for (AlloyTest.Row r : rows) {
            Map<String, Object> c = new LinkedHashMap<>();
            c.put("file", r.file());
            c.put("index", r.index());
            c.put("line", r.line());
            c.put("kind", r.kind());
            c.put("label", r.label());
            c.put("command", r.command());
            c.put("expect", r.expect());
            c.put("actual", r.actual());
            c.put("result", r.status().name());
            c.put("engine", r.engine().label());
            c.put("traceLength", r.traceLength() < 0 ? null : r.traceLength());
            c.put("ms", r.ms());
            c.put("knownFailure", r.knownFailure());
            c.put("solutions", r.solutions());
            c.put("fallbackReason", r.fallbackReason());
            c.put("error", r.error());
            commands.add(c);
        }
        json.put("commands", commands);
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("commands", rows.stream().filter(AlloyTest.Row::isCommand).count());
        for (AlloyTest.Status s : AlloyTest.Status.values()) summary.put(CliOptions.label(s), count(rows, s));
        summary.put("standard", rows.stream().filter(r -> r.engine() == AlloyBatch.Engine.STANDARD).count());
        summary.put("fallback", rows.stream().filter(r -> r.engine() == AlloyBatch.Engine.FALLBACK).count());
        summary.put("translations", st.translations);
        summary.put("groups", st.groups);
        summary.put("translateMs", st.translateNs / 1e6);
        summary.put("solveMs", st.solveNs / 1e6);
        summary.put("totalMs", totalMs);
        json.put("summary", summary);

        if (path.getParent() != null) Files.createDirectories(path.getParent());
        try {
            new JSONCodec().enc().indent("  ").writeDefaults().to(path.toFile()).put(json).close();
        } catch (Exception e) {   // JSONCodec declares throws Exception
            throw new IOException("writing " + path + ": " + e, e);
        }
    }

    private static long count(List<AlloyTest.Row> rows, AlloyTest.Status s) {
        return rows.stream().filter(r -> r.status() == s).count();
    }

    private String paintCount(long n, String word, AlloyTest.Status s) {
        String t = n + " " + word;
        return n > 0 ? paint(t, s) : t;
    }

    private String paint(String text, AlloyTest.Status s) {
        if (!options.color()) return text;
        String code = switch (s) {
            case PASS -> "32";            // green
            case FAIL, ERROR -> "31";     // red
            case XPASS -> "35";           // magenta
            case XFAIL, NOEXPECT -> "33"; // yellow
        };
        return "\u001b[" + code + "m" + text + "\u001b[0m";
    }

    /**
     * Text from file names, models and lists as it is printed: control characters (ESC and
     * line breaks among them) and the characters that reorder text are written as \\uXXXX,
     * so that they cannot change what the terminal or a CI log shows.
     */
    static String shown(String s) {
        if (s == null) return null;
        StringBuilder sb = null;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            // U+202A..202E and U+2066..2069 are the bidirectional embeddings, overrides and isolates
            boolean hide = Character.isISOControl(c) || (c >= 0x202a && c <= 0x202e) || (c >= 0x2066 && c <= 0x2069);
            if (hide && sb == null) sb = new StringBuilder(s.length() + 16).append(s, 0, i);
            if (hide) sb.append(String.format("\\u%04x", (int) c));
            else if (sb != null) sb.append(c);
        }
        return sb == null ? s : sb.toString();
    }

    private static String tail(String s, int n) { return s.length() <= n ? s : "…" + s.substring(s.length() - n + 1); }
}
