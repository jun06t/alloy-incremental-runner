# Results

Per-step results of the PoC. Timings here are not benchmarks: Steps 0–4 were run at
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

## Step 3: Alloy static models end to end — pass

(The runner was called `StaticBatch` when Step 3 was done. It was renamed `AlloyBatch` in Step 4, when temporal support was added.)

```bash
F="fixtures/static/owner.als fixtures/static/graph.als fixtures/static/misc.als"
poc/incremental-sat/run.sh AlloyBatch $F
poc/incremental-sat/run.sh AlloyBatch --corrupt-mapping $F   # must FAIL (exit 1)
DEBUG_GROUPS=1 poc/incremental-sat/run.sh AlloyBatch $F      # print group keys
```

### Route taken: B (selectors injected at the Kodkod level)

Route A (a temporary Alloy model with selector sigs) was not used, for two reasons:

- A selector needs a relation with exactly one candidate tuple. In Alloy that needs
  a new `one sig`, which adds an atom and changes `univ`.
- More importantly, the selector's SAT variable number can only be read from Kodkod's
  `Translation`. Alloy runs that translation internally and does not return it. A CNF
  without the variable mapping is not usable, and guessing numbers is not allowed.

Alloy 6.2.0 also has no public API that returns a command's Kodkod formula and bounds
(`A4Solution` keeps them in private or package-private members, and
`TranslateAlloyToKodkod.execute_command` goes straight from translation to solving).
`AlloyFrame` therefore repeats `execute_command` and `A4Solution.solve` up to the
solver call, using reflection for these members (no change to the jar, no fork):

| Member | Visibility | Used for |
| --- | --- | --- |
| `TranslateAlloyToKodkod(A4Reporter, A4Options, Iterable<Sig>, Command)` | private ctor | scopes and bounds (`ScopeComputer`, `BoundsComputer`) |
| `TranslateAlloyToKodkod.makeFacts(Expr)` | private | sig/field facts plus module facts |
| `TranslateAlloyToKodkod.cform(Expr)` | private | translate each command goal in the shared frame |
| `TranslateAlloyToKodkod.frame` | private field | the `A4Solution` being built |
| `A4Solution.formulas`, `A4Solution.solver` | private fields | fact formulas, Pardinus options |
| `A4Solution.getBounds()` | package-private | `PardinusBounds` |

The public `Simplifier` is applied to the shared formulas, and `r = r` is added for every
relation, as `A4Solution.solve` does.

### Method

1. Parse with `CompUtil.parseEverything_fromFile` and list the commands with `getAllCommands`.
2. Baseline: `TranslateAlloyToKodkod.execute_command` per command, with default
   `A4Options` (SAT4J, symmetry 20, skolemDepth 0, inferPartialInstance on).
3. Separate each command's goal from the module facts. `CompModule.resolveCommand`
   builds the formula as `globalFacts.and(goal)`, where the goal is the predicate body,
   or the negated assertion for `check`. `and` flattens both sides into one
   `ExprList AND` with the facts first. The goal is what remains after the leading conjuncts
   that are `isSame` as the module facts' conjuncts. If the formula has any other shape,
   the command falls back to standard Alloy, so a wrong split cannot happen silently.
4. Group commands whose frames have identical bounds (universe, every relation's
   lower/upper bounds by name, int bounds) and identical Kodkod options.
5. Per group: build one frame, translate every goal in it with `cform`, and guard
   goal i with selector `$sel_i` (upper bound = first atom of the universe). Then translate
   once with `CapturingFactory` and answer each command by assumptions, as in Step 2.
6. For SAT answers, decode the instance with `Translation.interpret()`. Check with
   `Evaluator` that it satisfies the shared formula (facts) and that command's goal, and that
   only its selector is set.
7. Unsupported commands (greedy commands with a parent, growable sigs, temporal formulas,
   or a goal that cannot be split) fall back to standard Alloy. They are marked `fallback`
   and never skipped. With the Step 4 example model (`var` field, `after`), both
   commands were detected as temporal and fell back, and both answers were correct.

### Result

| Fixture | Commands | SAT / UNSAT | Standard translations | Shared translations | Fallback |
| --- | --- | --- | --- | --- | --- |
| owner.als | 7 | 4 / 3 | 7 | 2 | 0 |
| graph.als | 14 | 8 / 6 | 14 | 4 | 0 |
| misc.als | 9 | 6 / 3 | 9 | 7 | 0 |
| total | 30 | 18 / 12 | 30 | 13 | 0 |

All 30 answers match standard Alloy and every `expect`. Every SAT instance satisfies
its command's goal under the facts. The standard Alloy 6.2.0 CLI (`exec`) gave the same
answers for all three fixtures. Note that the CLI loads a native solver, while the
Java API baseline uses SAT4J.

The negative control (selector mapping rotated) gives 16 failures and exits 1. The
only commands that still pass are ones whose groups are all UNSAT, where
rotating selectors cannot change the answer.

### Findings

- **`expect 1` turns symmetry breaking off.** `A4Solution`'s constructor sets
  `symmetry = (expected == 1 ? 0 : opt.symmetry)`. Commands with the same scope therefore
  split into two groups: `expect 1` (symmetry 0) and the rest (symmetry 20). That is why
  owner.als needs 2 translations, and graph.als needs 4 instead of 2. The grouping follows
  the plan's rule: only commands with identical solver and translation settings are batched.
  Symmetry breaking does not change SAT/UNSAT. Using one setting for a
  whole group would merge these groups, but the instances shown for `expect 1` commands
  would then differ from standard Alloy. This decision is left for later (Step 5/6).
- **`check` already includes its negation.** `Command.formula` for `check` is
  `facts && !assertion`, so the goal is used as is. There is no double negation, and the facts
  are added once at the top level.
- **Grouping cost.** Grouping builds a frame (scopes and bounds, no CNF) for every
  command. This cost must be included in the Step 5 measurements.
- **Selectors and symmetry.** As in Step 2, selectors use atom 0. In these fixtures
  atom 0 is a sig atom (for example `Node$0`). Results matched with symmetry breaking active.
- **Counterexample output.** Instances are checked at the Kodkod level. They are not
  converted back to an `A4Solution` (Alloy's own instance and XML output) yet.
- **Dependence on internals.** The approach depends on six non-public members of
  Alloy 6.2.0. Each Alloy upgrade has to re-check them, which is a maintenance cost. A small
  public hook in Alloy, such as returning the command's formula and bounds before solving,
  would remove the reflection.

## Step 4: Alloy 6 temporal models — pass

```bash
F="fixtures/static/*.als fixtures/temporal/*.als"
poc/incremental-sat/run.sh AlloyBatch $F
poc/incremental-sat/run.sh AlloyBatch --corrupt-mapping $F   # must FAIL (exit 1)
```

### How Pardinus solves a temporal command

`TemporalPardinusSolver` (and its `SolutionIterator`, which Alloy uses with an
incremental solver such as SAT4J) does not keep one CNF for the whole time
horizon. `TemporalTranslator.translate()` reduces the LTL formula to a static
formula over explicit states. Then, for each trace length `L` from
`minTraceLength` to `maxTraceLength`, the solver runs `expand(L)` to make static
bounds for a lasso trace of `L` states, translates to CNF, and solves. It stops at the
first SAT length. `N steps` means `1..N`. `TemporalTranslator`, `expand`,
`translate`, `TemporalInstance` and the trace length options are all public.

### Method

The Step 3 method is applied to each trace length:

1. Build the selector-guarded formula as in Step 3. Selectors are static (not `var`)
   relations, so a guard holds in every state of the trace.
2. Make one `TemporalTranslator` for the guarded formula and, for each `L` from min to
   max, `expand(L)` and translate once. The calls are made in the same order as Pardinus:
   `translate()` before the first `expand`, and again after each later `expand`.
3. On each length's CNF, solve every command that is still open under its assumptions.
   A command is SAT at the first length where it is SAT. It is UNSAT only if it is
   UNSAT at every length. The loop ends when no command is open.
4. For SAT, build a `TemporalInstance` from the decoded instance and check with
   `Evaluator` that the shared formula and that command's goal hold at state 0. Also
   compare the trace length with the standard `A4Solution.getTraceLength()`.
5. The trace length bounds are part of the group key, so only commands with the same
   `steps` range share CNFs.

Baseline translations are now counted with `CountingSat4jFactory`. This is the same
solver as Alloy's default `SAT4JRef`, and it counts every CNF it creates.
`A4Reporter.translate` is called once per command, so it undercounts temporal
commands. The Step 3 counts are unchanged with the new counter (30 standard / 13 shared).

### Result

| Fixture | Commands | SAT / UNSAT | Standard translations | Shared translations |
| --- | --- | --- | --- | --- |
| temporal/flag.als | 7 | 5 / 2 | 12 | 7 |
| temporal/jobs.als | 16 | 9 / 7 | 48 | 19 |
| static (all 3, for regression) | 30 | 18 / 12 | 30 | 13 |
| total | 53 | 32 / 21 | 90 | 39 |

All 53 answers match standard Alloy and every `expect`. For every temporal SAT
command, the trace length of the shared-CNF instance is the same as standard
Alloy's (1 to 5 in these fixtures), and the trace satisfies the goal. The fixtures cover:
`after`, `always`, `eventually`, past operators (`once`, `historically`), lassos
(`eventually always`), fixed length `2..2 steps`, ranges `3..4` and `1..2`, and the same
check with 1, 2, 3 and 4 steps (UNSAT, UNSAT, SAT, SAT).

The negative control fails 27 commands, temporal ones included. Rotated selectors
change the decoded trace and the trace length at which commands become SAT.

### Findings

- **Reuse is per trace length.** Pardinus makes a new CNF for each length, so the
  shared approach also translates once per length per group, not once per group. A group
  with range `1..N` costs up to `N` translations, compared with up to `N` per command
  for standard Alloy. UNSAT commands always pay for every length, and the shared CNF lets
  them share those translations.
- **Same symmetry and `steps` split as Step 3.** `expect 1` commands (symmetry off)
  and other commands form separate groups. Different `steps` ranges form separate groups too.
- **Trivial translations.** If the guarded formula is constant at some length, it has
  the same value for every command. TRUE makes all open commands SAT at that length, and
  FALSE moves on to the next length. Pardinus instead skips trivial lengths while looking
  for a non-trivial one. The two differ only if a formula is trivially TRUE at a length
  and not SAT at the next one. That case did not occur here. It is recorded as a
  known difference that has not been tested.
- **A4Solution.isTemporal() is true for static models too** in 6.2.0, because Alloy
  wraps every instance in a `TemporalInstance`. Whether a command is temporal is
  taken from the Kodkod options instead.
- **Trace output.** SAT traces are checked as Kodkod `TemporalInstance`s. They are not
  converted back to Alloy's instance format, the same as in Step 3.

## Step 5: benchmarks on generated models — pass (correctness), mixed (speed)

### Models

`benchmarks/gen.py` writes three families of public, self-made models with 5, 10, 20,
50 and 100 `run`/`check` commands each, all with the same scope inside a file. The
generator uses a fixed seed, so it always writes the same files.

| Family | Model | Scope | What it stresses |
| --- | --- | --- | --- |
| `static` | directed graph, one sig, two small facts | `for 6` | many cheap translations |
| `domain` | people, teams, projects, tasks: 5 sigs, 9 fields, 10 shared facts | `for 4` | shared facts that cost more to translate |
| `temporal` | job lifecycle with `var` fields | `for 3 but 5 steps` | one translation per trace length |

Commands come from parameterised templates, in shuffled order, with about 5% repeats.
`--fill-expect` runs the standard Alloy CLI on each file and writes its answers as the
`expect` values, so no expected result is guessed. Every file therefore has `expect 1` and
`expect 0` commands, which Alloy runs with different symmetry settings: each file forms
two groups.

### Method

```bash
benchmarks/run.sh            # all models; results/raw/<timestamp>/ (gitignored)
```

- `run.sh` refuses to start while another `java` process runs, and does not use `LOWPRIO`.
- For each model, `AlloyBatch` first checks correctness: both engines, model checks on.
- `Bench` then times one engine per JVM (`-Xmx4g`, the same jar and options).
  - Each JVM does 2 warmup runs and 5 measured runs, and the median is reported.
  - Times cover translation and solving of all commands. They do not include parsing (about
    the same for both engines), JVM start-up, or decoding SAT instances back to Alloy.
  - Standard Alloy (A) runs `TranslateAlloyToKodkod.execute_command` per command with
    Alloy's default SAT4J solver. The shared CNF (B) runs `AlloyBatch.runIncremental`, with
    its prep (goal extraction and skolemization) timed separately.
  - Peak RSS comes from `/usr/bin/time -l` for the whole JVM.
- On the 100-command models, B is also timed with `--batch-size` 5, 10, 20 and 50.
- `benchmarks/sanity/expect-mismatch.als` (a copy of `domain-010` with one `expect` flipped)
  must make `AlloyBatch` report exactly one FAIL.

Conditions: Apple M5 Pro (18 cores), 48 GB, macOS 26.6, OpenJDK 27.0.1.1. No other Alloy
or Java work ran, but other software kept the load average at about 4.8. Each
configuration was measured in one `run.sh` invocation. Differences of about 10–20 % between
neighbouring rows are within run-to-run noise.

### Result: correctness

All 15 models, 555 commands in total: answers equal standard Alloy and every `expect`
(SAT instances and traces checked with the Kodkod `Evaluator`; trace lengths equal). The
answer strings of the two `Bench` engines are identical in every timed configuration,
batch sizes included. The sanity model fails exactly one command (`FAIL: 1 of 10 commands`).

### Result: time (median ms, translation + solving)

| Model | Commands | Translations A → B | A total | B total | A / B | Solve A / B |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| domain | 5 | 5 → 2 | 29 | 19 | 1.5x | 5 / 4 |
| domain | 10 | 10 → 2 | 47 | 22 | 2.1x | 5 / 6 |
| domain | 20 | 20 → 2 | 72 | 28 | 2.6x | 9 / 9 |
| domain | 50 | 50 → 2 | 118 | 37 | 3.2x | 17 / 14 |
| domain | 100 | 100 → 2 | 242 | 73 | 3.3x | 49 / 44 |
| static | 5 | 5 → 1 | 14 | 12 | 1.2x | 3 / 5 |
| static | 10 | 10 → 2 | 22 | 25 | 0.9x | 4 / 11 |
| static | 20 | 20 → 2 | 38 | 40 | 1.0x | 10 / 26 |
| static | 50 | 50 → 2 | 68 | 53 | 1.3x | 14 / 33 |
| static | 100 | 100 → 2 | 171 | 186 | 0.9x | 64 / 154 |
| temporal | 5 | 18 → 9 | 32 | 18 | 1.8x | 3 / 4 |
| temporal | 10 | 36 → 9 | 34 | 21 | 1.7x | 4 / 4 |
| temporal | 20 | 84 → 10 | 73 | 45 | 1.6x | 11 / 18 |
| temporal | 50 | 217 → 10 | 217 | 126 | 1.7x | 41 / 42 |
| temporal | 100 | 404 → 10 | 377 | 151 | 2.5x | 68 / 53 |

Largest CNF (clauses, A / B), 100 commands: domain 5718 / 8324, static 4416 / 6755,
temporal 5321 / 6821. Peak RSS stayed between 140 and 450 MB for both engines, with no
consistent difference. It is dominated by the JVM and Alloy, not by the CNF.

### Result: batch size (100 commands, B)

| Batch size | domain: translations / ms | static: translations / ms | temporal: translations / ms |
| ---: | ---: | ---: | ---: |
| 5 | 21 / 122 | 21 / 278 | 99 / 273 |
| 10 | 11 / 101 | 11 / 327 | 54 / 229 |
| 20 | 6 / 86 | 6 / 215 | 30 / 188 |
| 50 | 3 / 88 | 3 / 262 | 15 / 171 |
| all | 2 / 73 | 2 / 186 | 10 / 151 |
| standard (A) | 100 / 242 | 100 / 171 | 404 / 377 |

### Findings

- **The gain is the translation time saved, minus a slower solve.** Where translation
  costs more than solving (domain, temporal), B is 1.5–3.3x faster, and the gain grows with
  the number of commands. Where translation is already cheap (static graph, a few ms per
  command), B is between 0.85x and 1.3x: the saved translations are eaten by solving.
- **Solving a shared CNF is slower per command.** The shared CNF has the guards of all
  commands, and SAT4J keeps learnt clauses and heuristics across solves. In the static
  family this made total solving 1.7–2.8x slower than solving each command alone, with no
  single slow command. The other families did not show this.
- **Skolemization must be done per goal (fixed in this step).** Kodkod skolemizes
  top-level existentials only. Under a guard `sel => some x | ...`, it no longer does, and
  the CNF got much harder. With the static model at scope 10, one UNSAT command took 1.7 s
  instead of 20 ms, the same as standard Alloy with `skolemDepth = -1`. B now skolemizes
  each static goal before guarding it. Each goal's skolem relations would also take up
  Kodkod's symmetry-breaking budget (20 bits, relations ordered by arity then name), which
  made some checks 100x slower. Goals now share skolem relations with the same arity and
  bounds, named to sort after the model's relations (`SkolemSlots`). With 20 commands at
  scope 12, B went from 44.7 s to 0.22 s (A: 0.13 s). Temporal goals are not skolemized
  this way yet.
- **Smaller batches cost more.** Every batch size below "all" was slower than one CNF per
  group. On domain and temporal, every batch size was still faster than A. There is no reason here to
  limit the batch size. Batches mainly bound memory, and the CNF stays small at these sizes.
- **Two groups per file.** Because `expect 1` turns symmetry breaking off, each file needs
  two translations (domain, static) or two per trace length (temporal), not one.
- **What these numbers do not cover:** JVM start-up (B and A share it in a batch run),
  decoding instances into Alloy's format, models with large scopes or many sigs, and other
  SAT solvers (MiniSat, Glucose, etc.). Only SAT4J was measured.

## Step 6: Go/No-Go and CLI — conditional Go

### Additional checks

- **Order and repetition.** `benchmarks/order_check.py` writes variants of each model
  in which only the `run`/`check` lines move: reversed, three seeded shuffles, and every
  command twice in a row. On all fixtures and the 20- and 50-command benchmark models,
  55 files and 1578 commands match standard Alloy and `expect`.
- **Why the shared CNF solves slower (static family).** A new SAT4J instance per command,
  loaded with the same captured clauses, was slower in every family (solve time with 100
  commands: static 146 → 340 ms, domain 40 → 118 ms, temporal 51 → 227 ms). The learnt
  clauses kept between solves help, so they are not the cause. The cause is the larger
  shared CNF itself (the guards of all commands). This experiment was not kept in the code.
- **Fallback.** A test hook (`ALLOY_TEST_FAIL_SHARED=1`) makes every shared CNF fail. All
  53 fixture commands then run with standard Alloy and still pass. This found a bug on the
  fallback path: `A4Solution.isTemporal()` throws on UNSAT results, which turned those
  commands into ERROR (never into UNSAT). Fixed.

### Go criteria

| Criterion (from the plan) | Result |
| --- | --- |
| Same SAT/UNSAT as standard Alloy on every static and temporal target | Met: 53 fixture commands, 555 benchmark commands, 1578 order variants |
| Answers do not depend on the order or repetition of commands | Met |
| Fewer translations per same-scope group, and shorter elapsed time without caching | Translations: met everywhere. Time: met for `domain` (1.5–3.3x) and `temporal` (1.6–2.5x), not met for the cheap `static` graph at 10, 20 and 100 commands (0.85–0.95x) |
| Instances keep their original meaning, or the gap is stated | Instances and traces satisfy the original formulas (Kodkod `Evaluator`). They are not converted to Alloy's instance format, as stated in the README |
| Memory within limits | Met: peak RSS 140–450 MB for both engines, `-Xmx4g` |
| Target: 2x or more at 20–50 commands (provisional) | `domain`: 2.6x and 3.2x. `temporal`: 1.6x and 1.7x. `static`: 1.0x and 1.3x |

### Decision: conditional Go

- **Correctness is Go.** No mismatch was found in any configuration. Errors and
  unsupported commands fall back to standard Alloy, and every case of this is shown.
- **Speed is Go only where translation is a large share of the time.** That holds when
  shared facts are heavy (`domain`) or the time horizon is long (`temporal`). When
  translation takes a few ms per command, solving the shared CNF costs about as much as
  the saved translations, and the result can be slightly slower.
- **So the CLI offers both engines.** `--engine incremental` is the default, and
  `--engine baseline` is standard Alloy. Before relying on the speed-up for a test
  suite, measure it with `benchmarks/run.sh` or by timing both engines.
- **Open before a wider rollout:**
  - larger public models (for example from the Alloy distribution);
  - skolemization of temporal goals;
  - choosing the engine per group automatically;
  - converting instances to Alloy's format;
  - a per-command timeout.

### CLI

```bash
bin/alloy-test run fixtures/ --engine incremental --json results/raw/report.json
bin/alloy-test run fixtures/ --engine baseline
```

- Reads existing `.als` files without changes. Directories are searched recursively.
- Groups only commands whose Kodkod bounds and options are identical. This covers the
  scope (`exactly` included), `steps`, bitwidth, symmetry and solver settings. The groups
  are formed within one file. `--batch-size N` limits the commands per CNF.
- One row per command:
  - file, label, `expect`, actual answer
  - result: `PASS`, `FAIL`, `ERROR` or `NOEXPECT`
  - engine: `incremental`, `fallback` or `baseline`, with the fallback reason or the error
  - trace length and time
  - A parse error is one `ERROR` row for the file. No command is left out.
- Exit code: 1 on any `FAIL` or `ERROR`, 2 on usage errors, otherwise 0.
- `--json FILE` writes the same rows, plus a summary with translations, groups, translate,
  solve and total time.
- Each command's time is its own work: `execute_command` for baseline and fallback, its
  solves for incremental. The shared translation time is in the summary only.

### Automated tests

`scripts/test.sh` runs the following, and CI runs it on Java 17
(`.github/workflows/test.yml`):

- the Step 1–2 smoke tests;
- `AlloyBatch` on all fixtures and three benchmark models, with whole groups, with batch
  size 2, and with forced fallback;
- both negative controls (`--corrupt-mapping`), which must fail;
- the order check;
- CLI tests:
  - the two engines must give identical rows;
  - a flipped `expect` must be exactly one `FAIL`;
  - a parse error must be `ERROR`;
  - forced fallback must still pass;
  - usage errors must exit 2.
