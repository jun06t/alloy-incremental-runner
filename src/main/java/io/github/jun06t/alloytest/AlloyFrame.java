package io.github.jun06t.alloytest;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

import edu.mit.csail.sdg.alloy4.A4Reporter;
import edu.mit.csail.sdg.ast.Command;
import edu.mit.csail.sdg.ast.Expr;
import edu.mit.csail.sdg.ast.ExprConstant;
import edu.mit.csail.sdg.ast.Sig;
import edu.mit.csail.sdg.translator.A4Options;
import edu.mit.csail.sdg.translator.A4Solution;
import edu.mit.csail.sdg.translator.Simplifier;
import edu.mit.csail.sdg.translator.TranslateAlloyToKodkod;
import kodkod.ast.Formula;
import kodkod.ast.Relation;
import kodkod.engine.PardinusSolver;
import kodkod.engine.config.ExtendedOptions;
import kodkod.instance.PardinusBounds;

/**
 * The Kodkod problem that Alloy builds for one command, taken just before
 * Alloy would solve it.
 *
 * <p>Alloy 6.2.0 has no public API that returns a command's Kodkod formula and
 * bounds. This class repeats what {@code TranslateAlloyToKodkod.execute_command}
 * and {@code A4Solution.solve} do up to the call into the solver, using
 * reflection for the members that are not public:
 *
 * <ul>
 * <li>{@code TranslateAlloyToKodkod(A4Reporter, A4Options, Iterable<Sig>, Command)} (private constructor:
 *     computes scopes and bounds)</li>
 * <li>{@code TranslateAlloyToKodkod.makeFacts(Expr)} (private: sig/field facts plus the given facts)</li>
 * <li>{@code TranslateAlloyToKodkod.cform(Expr)} (private: one Alloy formula to Kodkod)</li>
 * <li>{@code TranslateAlloyToKodkod.frame}, {@code A4Solution.formulas}, {@code A4Solution.solver} (private fields)</li>
 * <li>{@code A4Solution.getBounds()} (package-private)</li>
 * </ul>
 *
 * Nothing in the Alloy jar is modified. If a member is missing (another Alloy
 * version), construction fails with an exception instead of guessing.
 */
public final class AlloyFrame {
    private static final Constructor<TranslateAlloyToKodkod> CTOR;
    private static final Method MAKE_FACTS;
    private static final Method CFORM;
    private static final Method GET_BOUNDS;
    private static final Field FRAME;
    private static final Field FORMULAS;
    private static final Field SOLVER;

    static {
        try {
            CTOR = TranslateAlloyToKodkod.class.getDeclaredConstructor(A4Reporter.class, A4Options.class, Iterable.class, Command.class);
            MAKE_FACTS = TranslateAlloyToKodkod.class.getDeclaredMethod("makeFacts", Expr.class);
            CFORM = TranslateAlloyToKodkod.class.getDeclaredMethod("cform", Expr.class);
            FRAME = TranslateAlloyToKodkod.class.getDeclaredField("frame");
            GET_BOUNDS = A4Solution.class.getDeclaredMethod("getBounds");
            FORMULAS = A4Solution.class.getDeclaredField("formulas");
            SOLVER = A4Solution.class.getDeclaredField("solver");
            for (var m : List.of(CTOR, MAKE_FACTS, CFORM, FRAME, GET_BOUNDS, FORMULAS, SOLVER)) m.setAccessible(true);
        } catch (ReflectiveOperationException e) {
            ExceptionInInitializerError err = new ExceptionInInitializerError("Alloy internals differ from 6.2.0: " + e);
            err.initCause(e);
            throw err;
        }
    }

    private final TranslateAlloyToKodkod tr;
    private final A4Solution frame;
    private final List<Formula> formulas;
    private final ExtendedOptions options;

    /**
     * Build the frame of {@code cmd} and add the sig/field facts and {@code facts}.
     * The command's own goal is not added; translate goals with {@link #goal}.
     */
    @SuppressWarnings("unchecked")
    public AlloyFrame(A4Reporter rep, A4Options opt, Iterable<Sig> sigs, Command cmd, Expr facts)
            throws ReflectiveOperationException {
        try {
            tr = CTOR.newInstance(rep, opt, sigs, cmd);
            MAKE_FACTS.invoke(tr, facts == null ? ExprConstant.TRUE : facts);
        } catch (InvocationTargetException e) {
            throw unwrap(e);
        }
        frame = (A4Solution) FRAME.get(tr);
        formulas = (List<Formula>) FORMULAS.get(frame);
        options = ((PardinusSolver) SOLVER.get(frame)).options();
    }

    /** Translate an Alloy formula (a command goal) in this frame's relations. */
    public Formula goal(Expr e) throws ReflectiveOperationException {
        try {
            return (Formula) CFORM.invoke(tr, e);
        } catch (InvocationTargetException ex) {
            throw unwrap(ex);
        }
    }

    /**
     * The exception Alloy threw inside a reflective call (for example a type error in a
     * goal), so that messages name the real problem and not InvocationTargetException.
     */
    private static ReflectiveOperationException unwrap(InvocationTargetException e) {
        if (e.getCause() instanceof RuntimeException r) throw r;
        if (e.getCause() instanceof Error err) throw err;
        return e;
    }

    /**
     * The shared part of the problem, as {@code A4Solution.solve} prepares it:
     * bounds simplification when {@code opt.inferPartialInstance} is set, then
     * {@code r = r} for every relation so Kodkod keeps unmentioned relations.
     * Call once, after all goals have been translated.
     */
    public Formula finishShared(A4Reporter rep, A4Options opt) {
        if (opt.inferPartialInstance && !formulas.isEmpty() && !new Simplifier().simplify(rep, frame, formulas))
            formulas.add(Formula.FALSE);
        List<Formula> all = new ArrayList<>(formulas);
        for (Relation r : bounds().relations()) all.add(r.eq(r));
        return Formula.and(all);
    }

    /** The frame's current bounds (read again each time: the Simplifier may tighten them). */
    public PardinusBounds bounds() {
        try {
            return (PardinusBounds) GET_BOUNDS.invoke(frame);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    public ExtendedOptions options() { return options; }
}
