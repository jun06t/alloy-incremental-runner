package io.github.jun06t.alloytest;

import java.util.ArrayList;
import java.util.List;

import kodkod.engine.satlab.SATAbortedException;
import kodkod.engine.satlab.SATSolver;
import org.sat4j.core.VecInt;
import org.sat4j.minisat.SolverFactory;
import org.sat4j.specs.ContradictionException;
import org.sat4j.specs.ISolver;
import org.sat4j.specs.TimeoutException;

/**
 * A Kodkod {@link SATSolver} that keeps the CNF Kodkod produces inside one
 * SAT4J instance so it can be solved many times under different assumptions.
 *
 * <p>Kodkod's {@code SATSolver} interface has no assumption-based solve, so
 * {@link #solve(int[])} is the extension point used by the PoC. {@link #valueOf}
 * reads the model of the last solve, which lets
 * {@code Translation.interpret()} decode the instance for the active test.
 *
 * <p>The clauses are also copied (when {@code keepClauses} is true) so that the
 * captured CNF can be inspected or dumped.
 */
public final class CapturingSolver implements SATSolver {
    private final ISolver solver = SolverFactory.newDefault();
    private final boolean keepClauses;
    private final List<int[]> clauses = new ArrayList<>();
    private int vars;
    private int clauseCount;
    /** True once an added clause made the CNF unsatisfiable regardless of assumptions. */
    private boolean contradiction;
    /** Result of the last solve: null before any solve. */
    private Boolean lastResult;
    private int solveCount;

    public CapturingSolver(boolean keepClauses) {
        this.keepClauses = keepClauses;
    }

    @Override public int numberOfVariables() { return vars; }
    @Override public int numberOfClauses() { return clauseCount; }

    @Override
    public void addVariables(int numVars) {
        if (numVars < 0) throw new IllegalArgumentException("numVars < 0: " + numVars);
        if (numVars > 0) {
            vars += numVars;
            solver.newVar(vars);
        }
    }

    @Override
    public boolean addClause(int[] lits) {
        clauseCount++;
        if (keepClauses) clauses.add(lits.clone());
        if (contradiction) return false;
        try {
            solver.addClause(new VecInt(lits.clone()));
            return true;
        } catch (ContradictionException e) {
            // The CNF alone is UNSAT; every query will be UNSAT whatever the assumptions.
            contradiction = true;
            return false;
        }
    }

    /** Solve without assumptions (what Kodkod itself would do). */
    @Override
    public boolean solve() {
        return solve(new int[0]);
    }

    /** Solve the captured CNF under the given assumption literals. */
    public boolean solve(int... assumptions) {
        Boolean r = solve(0, assumptions);
        if (r == null) throw new SATAbortedException("SAT4J timed out");
        return r;
    }

    /**
     * Solve under the given assumptions, giving up after {@code limitMs} ms (0 = no limit).
     * Returns null if the limit was reached; the solver can be used again afterwards.
     */
    public Boolean solve(long limitMs, int... assumptions) {
        solveCount++;
        if (contradiction) {
            lastResult = Boolean.FALSE;
            return false;
        }
        for (int lit : assumptions) {
            int v = Math.abs(lit);
            if (v < 1 || v > vars) throw new IllegalArgumentException("assumption " + lit + " !in [1.." + vars + "]");
        }
        if (limitMs > 0) solver.setTimeoutMs(limitMs);
        else solver.setTimeout(Integer.MAX_VALUE);
        try {
            lastResult = solver.isSatisfiable(new VecInt(assumptions.clone()));
            return lastResult;
        } catch (TimeoutException e) {
            lastResult = null;
            return null;
        }
    }

    @Override
    public boolean valueOf(int variable) {
        if (!Boolean.TRUE.equals(lastResult)) throw new IllegalStateException("last solve was not SAT");
        if (variable < 1 || variable > vars) throw new IllegalArgumentException(variable + " !in [1.." + vars + "]");
        return solver.model(variable);
    }

    @Override
    public void free() {
        // Kodkod may call free() on its own; the PoC keeps the solver until it is done.
    }

    public boolean contradiction() { return contradiction; }
    public int solveCount() { return solveCount; }
    public List<int[]> clauses() { return clauses; }
}
