package io.github.jun06t.alloytest;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Consumer;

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
import kodkod.ast.Decl;
import kodkod.ast.Formula;
import kodkod.ast.Node;
import kodkod.ast.Relation;
import kodkod.ast.operator.Multiplicity;
import kodkod.ast.visitor.AbstractVoidVisitor;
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
 * <p>Sharing a CNF saves translations but can make a solve slower: the goal is
 * reached through a selector literal, and some UNSAT checks then take far longer
 * than with standard Alloy. Three rules send such commands to standard Alloy
 * (engine "standard"); they change only which engine answers, never the answer:
 * <ol>
 *   <li>a group of one command: there is no translation to share;</li>
 *   <li>a group where standard Alloy answers one command in less than
 *       {@link Settings#minSharedMs} ms: there is almost nothing to save. The first
 *       command of each group is run with standard Alloy to measure this (its
 *       answer is used), and the rest of the group shares a CNF;</li>
 *   <li>a command whose solves on the shared CNF take, in total, longer than
 *       standard Alloy took for that first command (when {@link Settings#solveLimit}):
 *       it is answered again by standard Alloy, so it loses at most about the time
 *       standard Alloy needs for one command.</li>
 * </ol>
 * The measurement runs only when rule 2 or 3 is on; with both off every group of
 * two or more commands shares one CNF.
 *
 * <p>{@link #compare} runs both engines on a file, for the tests and for
 * {@code CompareEngines} (experiments/).
 */
public final class AlloyBatch {

    /** Which engine answered a command. */
    enum Engine {
        /** The shared CNF. */
        INCREMENTAL,
        /** Standard Alloy, because the shared CNF does not support the command or failed. */
        FALLBACK,
        /** Standard Alloy, because sharing would not save time (see the class comment). */
        STANDARD,
        /** Standard Alloy, chosen by the user. */
        BASELINE;

        String label() { return name().toLowerCase(Locale.ROOT); }
    }

    /**
     * How the engines run.
     *
     * @param verbose        print per-group lines
     * @param checkModels    check every SAT instance with the Evaluator (off in benchmarks;
     *                       standard Alloy does no such check)
     * @param batchSize      max commands per shared CNF; 0 = no limit
     * @param corruptMapping negative control: rotate the selector-to-variable mapping; the run must then FAIL
     * @param preSkolemize   skolemize each static goal before guarding it (see runGroup); env PRE_SKOLEMIZE=0 turns it off
     * @param debugGroups    print how commands were grouped (env DEBUG_GROUPS)
     * @param debugSolve     print the solve time of each command (env DEBUG_SOLVE)
     * @param failShared     test hook: every shared CNF fails, to exercise the fallback (env ALLOY_TEST_FAIL_SHARED=1)
     * @param minSharedMs    rule 2: share a CNF only if standard Alloy needs at least this many ms for the
     *                       first command of the group; 0 = always
     * @param solveLimit     rule 3: re-solve with standard Alloy a command whose solves on the shared CNF take
     *                       longer than standard Alloy took for the first command of the group
     * @param expireFromLength test hook: solves on a shared CNF at this trace length or longer (0 for static
     *                       models) are over the limit, to exercise rule 3; -1 = off
     */
    record Settings(boolean verbose, boolean checkModels, int batchSize, boolean corruptMapping,
                    boolean preSkolemize, boolean debugGroups, boolean debugSolve, boolean failShared,
                    int minSharedMs, boolean solveLimit, int expireFromLength) {

        /** Default of {@link #minSharedMs}: standard Alloy needs a few ms per command of a small model, seconds for large ones. */
        static final int MIN_SHARED_MS = 100;

        /** Defaults, with the debug switches and test hooks read from the environment. */
        static Settings fromEnv() {
            return new Settings(true, true, 0, false, !"0".equals(System.getenv("PRE_SKOLEMIZE")),
                    System.getenv("DEBUG_GROUPS") != null, System.getenv("DEBUG_SOLVE") != null,
                    "1".equals(System.getenv("ALLOY_TEST_FAIL_SHARED")), MIN_SHARED_MS, true, -1);
        }

        Settings withVerbose(boolean v) {
            return new Settings(v, checkModels, batchSize, corruptMapping, preSkolemize, debugGroups, debugSolve,
                    failShared, minSharedMs, solveLimit, expireFromLength);
        }

        Settings withCheckModels(boolean v) {
            return new Settings(verbose, v, batchSize, corruptMapping, preSkolemize, debugGroups, debugSolve,
                    failShared, minSharedMs, solveLimit, expireFromLength);
        }

        Settings withBatchSize(int v) {
            return new Settings(verbose, checkModels, v, corruptMapping, preSkolemize, debugGroups, debugSolve,
                    failShared, minSharedMs, solveLimit, expireFromLength);
        }

        Settings withCorruptMapping(boolean v) {
            return new Settings(verbose, checkModels, batchSize, v, preSkolemize, debugGroups, debugSolve,
                    failShared, minSharedMs, solveLimit, expireFromLength);
        }

        Settings withFailShared(boolean v) {
            return new Settings(verbose, checkModels, batchSize, corruptMapping, preSkolemize, debugGroups, debugSolve,
                    v, minSharedMs, solveLimit, expireFromLength);
        }

        Settings withMinSharedMs(int v) {
            return new Settings(verbose, checkModels, batchSize, corruptMapping, preSkolemize, debugGroups, debugSolve,
                    failShared, v, solveLimit, expireFromLength);
        }

        Settings withSolveLimit(boolean v) {
            return new Settings(verbose, checkModels, batchSize, corruptMapping, preSkolemize, debugGroups, debugSolve,
                    failShared, minSharedMs, v, expireFromLength);
        }

        Settings withExpireFromLength(int v) {
            return new Settings(verbose, checkModels, batchSize, corruptMapping, preSkolemize, debugGroups, debugSolve,
                    failShared, minSharedMs, solveLimit, v);
        }
    }

    /** One command and everything known about it. */
    static final class Cmd {
        final String file;
        final int index;
        final Command command;
        Expr goal;              // command goal without the module facts
        String unsupported;     // reason for running with standard Alloy, null if on the shared CNF
        boolean chosenStandard; // standard Alloy by rules 1-3 (engine STANDARD), not because of a failure
        String groupKey;
        Boolean baseline;       // standard Alloy answer
        Boolean incremental;    // answer from the shared CNF (or fallback)
        Engine engine = Engine.INCREMENTAL;
        boolean answered;       // already answered by standard Alloy (the measured first command of a group)
        Consumer<A4Solution> onSat; // set by the caller: gets a SAT solution of standard Alloy (not timed in ns)
        boolean modelOk = true;
        String error;
        int baselineLength = -1;    // trace length of the standard SAT instance (temporal only)
        int length = -1;            // trace length at which the shared CNF found SAT (temporal only)
        boolean temporal;           // Kodkod options of the command are temporal
        long baselineNs;            // standard Alloy: execute_command time
        long ns;                    // incremental: time in this command's solves; standard/fallback: plus execute_command time

        Cmd(String file, int index, Command command) {
            this.file = file;
            this.index = index;
            this.command = command;
        }

        String expect() { return command.expects < 0 ? "-" : command.expects == 1 ? "SAT" : "UNSAT"; }

        /** Forgets the shared-CNF answer, before the command is run with standard Alloy. */
        void resetForFallback(String reason) {
            unsupported = reason;
            incremental = null;
            length = -1;
            chosenStandard = false;
            modelOk = true;
            error = null;
        }

        /** Rules 1-3: run with standard Alloy; time already spent on the shared CNF stays in {@link #ns}. */
        void toStandard(String reason) {
            unsupported = reason;
            chosenStandard = true;
            incremental = null;
            length = -1;
            modelOk = true;
        }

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
        int fallback;          // incremental only: commands run with standard Alloy because of a failure or no support
        int standard;          // incremental only: commands run with standard Alloy by rules 1-3
        long prepNs;           // incremental only: frames, goals, grouping
        long translateNs;      // incremental only: Translator.translate
        long solveNs;          // time inside SAT solve calls
        long totalNs;          // the whole engine run, without parsing
        int maxVars;
        int maxClauses;

        void cnf(int vars, int clauses) {
            maxVars = Math.max(maxVars, vars);
            maxClauses = Math.max(maxClauses, clauses);
        }
    }

    /**
     * Both engines on one file.
     *
     * @param commands              every command, with the answer of each engine
     * @param standardTranslations  CNF translations made by standard Alloy
     * @param sharedTranslations    CNF translations made by the shared-CNF engine (and its fallback)
     */
    record Comparison(List<Cmd> commands, int standardTranslations, int sharedTranslations) {

        /** Commands whose answers differ between the engines, differ from expect, or failed. */
        List<Cmd> failures() { return commands.stream().filter(c -> !c.pass()).toList(); }
    }

    /** Parses a file and runs both engines on it, with Alloy's default options. */
    static Comparison compare(String file, Settings settings) {
        CompModule module = CompUtil.parseEverything_fromFile(A4Reporter.NOP, null, file);
        A4Options opt = new A4Options();   // Alloy defaults; solver is SAT4J
        List<Cmd> cmds = commands(file, module);
        Stats std = new Stats();
        Stats inc = new Stats();
        runStandard(cmds, module, opt, std);
        runIncremental(cmds, module, opt, inc, settings);
        // A4Solution.isTemporal() is also true for static models in 6.2.0, so trace
        // lengths are compared only for commands whose Kodkod options are temporal.
        for (Cmd c : cmds) {
            if (!c.temporal) {
                c.baselineLength = -1;
                c.length = -1;
            }
        }
        return new Comparison(cmds, std.translations, inc.translations);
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
            A4Solution sat = null;
            try {
                A4Solution s = TranslateAlloyToKodkod.execute_commandFromBook(A4Reporter.NOP, module.getAllReachableSigs(), c.command, baseOpt);
                c.baseline = s.satisfiable();
                if (c.baseline) c.baselineLength = s.getTraceLength();
                if (c.baseline) sat = s;
            } catch (Exception e) {
                c.error = "baseline: " + e;
            }
            c.baselineNs = System.nanoTime() - c0;
            if (sat != null && c.onSat != null) c.onSat.accept(sat);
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
    static void runIncremental(List<Cmd> cmds, CompModule module, A4Options opt, Stats st, Settings settings) {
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

        if (settings.debugGroups()) {
            for (var e : groups.entrySet()) {
                System.out.println("   key: " + e.getKey());
                for (Cmd c : e.getValue()) System.out.println("      #" + c.index + " " + c.command.label);
            }
        }

        // Standard Alloy, for the measured first commands, rules 1-3 and the fallback.
        CountingSat4jFactory counter = new CountingSat4jFactory();
        A4Options stdOpt = opt.dup();
        if (isSat4j(opt)) stdOpt.solver = counter;
        boolean temporalModule = isTemporal(module);
        boolean measure = settings.minSharedMs() > 0 || settings.solveLimit();

        int g = 0;
        for (List<Cmd> group : groups.values()) {
            int size = settings.batchSize() > 0 ? settings.batchSize() : group.size();
            for (int from = 0; from < group.size(); from += size) {
                List<Cmd> chunk = group.subList(from, Math.min(group.size(), from + size));
                long budgetNs = 0;   // rule 3: what standard Alloy needs for one command; 0 = no limit
                if (chunk.size() > 1 && measure) {
                    // Rules 2 and 3 need the cost of one command in standard Alloy: answer the
                    // first command with it and measure.
                    Cmd probe = chunk.get(0);
                    probe.toStandard("first command of its group: measures what standard Alloy needs for one command");
                    runStandardOne(probe, sigs, stdOpt, temporalModule, st);
                    budgetNs = Math.max(1, probe.ns);
                    chunk = chunk.subList(1, chunk.size());
                    if (budgetNs < settings.minSharedMs() * 1_000_000L) {
                        // Rule 2: one command is cheap, so sharing saves almost nothing.
                        String why = String.format(Locale.ROOT,
                                "standard Alloy needs %.0f ms for one command of this group (< %d ms): sharing saves almost nothing",
                                budgetNs / 1e6, settings.minSharedMs());
                        for (Cmd c : chunk) c.toStandard(why);
                        g++;
                        continue;
                    }
                    if (!settings.solveLimit()) budgetNs = 0;
                }
                if (chunk.size() == 1) {
                    // Rule 1: nothing to share.
                    chunk.get(0).toStandard("only command with its bounds and options left: no translation to share");
                    g++;
                    continue;
                }
                try {
                    if (runGroup("group " + g, chunk, sigs, facts, opt, quiet, st, settings, budgetNs)) st.groups++;
                } catch (Exception | OutOfMemoryError e) {
                    // Never guess an answer: the whole chunk is run with standard Alloy instead.
                    for (Cmd c : chunk) c.resetForFallback("shared CNF failed: " + e);
                }
                g++;
            }
        }

        // Every command without a shared-CNF answer runs with standard Alloy (never skipped).
        for (Cmd c : cmds) if (c.unsupported != null && !c.answered) runStandardOne(c, sigs, stdOpt, temporalModule, st);
        st.translations += counter.translations();
        st.solveNs += counter.solveNs();
        st.cnf(counter.maxVars(), counter.maxClauses());
        st.totalNs += System.nanoTime() - t0;
    }

    /** Answers one command with standard Alloy, as engine STANDARD (rules 1-3) or FALLBACK. */
    static void runStandardOne(Cmd c, Iterable<Sig> sigs, A4Options stdOpt, boolean temporalModule, Stats st) {
        c.engine = c.chosenStandard ? Engine.STANDARD : Engine.FALLBACK;
        if (c.chosenStandard) st.standard++;
        else st.fallback++;
        c.answered = true;
        long c0 = System.nanoTime();
        A4Solution sat = null;
        try {
            A4Solution s = TranslateAlloyToKodkod.execute_commandFromBook(A4Reporter.NOP, sigs, c.command, stdOpt);
            c.incremental = s.satisfiable();
            if (c.incremental) c.length = s.getTraceLength();
            if (c.incremental) sat = s;
            // A4Solution.isTemporal() fails on UNSAT results (and is true for static
            // models), so temporality comes from the module's declarations.
            c.temporal = temporalModule || c.command.formula.hasTemporal();
        } catch (Exception e) {
            c.error = (c.chosenStandard ? "standard: " : "fallback: ") + e;
        }
        c.ns += System.nanoTime() - c0;
        if (sat != null && c.onSat != null) c.onSat.accept(sat);
    }

    /**
     * Runs one group: one CNF translation (one per trace length if temporal). A command whose
     * solves take more than {@code budgetNs} in total (rule 3; 0 = no limit) is handed to standard Alloy.
     */
    static boolean runGroup(String name, List<Cmd> chunk, Iterable<Sig> sigs, Expr facts, A4Options opt, A4Reporter rep,
                            Stats st, Settings settings, long budgetNs) throws ReflectiveOperationException {
        if (settings.failShared()) throw new IllegalStateException("ALLOY_TEST_FAIL_SHARED is set");
        long p0 = System.nanoTime();
        List<Cmd> group = new ArrayList<>(chunk);   // commands are removed below; the caller's list stays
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
        if (settings.preSkolemize() && options.skolemDepth() >= 0) {
            SkolemSlots slots = new SkolemSlots(bounds, options);
            for (int i = 0; i < goals.size(); i++) {
                Formula g = goals.get(i);
                if (!TemporalTranslator.isTemporal(g)) goals.set(i, slots.skolemize(g));
            }
        }

        // A goal that still declares a variable over a set (for example "all rs: set Room" in
        // a check: its negation "some rs: set Room" is skolemized by standard Alloy, but here
        // it is under its selector, and temporal goals are not skolemized above) cannot be
        // translated: Kodkod throws HigherOrderDeclException, and the whole group would fall
        // back. Such commands run with standard Alloy; the others still share the CNF.
        for (int i = group.size() - 1; i >= 0; i--) {
            if (!hasHigherOrderDecl(goals.get(i))) continue;
            group.get(i).toStandard("declares a variable over a set (lone, some or set), which only standard Alloy can skolemize");
            group.remove(i);
            goals.remove(i);
            originalGoals.remove(i);
        }
        if (group.size() < 2) {
            // Rule 1: nothing (left) to share.
            for (Cmd c : group) c.toStandard("only command with its bounds and options left: no translation to share");
            st.prepNs += System.nanoTime() - p0;
            return false;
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
            if (settings.verbose()) System.out.printf("   %s: %d commands%s, translation #%d vars=%d clauses=%d trivial=%s translate=%.1fms%n",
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
            if (settings.corruptMapping() && vars.length > 1) {
                int last = vars[vars.length - 1];
                System.arraycopy(vars, 0, vars, 1, vars.length - 1);
                vars[0] = last;
            }

            for (var it = open.iterator(); it.hasNext(); ) {
                int i = it.next();
                Cmd c = group.get(i);
                int[] assumptions = new int[vars.length];
                for (int j = 0; j < vars.length; j++) assumptions[j] = j == i ? vars[j] : -vars[j];
                boolean removed = false;
                try {
                    // Rule 3: what is left of this command's budget, over all trace lengths.
                    long leftNs = budgetNs - c.ns;
                    boolean expired = settings.expireFromLength() >= 0 && len >= settings.expireFromLength();
                    long s0 = System.nanoTime();
                    boolean over = expired || (budgetNs > 0 && leftNs <= 0);
                    Boolean result = over ? null
                            : cnf.solve(budgetNs > 0 ? Math.max(1, leftNs / 1_000_000L) : 0, assumptions);
                    st.solveNs += System.nanoTime() - s0;
                    c.ns += System.nanoTime() - s0;
                    if (settings.debugSolve())
                        System.out.printf("      solve #%d %s len=%d %s %.1fms%n", c.index, c.command.label, len,
                                result == null ? "OVER LIMIT" : result ? "SAT" : "UNSAT", (System.nanoTime() - s0) / 1e6);
                    if (result == null) {
                        c.toStandard(String.format(Locale.ROOT,
                                "solves on the shared CNF took longer than standard Alloy needs for one command (%.0f ms)",
                                budgetNs / 1e6));
                        it.remove();
                        continue;
                    }
                    boolean sat = result;
                    if (!sat) continue;   // UNSAT at this length: try the next one
                    c.incremental = true;
                    it.remove();
                    removed = true;
                    // The decoded instance must satisfy the shared formula and this command's goal.
                    Instance inst = tr.interpret();
                    if (temporal) c.length = len;
                    if (!settings.checkModels()) continue;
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
                    // For example the model check cannot evaluate a fact that declares a variable
                    // over a set. Never guess: this command runs with standard Alloy, the others
                    // keep the shared CNF.
                    if (!removed) it.remove();
                    c.resetForFallback("checking the answer of the shared CNF failed: " + e);
                }
            }
        }
        // UNSAT only when UNSAT at every length.
        for (int i : open) group.get(i).incremental = false;
        st.translations += factory.translations();
        return true;
    }

    /**
     * True if the formula declares a variable over a set ({@code lone}, {@code some} or
     * {@code set} multiplicity), in a quantifier or a comprehension. Kodkod translates such a
     * declaration only by skolemizing it as an existential: at the top level of the formula,
     * or under universal quantifiers up to the skolem depth. Under a selector guard
     * ({@code sel => goal}) neither happens.
     */
    static boolean hasHigherOrderDecl(Formula f) {
        boolean[] found = {false};
        f.accept(new AbstractVoidVisitor() {
            private final Set<Node> seen = Collections.newSetFromMap(new IdentityHashMap<>());

            @Override
            protected boolean visited(Node n) {
                return found[0] || !seen.add(n);
            }

            @Override
            public void visit(Decl d) {
                if (d.multiplicity() != Multiplicity.ONE) found[0] = true;
                else super.visit(d);
            }
        });
        return found[0];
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

    private AlloyBatch() {}
}
