import kodkod.engine.satlab.SATFactory;
import kodkod.engine.satlab.SATSolver;
import kodkod.solvers.SAT4J;
import org.sat4j.minisat.SolverFactory;

/**
 * The same solver as Alloy's default SAT4J factory ({@code kodkod.solvers.SAT4JRef}
 * creates {@code new SAT4J(SolverFactory.instance().defaultSolver())}), but it
 * counts how many solvers are created, which is the number of CNF translations.
 *
 * <p>Used for the standard-Alloy baseline. For temporal models Pardinus
 * translates once per trace length, so counting A4Reporter.translate calls
 * (one per command) would undercount.
 */
public final class CountingSat4jFactory extends SATFactory {
    private static final long serialVersionUID = 1L;
    private transient int created;

    @Override public String id() { return "sat4j-counting"; }
    @Override public String type() { return "java"; }
    @Override public boolean incremental() { return true; }

    @Override
    protected SATSolver createSolver() {
        created++;
        return new SAT4J(SolverFactory.instance().defaultSolver());
    }

    public int translations() { return created; }
}
