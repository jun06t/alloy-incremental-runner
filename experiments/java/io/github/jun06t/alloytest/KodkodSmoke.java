package io.github.jun06t.alloytest;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import kodkod.ast.Formula;
import kodkod.ast.Relation;
import kodkod.ast.Variable;
import kodkod.engine.Evaluator;
import kodkod.engine.Solution;
import kodkod.engine.Solver;
import kodkod.engine.config.Options;
import kodkod.engine.fol2sat.Translation;
import kodkod.engine.fol2sat.Translator;
import kodkod.instance.Bounds;
import kodkod.instance.Instance;
import kodkod.instance.TupleFactory;
import kodkod.instance.Universe;
import kodkod.util.ints.IntSet;

/**
 * Step 2: translate a Kodkod problem to CNF once and answer several
 * independent "tests" by switching selector literals as SAT4J assumptions.
 *
 * <p>For a scenario with common formula C and test conditions T1..Tn, the
 * shared formula is {@code C && (some S1 => T1) && ... && (some Sn => Tn)},
 * where each selector Si is a fresh unary relation whose upper bound is one
 * atom (so it owns exactly one primary variable). Running test i assumes Si's
 * variable true and every other selector's variable false.
 *
 * <p>Each result is compared with an independent standard Kodkod solve of
 * {@code C && Ti} on the original bounds (without selectors). For SAT results
 * the decoded instance is checked with the Evaluator against {@code C && Ti}.
 */
public final class KodkodSmoke {

    /** One scenario: shared bounds, common formula and named test conditions. */
    record Scenario(String name, Bounds bounds, Formula common, Map<String, Formula> tests, Map<String, Boolean> expected) {}

    record Outcome(String scenario, String test, boolean expected, boolean baseline, boolean incremental, boolean modelOk) {
        boolean ok() { return expected == baseline && baseline == incremental && modelOk; }
    }

    private static int failures;
    /** Negative control: rotate the selector-to-variable mapping; the run must then FAIL. */
    private static boolean corruptMapping;

    public static void main(String[] args) {
        corruptMapping = Arrays.asList(args).contains("--corrupt-mapping");
        if (corruptMapping) System.out.println("NEGATIVE CONTROL: selector mapping is rotated on purpose");
        List<Scenario> scenarios = List.of(singleAtom(), independentCommon(), graph(), constantConditions(), unsatCommon());
        List<Outcome> all = new ArrayList<>();
        for (Scenario s : scenarios) all.addAll(run(s));

        System.out.println();
        System.out.printf("%-20s %-26s %-8s %-8s %-11s %-7s %s%n",
                "scenario", "test", "expect", "baseline", "incremental", "model", "result");
        for (Outcome o : all) {
            System.out.printf("%-20s %-26s %-8s %-8s %-11s %-7s %s%n", o.scenario, o.test,
                    sat(o.expected), sat(o.baseline), sat(o.incremental), o.modelOk ? "ok" : "NG", o.ok() ? "PASS" : "FAIL");
            if (!o.ok()) failures++;
        }
        System.out.println();
        if (failures > 0) {
            System.out.println("FAIL: " + failures + " problem(s)");
            System.exit(1);
        }
        System.out.println("OK: all " + all.size() + " test results match the standard Kodkod solve");
    }

    // ---------------------------------------------------------------- runner

    static List<Outcome> run(Scenario sc) {
        System.out.println("== scenario " + sc.name);
        Universe u = sc.bounds.universe();
        TupleFactory f = u.factory();

        // Selectors share the first atom of the existing universe: no atom is added,
        // so the universe (and any formula over it) is unchanged.
        Bounds shared = sc.bounds.clone();
        Map<String, Relation> selectors = new LinkedHashMap<>();
        Formula guarded = sc.common;
        for (Map.Entry<String, Formula> t : sc.tests.entrySet()) {
            Relation sel = Relation.unary("$sel_" + t.getKey());
            shared.bound(sel, f.setOf(u.atom(0)));
            selectors.put(t.getKey(), sel);
            guarded = guarded.and(sel.some().implies(t.getValue()));
        }

        CapturingFactory factory = new CapturingFactory(true);
        Options opt = new Options();
        opt.setSolver(factory);
        System.out.println("   options: symmetryBreaking=" + opt.symmetryBreaking() + " sharing=" + opt.sharing()
                + " skolemDepth=" + opt.skolemDepth() + " bitwidth=" + opt.bitwidth());

        long t0 = System.nanoTime();
        Translation.Whole tr = Translator.translate(guarded, shared, opt);
        long translateNs = System.nanoTime() - t0;
        CapturingSolver cnf = (CapturingSolver) tr.cnf();
        if (tr.trivial()) {
            // The guarded formula simplified to a constant before CNF generation, so no
            // selector variables exist. A constant guarded formula has the same value under
            // every selector assignment, so every test gets that value.
            boolean outcome = cnf.solve();
            System.out.println("   trivial translation: every test is " + sat(outcome)
                    + " (translations=" + factory.translations() + ", contradiction=" + cnf.contradiction() + ")");
            List<Outcome> out = new ArrayList<>();
            for (String name : sc.tests.keySet())
                out.add(new Outcome(sc.name, name, sc.expected.get(name), baseline(sc, name), outcome, true));
            return out;
        }
        System.out.printf("   translations=%d vars=%d primaryVars=%d clauses=%d contradiction=%s translate=%.1fms%n",
                factory.translations(), cnf.numberOfVariables(), tr.numPrimaryVariables(), cnf.numberOfClauses(),
                cnf.contradiction(), translateNs / 1e6);

        // Map every selector to its single primary variable. Never guess numbers.
        Map<String, Integer> selVar = new LinkedHashMap<>();
        for (Map.Entry<String, Relation> e : selectors.entrySet()) {
            IntSet vars = tr.primaryVariables(e.getValue());
            if (vars == null || vars.size() != 1)
                throw new IllegalStateException("selector " + e.getKey() + " has primary variables " + vars
                        + " (expected exactly one; it may have been folded to a constant)");
            selVar.put(e.getKey(), vars.min());
        }
        if (corruptMapping) {
            List<Integer> v = new ArrayList<>(selVar.values());
            Collections.rotate(v, 1);
            int k = 0;
            for (Map.Entry<String, Integer> e : selVar.entrySet()) {
                e.setValue(v.get(k));
                k++;
            }
        }
        System.out.println("   selector vars: " + selVar);

        // Run tests in declared order, then shuffled, then declared order again,
        // to check that earlier (SAT or UNSAT) queries do not change later answers.
        List<String> names = new ArrayList<>(sc.tests.keySet());
        List<String> shuffled = new ArrayList<>(names);
        Collections.shuffle(shuffled, new Random(42));
        List<String> order = new ArrayList<>();
        order.addAll(names);
        order.addAll(shuffled);
        order.addAll(names);

        Map<String, Boolean> firstAnswer = new LinkedHashMap<>();
        Map<String, Boolean> modelOk = new LinkedHashMap<>();
        for (String name : order) {
            int[] assumptions = new int[selVar.size()];
            int i = 0;
            for (Map.Entry<String, Integer> e : selVar.entrySet()) {
                assumptions[i] = e.getKey().equals(name) ? e.getValue() : -e.getValue();
                i++;
            }
            boolean sat = cnf.solve(assumptions);

            Boolean prev = firstAnswer.putIfAbsent(name, sat);
            if (prev != null && prev != sat) {
                System.out.println("   !! " + name + " answered " + prev + " then " + sat);
                failures++;
            }
            if (sat) {
                // Decode the model through Kodkod and check it against C && Ti on the original relations.
                Instance inst = tr.interpret();
                Evaluator ev = new Evaluator(inst, opt);
                boolean ok = ev.evaluate(sc.common.and(sc.tests.get(name)));
                for (Map.Entry<String, Relation> e : selectors.entrySet()) {
                    boolean on = !inst.tuples(e.getValue()).isEmpty();
                    if (on != e.getKey().equals(name)) ok = false;
                }
                modelOk.merge(name, ok, Boolean::logicalAnd);
            } else {
                modelOk.putIfAbsent(name, true);
            }
        }
        System.out.println("   solves on shared CNF=" + cnf.solveCount() + " translations=" + factory.translations());
        if (factory.translations() != 1) {
            System.out.println("   !! expected exactly one translation");
            failures++;
        }

        List<Outcome> out = new ArrayList<>();
        for (String name : names) {
            boolean base = baseline(sc, name);
            out.add(new Outcome(sc.name, name, sc.expected.get(name), base, firstAnswer.get(name), modelOk.get(name)));
        }
        return out;
    }

    /** Standard Kodkod solve of C && Ti on the original bounds with Kodkod's default solver. */
    static boolean baseline(Scenario sc, String test) {
        Solver solver = new Solver();
        Solution sol = solver.solve(sc.common.and(sc.tests.get(test)), sc.bounds.clone());
        if (sol.sat()) {
            Evaluator ev = new Evaluator(sol.instance(), solver.options());
            if (!ev.evaluate(sc.common.and(sc.tests.get(test))))
                throw new IllegalStateException("baseline instance does not satisfy its formula: " + test);
        }
        return sol.sat();
    }

    static String sat(boolean b) { return b ? "SAT" : "UNSAT"; }

    // ------------------------------------------------------------- scenarios

    /** The example from the plan: universe {A}, common "some X", tests "no X" and "some X". */
    static Scenario singleAtom() {
        Universe u = new Universe(List.of("A"));
        TupleFactory f = u.factory();
        Relation x = Relation.unary("X");
        Bounds b = new Bounds(u);
        b.bound(x, f.setOf("A"));
        Map<String, Formula> tests = new LinkedHashMap<>();
        tests.put("noX", x.no());
        tests.put("someX", x.some());
        return new Scenario("single-atom", b, x.some(), tests, Map.of("noX", false, "someX", true));
    }

    /**
     * Common formula independent of the tested relation, with mutually
     * contradictory test conditions, so neither selector can be simplified away.
     */
    static Scenario independentCommon() {
        Universe u = new Universe(List.of("A", "B"));
        TupleFactory f = u.factory();
        Relation x = Relation.unary("X");
        Relation y = Relation.unary("Y");
        Bounds b = new Bounds(u);
        b.bound(x, f.allOf(1));
        b.bound(y, f.allOf(1));
        Map<String, Formula> tests = new LinkedHashMap<>();
        tests.put("someX", x.some());
        tests.put("noX", x.no());
        tests.put("XandNotX", x.some().and(x.no()));
        tests.put("XinY", x.some().and(x.in(y)));
        tests.put("XdisjointY", x.some().and(x.intersection(y).no()).and(x.union(y).eq(Relation.UNIV)));
        Map<String, Boolean> exp = Map.of("someX", true, "noX", true, "XandNotX", false, "XinY", true, "XdisjointY", true);
        return new Scenario("independent-common", b, y.one(), tests, exp);
    }

    /**
     * Small directed graph over 3 nodes with symmetry breaking active.
     * Common: no self loops. Tests mix SAT and UNSAT conditions.
     */
    static Scenario graph() {
        Universe u = new Universe(List.of("n0", "n1", "n2"));
        TupleFactory f = u.factory();
        Relation node = Relation.unary("Node");
        Relation edge = Relation.binary("edge");
        Bounds b = new Bounds(u);
        b.boundExactly(node, f.allOf(1));
        b.bound(edge, f.allOf(2));

        Variable n = Variable.unary("n");
        Formula common = edge.in(node.product(node)).and(edge.intersection(kodkod.ast.Expression.IDEN).no());

        Formula everyNodeHasSucc = edge.join(node).eq(node).and(node.join(edge.transpose()).eq(node));
        Formula acyclic = edge.closure().intersection(kodkod.ast.Expression.IDEN).no();
        Formula symmetric = edge.eq(edge.transpose());
        Formula reachesAll = n.join(edge.closure()).eq(node.difference(n)).forSome(n.oneOf(node));
        Formula complete = edge.eq(node.product(node).difference(kodkod.ast.Expression.IDEN));

        Map<String, Formula> tests = new LinkedHashMap<>();
        tests.put("someEdge", edge.some());
        tests.put("symmetricNonEmpty", symmetric.and(edge.some()));
        tests.put("totalAndAcyclic", everyNodeHasSucc.and(acyclic));        // UNSAT on a finite graph
        tests.put("rootReachesAll", reachesAll.and(acyclic));
        tests.put("completeAndAcyclic", complete.and(acyclic));             // UNSAT
        tests.put("noEdgeButSome", edge.no().and(edge.some()));             // UNSAT
        tests.put("completeGraph", complete);
        Map<String, Boolean> exp = Map.of("someEdge", true, "symmetricNonEmpty", true, "totalAndAcyclic", false,
                "rootReachesAll", true, "completeAndAcyclic", false, "noEdgeButSome", false, "completeGraph", true);
        return new Scenario("graph-3-nodes", b, common, tests, exp);
    }

    /**
     * Test conditions that are constants or decided by exact bounds. Their
     * selectors must still get a variable, or the run must stop with an error.
     */
    static Scenario constantConditions() {
        Universe u = new Universe(List.of("A", "B"));
        TupleFactory f = u.factory();
        Relation x = Relation.unary("X");
        Relation fixed = Relation.unary("Fixed");
        Bounds b = new Bounds(u);
        b.bound(x, f.allOf(1));
        b.boundExactly(fixed, f.setOf("A"));
        Map<String, Formula> tests = new LinkedHashMap<>();
        tests.put("alwaysTrue", Formula.TRUE);
        tests.put("alwaysFalse", Formula.FALSE);
        tests.put("fixedIsSome", fixed.some());   // true by exact bound
        tests.put("fixedIsNo", fixed.no());       // false by exact bound
        tests.put("XequalsFixed", x.eq(fixed));
        Map<String, Boolean> exp = Map.of("alwaysTrue", true, "alwaysFalse", false, "fixedIsSome", true,
                "fixedIsNo", false, "XequalsFixed", true);
        return new Scenario("constant-conditions", b, x.some(), tests, exp);
    }

    /** Common formula that is UNSAT by itself: every test must be UNSAT. */
    static Scenario unsatCommon() {
        Universe u = new Universe(List.of("A"));
        TupleFactory f = u.factory();
        Relation x = Relation.unary("X");
        Bounds b = new Bounds(u);
        b.bound(x, f.setOf("A"));
        Map<String, Formula> tests = new LinkedHashMap<>();
        tests.put("someX", x.some());
        tests.put("noX", x.no());
        return new Scenario("unsat-common", b, x.some().and(x.no()), tests, Map.of("someX", false, "noX", false));
    }

    private KodkodSmoke() {}
}
