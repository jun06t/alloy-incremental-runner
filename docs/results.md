# Results

Per-step results of the PoC. Timings here are not benchmarks: Steps 0–2 were run at
low CPU priority (`LOWPRIO=1`) while the machine was busy with other work.

## Environment

| Item | Value |
| --- | --- |
| Date | 2026-12-17 |
| OS | macOS 26.6 |
| CPU / RAM | Apple M5 Pro, 18 cores / 48 GB |
| Java | OpenJDK 27.0.1.1 (Temurin-27.0.1.1+4) |
| Alloy | 6.2.0 release jar `org.alloytools.alloy.dist.jar` (21,062,377 bytes) |
| Jar SHA-256 | `6b8c1cb5bc93bedfc7c61435c4e1ab6e688a242dc702a394628d9a9801edb78d` |
| Jar manifest | `Bundle-Version: 6.2.0.202501090817`, `Git-SHA: 794226dd07b536fe35c5ca44b529417183cd629b` |
| SAT solver | SAT4J bundled in the Alloy jar (exact version not recorded in the jar) |

## Step 0: environment — done

```bash
scripts/setup.sh
```

The required classes are present in the jar: `kodkod.engine.fol2sat.Translator`,
`Translation`, `kodkod.engine.satlab.SATSolver`, `SATFactory`,
`edu.mit.csail.sdg.alloy4.A4Reporter`, `org.sat4j.specs.ISolver`.

### Provenance of the jar (open issue)

The pinned hash shows that the jar has not changed since it was pinned. It does not prove the jar is authentic:

- The GitHub release publishes no checksum or signature for the jar (the API's
  asset `digest` is null).
- Maven Central's `org.alloytools:org.alloytools.alloy.dist:6.2.0` jar is a
  **different build** (SHA-1 `f399311928e4e9f5cc8a6c09facc36c6dd4f4b9c`, 21,064,917 bytes).
  141 entries differ from the release jar, including class files. Maven Central does
  provide a PGP signature (`.asc`) for its jar. That signature has not been checked yet.
- The release jar's `Git-SHA` (`794226d`) is not the commit of the `v6.2.0` tag
  (`59ba203`). The jar was built from another commit, so **the `v6.2.0` source does not exactly match
  the jar**. Example: in the tag source `SATFactory.instance()` is overridable, but
  in the jar it is `final` and subclasses override `createSolver()` instead.
  Treat the jar (via `javap`) as the reference, not the tag source.
- The same hash was obtained from an independent earlier download of the same URL.
  This shows only that both downloads returned the same file.

## Step 1: SAT4J assumptions — pass

```bash
poc/incremental-sat/run.sh SatSmoke
# OK: SAT -> UNSAT -> SAT
```

One SAT4J solver answers SAT, UNSAT, SAT for three assumption sets without a reset.
This step shows only that the assumptions are independent of each other. It does not involve Alloy.

## Step 2: Kodkod CNF reuse — pass

```bash
poc/incremental-sat/run.sh KodkodSmoke
poc/incremental-sat/run.sh KodkodSmoke --corrupt-mapping   # must FAIL (exit 1)
```

### Method

For common formula `C` and test conditions `T1..Tn`:

1. Add a fresh unary selector relation `Si` per test, upper bound = the universe's
   first atom, lower bound empty. No atom is added, so the universe is unchanged.
2. Translate `C && (some S1 => T1) && ... && (some Sn => Tn)` once with
   `Translator.translate(formula, bounds, options)`, with `options.setSolver(CapturingFactory)`.
3. Get each selector's variable from `Translation.primaryVariables(Si)`. The run stops if
   a selector has anything other than exactly one variable. Variable numbers are never guessed.
4. For test i, call `CapturingSolver.solve(assumptions)` with `+var(Si)` and `-var(Sj)` for j ≠ i.
5. Compare with a standard `kodkod.engine.Solver` solve of `C && Ti` on the original
   bounds (no selectors). For SAT, decode the model with `Translation.interpret()`
   and check `C && Ti` with `Evaluator`. Also check that only `Si` is non-empty.
6. Run each scenario's tests in declared order, shuffled order (seed 42) and declared
   order again. Every answer must be the same each time.

Options: Kodkod defaults (`symmetryBreaking=20`, `sharing=3`, `skolemDepth=0`, `bitwidth=4`).

### Result

| Scenario | Tests | SAT / UNSAT | Translations | Vars | Clauses |
| --- | --- | --- | --- | --- | --- |
| single-atom (plan example) | 2 | 1 / 1 | 1 | 5 | 3 |
| independent-common | 5 | 4 / 1 | 1 | 34 | 39 |
| graph-3-nodes (symmetry breaking active) | 7 | 4 / 3 | 1 | 144 | 277 |
| constant-conditions | 5 | 3 / 2 | 1 | 13 | 10 |
| unsat-common | 2 | 0 / 2 | 1 (trivial) | – | – |

All 21 answers match the standard solve. Every SAT model satisfies `C && Ti`. Answers do not
change across orders or repetitions. The standard approach translates once per
test: 21 translations in total, against 5 here (one per scenario).

The negative control (selector mapping rotated) produces mismatches and exits 1,
so the comparison does detect a wrong mapping.

### Findings

- **APIs in the 6.2.0 jar.** `Translator.translate` is public and returns
  `Translation.Whole`, which has `primaryVariables(Relation)`, `numPrimaryVariables()`,
  `cnf()`, `trivial()` and `interpret()`. This was checked with `javap` against the jar.
- **`SATSolver` has no assumptions.** The interface has only `solve()`. Assumptions
  need a custom solver (`CapturingSolver`) that keeps the CNF in SAT4J and adds
  `solve(int[])`. `interpret()` works on the model of the last solve.
- **Constant conditions keep their selectors.** Conditions `TRUE`, `FALSE`, or decided
  by exact bounds still gave each selector one variable, and their answers were correct.
- **Trivial translations.** If the guarded formula simplifies to a constant before
  CNF generation, no selector variables exist. Since the formula then has the same
  value for every selector assignment, every test gets that value. Only the
  "always UNSAT" case (`unsat-common`) was observed. The CNF was a single empty clause.
- **Symmetry breaking.** The symmetry-breaking predicate is computed once for the
  shared bounds. Selectors bound to atom 0 make that atom distinguishable, which can
  only reduce the symmetries that are broken. Answers matched in the graph scenario. This
  still needs to be re-examined for Alloy models (Step 3), where per-command bounds and
  symmetry settings come from Alloy.
- **Not used:** `Translation.Incremental` / `translateIncremental`. It adds
  constraints permanently, so it cannot switch between independent tests or continue
  after UNSAT.

### Open points for Step 3

- Where Alloy builds `Formula`/`Bounds`/`Options` per command, and whether commands
  with the same scope produce identical bounds and options so one translation can serve all of them.
- `check` negates the assertion. Facts and the negation must be included once and only once.
- Whether Alloy-level formula optimizations (skolemization, top-level predicate
  bounds tightening) differ per command.
