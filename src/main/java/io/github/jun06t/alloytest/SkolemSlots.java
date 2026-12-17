package io.github.jun06t.alloytest;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import kodkod.ast.Expression;
import kodkod.ast.Formula;
import kodkod.ast.Relation;
import kodkod.ast.visitor.AbstractReplacer;
import kodkod.engine.config.Options;
import kodkod.engine.fol2sat.Skolemizer;
import kodkod.engine.fol2sat.UnboundLeafException;
import kodkod.instance.Bounds;
import kodkod.util.nodes.AnnotatedNode;

/**
 * Skolemizes each command goal on its own, before the goal is put under its
 * selector guard, and lets goals share skolem relations ("slots").
 *
 * <p>Why: Kodkod skolemizes existentials only at the top level of the formula
 * it translates (and, up to the skolem depth, under universal quantifiers there);
 * under {@code sel => some x | ...} that does not happen and the
 * CNF gets much harder. Skolemizing each goal separately restores this. But if
 * every goal adds its own skolem relations, Kodkod's symmetry breaking (which
 * orders relations by arity, then name, and stops after
 * {@code options.symmetryBreaking()} bits) spends its budget on those skolem
 * relations instead of the model's relations. Standard Alloy never has this
 * problem, because Kodkod skolemizes after it has generated the symmetry-breaking
 * predicate.
 *
 * <p>Only one command's goal is active in a solve, so the k-th skolem relation
 * of every goal with the same arity and bounds can be the same relation. The
 * number of skolem relations is then the maximum over the goals, not their sum.
 * Slot names start with "~" so they sort after model relations of the same arity.
 */
final class SkolemSlots {
    private final Bounds shared;
    private final Options options;
    private final Map<String, List<Relation>> slots = new HashMap<>();
    private int created;

    SkolemSlots(Bounds shared, Options options) {
        this.shared = shared;
        this.options = options;
    }

    /** The skolemized goal, using slot relations that are bound in the shared bounds. */
    Formula skolemize(Formula goal) {
        Bounds scratch = shared.clone();
        Set<Relation> before = new HashSet<>(scratch.relations());
        Formula sk;
        try {
            sk = Skolemizer.skolemize(AnnotatedNode.annotate(goal), scratch, options).node();
        } catch (UnboundLeafException e) {
            // A relation without concrete bounds (e.g. an unresolved symbolic bound): keep
            // the goal as it is. The answer is the same; only the speed-up is lost.
            return goal;
        }

        Map<String, Integer> used = new HashMap<>();
        Map<Relation, Relation> replace = new HashMap<>();
        for (Relation r : scratch.relations()) {
            if (before.contains(r)) continue;
            String key = r.arity() + "|" + scratch.lowerBound(r) + "|" + scratch.upperBound(r);
            int k = used.merge(key, 1, Integer::sum) - 1;
            List<Relation> list = slots.computeIfAbsent(key, x -> new ArrayList<>());
            if (list.size() <= k) {
                Relation slot = Relation.nary("~skolem" + created, r.arity());
                created++;
                shared.bound(slot, scratch.lowerBound(r), scratch.upperBound(r));
                list.add(slot);
            }
            replace.put(r, list.get(k));
        }
        if (replace.isEmpty()) return sk;
        return sk.accept(new AbstractReplacer(new HashSet<>()) {
            @Override public Expression visit(Relation r) {
                Relation x = replace.get(r);
                return x != null ? x : r;
            }
        });
    }

    int slotCount() { return created; }
}
