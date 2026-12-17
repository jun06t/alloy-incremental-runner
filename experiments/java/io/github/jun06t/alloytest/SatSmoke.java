package io.github.jun06t.alloytest;

import org.sat4j.core.VecInt;
import org.sat4j.minisat.SolverFactory;
import org.sat4j.specs.ISolver;

/**
 * Step 1: check that one SAT4J solver instance answers independent queries
 * under different assumptions (SAT -> UNSAT -> SAT) without being reset.
 */
public class SatSmoke {
    public static void main(String[] args) throws Exception {
        ISolver s = SolverFactory.newDefault();
        s.newVar(3);

        // x=1, a=2, b=3
        // x is true. Enabling a requires not x; enabling b requires x.
        s.addClause(new VecInt(new int[]{1}));
        s.addClause(new VecInt(new int[]{-2, -1}));
        s.addClause(new VecInt(new int[]{-3, 1}));

        boolean[] actual = {
            s.isSatisfiable(new VecInt(new int[]{-2, 3})),
            s.isSatisfiable(new VecInt(new int[]{2, -3})),
            s.isSatisfiable(new VecInt(new int[]{-2, 3}))
        };
        boolean[] expected = {true, false, true};
        if (!java.util.Arrays.equals(actual, expected))
            throw new AssertionError(java.util.Arrays.toString(actual));
        System.out.println("OK: SAT -> UNSAT -> SAT");
    }
}
