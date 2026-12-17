package io.github.jun06t.alloytest;

import java.util.ArrayList;
import java.util.List;

import kodkod.engine.satlab.SATFactory;
import kodkod.engine.satlab.SATSolver;

/**
 * SATFactory handed to Kodkod via {@code Options.setSolver}. Every solver it
 * creates is a {@link CapturingSolver}; the list of created solvers doubles as
 * the count of CNF translations performed.
 */
public final class CapturingFactory extends SATFactory {
    private static final long serialVersionUID = 1L;

    private final boolean keepClauses;
    private final transient List<CapturingSolver> created = new ArrayList<>();

    public CapturingFactory(boolean keepClauses) {
        this.keepClauses = keepClauses;
    }

    @Override public String id() { return "capturing-sat4j"; }
    @Override public String type() { return "java"; }
    @Override public boolean incremental() { return true; }

    @Override
    protected SATSolver createSolver() {
        CapturingSolver s = new CapturingSolver(keepClauses);
        created.add(s);
        return s;
    }

    public int translations() { return created.size(); }
    public CapturingSolver last() { return created.get(created.size() - 1); }
}
