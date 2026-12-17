import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import edu.mit.csail.sdg.alloy4.A4Reporter;
import edu.mit.csail.sdg.ast.Command;
import edu.mit.csail.sdg.ast.Expr;
import edu.mit.csail.sdg.ast.ExprConstant;
import edu.mit.csail.sdg.ast.ExprList;
import edu.mit.csail.sdg.ast.Sig;
import edu.mit.csail.sdg.parser.CompModule;
import edu.mit.csail.sdg.parser.CompUtil;
import edu.mit.csail.sdg.translator.A4Options;
import edu.mit.csail.sdg.translator.A4Solution;
import edu.mit.csail.sdg.translator.TranslateAlloyToKodkod;
import kodkod.ast.Formula;
import kodkod.ast.Relation;
import kodkod.engine.Evaluator;
import kodkod.engine.config.ExtendedOptions;
import kodkod.engine.fol2sat.Translation;
import kodkod.engine.fol2sat.Translator;
import kodkod.engine.satlab.SATFactory;
import kodkod.engine.ltl2fol.TemporalTranslator;
import kodkod.instance.Instance;
import kodkod.instance.PardinusBounds;
import kodkod.instance.TemporalInstance;
import kodkod.instance.TupleFactory;
import kodkod.instance.Universe;
import kodkod.util.ints.IntSet;

/**
 * Step 3: run the commands of static Alloy models with one CNF translation per
 * group of commands that share the same Kodkod bounds and options, and compare
 * every answer with standard Alloy ({@code TranslateAlloyToKodkod.execute_command}).
 *
 * <p>Per group: build the frame of the first command (sig/field facts and the
 * module facts), translate each command's goal in that frame, guard goal i with
 * a selector relation, translate once and solve each goal under assumptions.
 * Commands that are not supported yet are run with standard Alloy instead
 * (engine "fallback"); they are never skipped and never counted as UNSAT.
 *
 * <p>Usage: {@code AlloyBatch file.als...}. Exit code 1 if any answer differs
 * from standard Alloy, differs from its {@code expect}, or fails.
 */
public final class AlloyBatch {

    /** One command and everything known about it. */
    static final class Cmd {
        final String file;
        final int index;
        final Command command;
        Expr goal;              // command goal without the module facts
        String unsupported;     // reason for fallback, null if supported
        String groupKey;
        Boolean baseline;       // standard Alloy answer
        Boolean incremental;    // answer from the shared CNF (or fallback)
        String engine = "incremental";
        boolean modelOk = true;
        String error;
        int baselineLength = -1;    // trace length of the standard SAT instance (temporal only)
        int length = -1;            // trace length at which the shared CNF found SAT (temporal only)
        boolean temporal;           // Kodkod options of the command are temporal
        long baselineNs;            // standard Alloy: execute_command time
        long ns;                    // incremental: time in this command's solves; fallback: execute_command time

        Cmd(String file, int index, Command command) {
            this.file = file;
            this.index = index;
            this.command = command;
        }

        String expect() { return command.expects < 0 ? "-" : command.expects == 1 ? "SAT" : "UNSAT"; }

        boolean pass() {
            if (error != null || baseline == null || incremental == null) return false;
            if (!baseline.equals(incremental) || !modelOk) return false;
            if (baselineLength != length) return false;
            return command.expects < 0 || (command.expects == 1) == incremental;
        }
    }

    /** Counters and timings of one engine run (all times in nanoseconds). */
    static final class Stats {
        int translations;      // CNF translations (one per trace length for temporal problems)
        int groups;            // incremental only: shared CNF groups
        int fallback;          // incremental only: commands run with standard Alloy
        long prepNs;           // incremental only: frames, goals, grouping
        long translateNs;      // incremental only: Translator.translate
        long solveNs;          // time inside SAT solve calls
        long totalNs;          // the whole engine run, without parsing
        int maxVars, maxClauses;

        void cnf(int vars, int clauses) {
            maxVars = Math.max(maxVars, vars);
            maxClauses = Math.max(maxClauses, clauses);
        }
    }

    /** Negative control: rotate the selector-to-variable mapping; the run must then FAIL. */
    static boolean corruptMapping = false;
    /** Print per-group lines. */
    static boolean verbose = true;
    /** Check every SAT instance with the Evaluator (off in benchmarks; standard Alloy does no such check). */
    static boolean checkModels = true;
    /** Skolemize each static goal before guarding it (see runGroup). */
    static boolean preSkolemize = !"0".equals(System.getenv("PRE_SKOLEMIZE"));
    /** Max commands per shared CNF; 0 = no limit. */
    static int batchSize = 0;

    public static void main(String[] args) throws Exception {
        List<String> files = new ArrayList<>();
        for (String a : args) {
            if (a.equals("--corrupt-mapping")) corruptMapping = true;
            else if (a.startsWith("--batch-size=")) batchSize = Integer.parseInt(a.substring(13));
            else files.add(a);
        }
        if (corruptMapping) System.out.println("NEGATIVE CONTROL: selector mapping is rotated on purpose");
        if (files.isEmpty()) {
            System.err.println("usage: AlloyBatch [--corrupt-mapping] [--batch-size=N] file.als...");
            System.exit(2);
        }
        List<Cmd> all = new ArrayList<>();
        int baselineTranslations = 0, sharedTranslations = 0;
        for (String file : files) {
            int[] counts = runFile(file, all);
            baselineTranslations += counts[0];
            sharedTranslations += counts[1];
        }

        System.out.println();
        System.out.printf("%-22s %3s %-6s %-24s %-6s %-8s %-11s %-7s %-12s %-5s %s%n",
                "file", "#", "kind", "label", "expect", "baseline", "incremental", "length", "engine", "model", "result");
        int fail = 0;
        for (Cmd c : all) {
            String len = c.baselineLength < 0 && c.length < 0 ? "-"
                    : (c.baselineLength < 0 ? "-" : String.valueOf(c.baselineLength)) + "/" + (c.length < 0 ? "-" : String.valueOf(c.length));
            System.out.printf("%-22s %3d %-6s %-24s %-6s %-8s %-11s %-7s %-12s %-5s %s%n",
                    shortName(c.file), c.index, c.command.check ? "check" : "run", c.command.label, c.expect(),
                    sat(c.baseline), sat(c.incremental), len, c.engine, c.modelOk ? "ok" : "NG", c.pass() ? "PASS" : "FAIL");
            if (c.error != null) System.out.println("    error: " + c.error);
            if (c.unsupported != null) System.out.println("    fallback reason: " + c.unsupported);
            if (!c.pass()) fail++;
        }
        System.out.println();
        System.out.println("length: trace length of the SAT instance, standard/shared (temporal only)");
        System.out.println("translations: standard=" + baselineTranslations + " shared=" + sharedTranslations
                + " (plus " + all.stream().filter(c -> !c.engine.equals("incremental")).count() + " fallback)");
        if (fail > 0) {
            System.out.println("FAIL: " + fail + " of " + all.size() + " commands");
            System.exit(1);
        }
        System.out.println("OK: all " + all.size() + " commands match standard Alloy and their expect");
    }

    /** Parse a file, run both engines and keep the per-command results. Returns {standard, shared} translations. */
    static int[] runFile(String file, List<Cmd> out) throws Exception {
        System.out.println("== " + file);
        CompModule module = CompUtil.parseEverything_fromFile(A4Reporter.NOP, null, file);
        A4Options opt = new A4Options();   // Alloy defaults; solver is SAT4J
        System.out.println("   A4Options: solver=" + opt.solver.id() + " symmetry=" + opt.symmetry
                + " skolemDepth=" + opt.skolemDepth + " inferPartialInstance=" + opt.inferPartialInstance
                + " noOverflow=" + opt.noOverflow);
        List<Cmd> cmds = commands(file, module);
        out.addAll(cmds);
        Stats std = new Stats(), inc = new Stats();
        runStandard(cmds, module, opt, std);
        runIncremental(cmds, module, opt, inc);
        // A4Solution.isTemporal() is also true for static models in 6.2.0, so trace
        // lengths are compared only for commands whose Kodkod options are temporal.
        for (Cmd c : cmds) if (!c.temporal) c.baselineLength = c.length = -1;
        return new int[]{std.translations, inc.translations};
    }

    static List<Cmd> commands(String file, CompModule module) {
        List<Cmd> cmds = new ArrayList<>();
        for (Command command : module.getAllCommands()) cmds.add(new Cmd(file, cmds.size(), command));
        return cmds;
    }

    /**
     * Standard Alloy: execute_command per command. The counting factory is
     * Alloy's default SAT4J solver; it counts every CNF translation (Pardinus
     * makes one per trace length) and times the SAT solver.
     */
    static void runStandard(List<Cmd> cmds, CompModule module, A4Options opt, Stats st) {
        long t0 = System.nanoTime();
        CountingSat4jFactory counter = new CountingSat4jFactory();
        A4Options baseOpt = opt.dup();
        if (isSat4j(opt)) baseOpt.solver = counter;   // other solvers run as chosen, without counting
        for (Cmd c : cmds) {
            long c0 = System.nanoTime();
            try {
                A4Solution s = TranslateAlloyToKodkod.execute_command(A4Reporter.NOP, module.getAllReachableSigs(), c.command, baseOpt);
                c.baseline = s.satisfiable();
                if (c.baseline) c.baselineLength = s.getTraceLength();
            } catch (Exception e) {
                c.error = "baseline: " + e;
            }
            c.baselineNs = System.nanoTime() - c0;
        }
        st.totalNs += System.nanoTime() - t0;
        st.translations += counter.translations();
        st.solveNs += counter.solveNs();
        st.cnf(counter.maxVars(), counter.maxClauses());
    }

    /**
     * The shared-CNF engine: split goals from the module facts, group commands
     * with identical Kodkod bounds and options, and run each group (or each
     * chunk of batchSize commands) on shared CNFs. Unsupported commands are run
     * with standard Alloy and marked "fallback".
     */
    static void runIncremental(List<Cmd> cmds, CompModule module, A4Options opt, Stats st) throws Exception {
        long t0 = System.nanoTime();
        A4Reporter quiet = A4Reporter.NOP;
        Iterable<Sig> sigs = module.getAllReachableSigs();
        Expr facts = module.getAllReachableFacts();

        Map<String, List<Cmd>> groups = new LinkedHashMap<>();
        for (Cmd c : cmds) {
            if (!isSat4j(opt)) {
                c.unsupported = "solver " + opt.solver.id() + ": the shared CNF needs SAT4J";
                continue;
            }
            try {
                c.unsupported = unsupported(c.command);
                if (c.unsupported == null) c.goal = splitGoal(c.command, facts);
                if (c.unsupported == null && c.goal == null) c.unsupported = "cannot separate goal from module facts";
                if (c.unsupported == null) {
                    AlloyFrame f = new AlloyFrame(quiet, opt, sigs, c.command, facts);
                    f.goal(c.goal);   // fails here if the goal cannot be translated
                    c.temporal = f.options().temporal();
                    c.groupKey = boundsKey(f.bounds()) + "\n" + optionsKey(f.options());
                }
            } catch (Exception e) {
                c.unsupported = "frame: " + e;
            }
            if (c.unsupported == null) groups.computeIfAbsent(c.groupKey, k -> new ArrayList<>()).add(c);
        }
        st.prepNs += System.nanoTime() - t0;

        if (System.getenv("DEBUG_GROUPS") != null) {
            for (var e : groups.entrySet()) {
                System.out.println("   key: " + e.getKey());
                for (Cmd c : e.getValue()) System.out.println("      #" + c.index + " " + c.command.label);
            }
        }

        int g = 0;
        for (List<Cmd> group : groups.values()) {
            int size = batchSize > 0 ? batchSize : group.size();
            for (int from = 0; from < group.size(); from += size) {
                List<Cmd> chunk = group.subList(from, Math.min(group.size(), from + size));
                try {
                    runGroup("group " + (g++), chunk, sigs, facts, opt, quiet, st);
                    st.groups++;
                } catch (Exception | OutOfMemoryError e) {
                    // Never guess an answer: the whole chunk is run with standard Alloy instead.
                    for (Cmd c : chunk) {
                        c.unsupported = "shared CNF failed: " + e;
                        c.incremental = null;
                        c.length = -1;
                        c.modelOk = true;
                        c.error = null;
                        c.ns = 0;
                    }
                }
            }
        }

        // Fallback: run unsupported commands with standard Alloy (never skipped).
        List<Cmd> rest = new ArrayList<>();
        for (Cmd c : cmds) if (c.unsupported != null) rest.add(c);
        if (!rest.isEmpty()) {
            CountingSat4jFactory counter = new CountingSat4jFactory();
            boolean temporalModule = isTemporal(module);
            A4Options fbOpt = opt.dup();
            if (isSat4j(opt)) fbOpt.solver = counter;
            for (Cmd c : rest) {
                c.engine = "fallback";
                st.fallback++;
                long c0 = System.nanoTime();
                try {
                    A4Solution s = TranslateAlloyToKodkod.execute_command(quiet, sigs, c.command, fbOpt);
                    c.incremental = s.satisfiable();
                    if (c.incremental) c.length = s.getTraceLength();
                    // A4Solution.isTemporal() fails on UNSAT results (and is true for static
                    // models), so temporality comes from the module's declarations.
                    c.temporal = temporalModule || c.command.formula.hasTemporal();
                } catch (Exception e) {
                    c.error = "fallback: " + e;
                }
                c.ns = System.nanoTime() - c0;
            }
            st.translations += counter.translations();
            st.solveNs += counter.solveNs();
            st.cnf(counter.maxVars(), counter.maxClauses());
        }
        st.totalNs += System.nanoTime() - t0;
    }

    /** Runs one group: one CNF translation (one per trace length if temporal). Returns the number of translations. */
    static void runGroup(String name, List<Cmd> group, Iterable<Sig> sigs, Expr facts, A4Options opt, A4Reporter rep, Stats st) throws Exception {
        if ("1".equals(System.getenv("ALLOY_TEST_FAIL_SHARED")))   // test hook: exercise the fallback path
            throw new IllegalStateException("ALLOY_TEST_FAIL_SHARED is set");
        long p0 = System.nanoTime();
        Cmd first = group.get(0);
        AlloyFrame frame = new AlloyFrame(rep, opt, sigs, first.command, facts);
        List<Formula> goals = new ArrayList<>();
        for (Cmd c : group) goals.add(frame.goal(c.goal));
        Formula shared = frame.finishShared(rep, opt);

        // Selectors use the universe's first atom; no atom is added.
        PardinusBounds bounds = frame.bounds().clone();
        Universe u = bounds.universe();
        TupleFactory f = u.factory();
        CapturingFactory factory = new CapturingFactory(false);
        ExtendedOptions options = frame.options().clone();
        options.setSolver(factory);

        // Pardinus keeps some bounds symbolic (for example a subset sig as "in Book") and
        // resolves them inside Translator, adding a formula. The goals are skolemized
        // before translation, so resolve them here first, exactly as Translator does
        // (Translator then finds nothing left to resolve). Temporal bounds are expanded
        // per trace length later and are left to Translator.
        if (!options.temporal() && !bounds.resolved()) shared = shared.and(bounds.resolve(options.reporter()));

        // Skolemize each static goal on its own, sharing skolem relations between
        // goals (see SkolemSlots for why both are needed). Temporal goals are left
        // as they are.
        List<Formula> originalGoals = new ArrayList<>(goals);   // for the model check
        if (preSkolemize && options.skolemDepth() >= 0) {
            SkolemSlots slots = new SkolemSlots(bounds, options);
            for (int i = 0; i < goals.size(); i++) {
                Formula g = goals.get(i);
                if (!TemporalTranslator.isTemporal(g)) goals.set(i, slots.skolemize(g));
            }
        }

        List<Relation> selectors = new ArrayList<>();
        Formula guarded = shared;
        for (int i = 0; i < group.size(); i++) {
            Relation sel = Relation.unary("$sel" + i);
            bounds.bound(sel, f.setOf(u.atom(0)));
            selectors.add(sel);
            guarded = guarded.and(sel.some().implies(goals.get(i)));
        }
        st.prepNs += System.nanoTime() - p0;

        // Static problems are translated once. Temporal problems are translated once
        // per trace length, as Pardinus does (TemporalPardinusSolver): LTL is reduced
        // to a static formula, and the bounds are expanded for each length from
        // minTraceLength to maxTraceLength. The selectors are static relations, so
        // each command's guard is the same in every state of the trace.
        boolean temporal = options.temporal();
        TemporalTranslator tt = temporal ? new TemporalTranslator(guarded, bounds, options) : null;
        Formula ext = temporal ? tt.translate() : guarded;
        int minLen = temporal ? options.minTraceLength() : 0;
        int maxLen = temporal ? options.maxTraceLength() : 0;

        List<Integer> open = new ArrayList<>();
        for (int i = 0; i < group.size(); i++) open.add(i);

        for (int len = minLen; len <= maxLen && !open.isEmpty(); len++) {
            PardinusBounds b = bounds;
            if (temporal) {
                b = tt.expand(len);
                if (len > minLen) ext = tt.translate();   // same order of calls as Pardinus
            }
            long t0 = System.nanoTime();
            Translation.Whole tr = Translator.translate(ext, b, options);
            long ns = System.nanoTime() - t0;
            st.translateNs += ns;
            CapturingSolver cnf = (CapturingSolver) tr.cnf();
            st.cnf(cnf.numberOfVariables(), cnf.numberOfClauses());
            if (verbose) System.out.printf("   %s: %d commands%s, translation #%d vars=%d clauses=%d trivial=%s translate=%.1fms%n",
                    name, group.size(), temporal ? " length=" + len : "", factory.translations(),
                    cnf.numberOfVariables(), cnf.numberOfClauses(), tr.trivial(), ns / 1e6);

            if (tr.trivial()) {
                // Constant guarded formula: the same value for every selector assignment.
                long s0 = System.nanoTime();
                boolean trivialSat = cnf.solve();
                st.solveNs += System.nanoTime() - s0;
                if (trivialSat) {
                    for (int i : open) {
                        group.get(i).incremental = true;
                        if (temporal) group.get(i).length = len;
                    }
                    open.clear();
                }
                continue;
            }

            int[] vars = new int[group.size()];
            for (int i = 0; i < group.size(); i++) {
                IntSet v = tr.primaryVariables(selectors.get(i));
                if (v == null || v.size() != 1)
                    throw new IllegalStateException("selector " + i + " has primary variables " + v);
                vars[i] = v.min();
            }
            if (corruptMapping && vars.length > 1) {
                int last = vars[vars.length - 1];
                System.arraycopy(vars, 0, vars, 1, vars.length - 1);
                vars[0] = last;
            }

            for (var it = open.iterator(); it.hasNext(); ) {
                int i = it.next();
                Cmd c = group.get(i);
                int[] assumptions = new int[vars.length];
                for (int j = 0; j < vars.length; j++) assumptions[j] = j == i ? vars[j] : -vars[j];
                try {
                    long s0 = System.nanoTime();
                    boolean sat = cnf.solve(assumptions);
                    st.solveNs += System.nanoTime() - s0;
                    c.ns += System.nanoTime() - s0;
                    if (System.getenv("DEBUG_SOLVE") != null)
                        System.out.printf("      solve #%d %s len=%d %s %.1fms%n", c.index, c.command.label, len,
                                sat ? "SAT" : "UNSAT", (System.nanoTime() - s0) / 1e6);
                    if (!sat) continue;   // UNSAT at this length: try the next one
                    c.incremental = true;
                    it.remove();
                    // The decoded instance must satisfy the shared formula and this command's goal.
                    Instance inst = tr.interpret();
                    if (temporal) c.length = len;
                    if (!checkModels) continue;
                    Evaluator ev;
                    Instance state0;
                    if (temporal) {
                        TemporalInstance ti = new TemporalInstance(inst, bounds);
                        ev = new Evaluator(ti, options);
                        state0 = ti.state(0);
                    } else {
                        ev = new Evaluator(inst, options);
                        state0 = inst;
                    }
                    c.modelOk = ev.evaluate(shared.and(originalGoals.get(i)));
                    for (int j = 0; j < selectors.size(); j++)
                        if (state0.tuples(selectors.get(j)).isEmpty() == (j == i)) c.modelOk = false;
                } catch (Exception e) {
                    c.error = "incremental: " + e;
                    it.remove();
                }
            }
        }
        // UNSAT only when UNSAT at every length.
        for (int i : open) group.get(i).incremental = false;
        st.translations += factory.translations();
    }

    /** True if the chosen solver is Alloy's default SAT4J (the only one the shared CNF supports). */
    static boolean isSat4j(A4Options opt) {
        return opt.solver == null || opt.solver.id().equals(SATFactory.DEFAULT.id());
    }

    /** True if the module declares a var sig or var field (Alloy 6). */
    static boolean isTemporal(CompModule module) {
        for (Sig s : module.getAllReachableSigs()) {
            if (s.isVariable != null) return true;
            for (Sig.Field f : s.getFields()) if (f.isVariable != null) return true;
        }
        return false;
    }

    /** Why a command cannot be batched yet, or null. */
    static String unsupported(Command cmd) {
        if (cmd.parent != null) return "command has a parent (greedy)";
        if (!cmd.getGrowableSigs().isEmpty()) return "growable sigs";
        return null;
    }

    /**
     * The command goal without the module facts. Alloy builds every command
     * formula as {@code facts.and(goal)}, and {@code and} flattens both sides
     * into one {@code ExprList AND}, facts first. The goal is what remains after
     * the leading conjuncts that are the same as the module facts' conjuncts.
     * Returns null when the formula does not have that shape (then the command
     * is not batched, so a wrong split cannot happen silently).
     */
    static Expr splitGoal(Command cmd, Expr facts) {
        List<Expr> factParts = conjuncts(facts);
        List<Expr> parts = conjuncts(cmd.formula);
        if (parts.size() < factParts.size()) return null;
        for (int i = 0; i < factParts.size(); i++)
            if (!parts.get(i).isSame(factParts.get(i))) return null;
        Expr goal = ExprConstant.TRUE;
        for (Expr e : parts.subList(factParts.size(), parts.size())) goal = goal.and(e);
        return goal;
    }

    static List<Expr> conjuncts(Expr e) {
        if (e instanceof ExprList l && l.op == ExprList.Op.AND) return new ArrayList<>(l.args);
        if (e.isSame(ExprConstant.TRUE)) return new ArrayList<>();
        return new ArrayList<>(List.of(e));
    }

    /** Universe, and lower/upper bounds of every relation by name, plus int bounds. */
    static String boundsKey(PardinusBounds b) {
        StringBuilder sb = new StringBuilder("U=").append(b.universe());
        Map<String, String> rels = new TreeMap<>();
        for (Relation r : b.relations())
            rels.put(r.name() + "/" + r.arity(), b.lowerBound(r) + ".." + b.upperBound(r));
        sb.append(" R=").append(rels);
        sb.append(" I=").append(b.intBounds());
        return sb.toString();
    }

    static String optionsKey(ExtendedOptions o) {
        return "sym=" + o.symmetryBreaking() + " sk=" + o.skolemDepth() + " bw=" + o.bitwidth()
                + " enc=" + o.intEncoding() + " noOverflow=" + o.noOverflow() + " sharing=" + o.sharing()
                + " decomposed=" + o.decomposed() + " temporal=" + o.temporal() + " unbounded=" + o.unbounded()
                + " trace=" + o.minTraceLength() + ".." + o.maxTraceLength();
    }

    static String sat(Boolean b) { return b == null ? "-" : b ? "SAT" : "UNSAT"; }

    static String shortName(String path) {
        int i = path.lastIndexOf('/');
        return i < 0 ? path : path.substring(i + 1);
    }

    private AlloyBatch() {}
}
