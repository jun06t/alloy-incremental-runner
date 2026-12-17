package io.github.jun06t.alloytest;

import kodkod.engine.satlab.SATAbortedException;
import kodkod.engine.satlab.SATFactory;
import kodkod.engine.satlab.SATSolver;
import kodkod.solvers.SAT4J;
import org.sat4j.minisat.SolverFactory;

/**
 * The same solver as Alloy's default SAT4J factory ({@code kodkod.solvers.SAT4JRef}
 * creates {@code new SAT4J(SolverFactory.instance().defaultSolver())}), but it
 * counts how many solvers are created, which is the number of CNF translations,
 * and measures the time spent in {@code solve()} and the size of each CNF.
 *
 * <p>Used for the standard-Alloy baseline. For temporal models Pardinus
 * translates once per trace length, so counting A4Reporter.translate calls
 * (one per command) would undercount.
 */
public final class CountingSat4jFactory extends SATFactory {
    private static final long serialVersionUID = 1L;
    private transient int created;
    private transient long solveNs;
    private transient int maxVars;
    private transient int maxClauses;

    @Override public String id() { return "sat4j-counting"; }
    @Override public String type() { return "java"; }
    @Override public boolean incremental() { return true; }

    @Override
    protected SATSolver createSolver() {
        created++;
        return new Timed(new SAT4J(SolverFactory.instance().defaultSolver()));
    }

    public int translations() { return created; }
    public long solveNs() { return solveNs; }
    public int maxVars() { return maxVars; }
    public int maxClauses() { return maxClauses; }

    /** Delegates to SAT4J; times solve() and records the CNF size. */
    private final class Timed implements SATSolver {
        private final SATSolver d;
        Timed(SATSolver d) { this.d = d; }
        @Override public int numberOfVariables() { return d.numberOfVariables(); }
        @Override public int numberOfClauses() { return d.numberOfClauses(); }
        @Override public void addVariables(int n) { d.addVariables(n); }
        @Override public boolean addClause(int[] lits) { return d.addClause(lits); }
        @Override public boolean valueOf(int v) { return d.valueOf(v); }
        @Override public void free() { d.free(); }
        @Override public boolean solve() throws SATAbortedException {
            maxVars = Math.max(maxVars, d.numberOfVariables());
            maxClauses = Math.max(maxClauses, d.numberOfClauses());
            long t0 = System.nanoTime();
            try {
                return d.solve();
            } finally {
                solveNs += System.nanoTime() - t0;
            }
        }
    }
}
