# alloy-incremental-runner

English | [日本語](README.ja.md)

An experiment in running many Alloy `run`/`check` commands with **one CNF translation**
instead of one translation per command.

> **Status: proof of concept.** `bin/alloy-test` runs `.als` test files, but it depends on
> Alloy 6.2.0 internals and has only been tested on the models in this repository.

## Why

Alloy translates every `run`/`check` command to a SAT problem (CNF) through
Kodkod/Pardinus, even when many commands share the same model, facts and scope.
In a test suite with many commands, this translation is repeated for every command.

This project checks whether one translation can be reused for a group of such
commands while giving **exactly the same SAT/UNSAT answers as standard Alloy**.
The goal is to reuse the translation, not to make the SAT solver faster.

## How it works

```txt
facts && (sel_1 => goal_1) && (sel_2 => goal_2) && ... && (sel_n => goal_n)
                         │
                         │  translate to CNF once (Kodkod/Pardinus)
                         ▼
                one CNF in one SAT4J solver
                         │
   command i:  solve with assumptions  sel_i = true, sel_j = false (j ≠ i)
```

1. Group commands whose Kodkod bounds and options are identical
   (same scope, bitwidth, symmetry setting, and so on).
2. For each command, take its goal: the predicate body for `run`, the negated
   assertion for `check`. Guard it with a fresh selector relation, which has exactly
   one SAT variable.
   Before guarding, each static goal is skolemized on its own, and goals share skolem
   relations. Without this, Kodkod does not skolemize existentials under a guard, and
   solving became up to 350x slower (see Step 5 in [docs/results.md](docs/results.md)).
3. Translate the guarded problem once. Read each selector's variable number from
   Kodkod's `Translation`. Variable numbers are never guessed.
4. Answer each command by solving the same CNF under assumptions that switch on only
   its selector (SAT4J's incremental solving).
5. For SAT answers, check that the decoded instance satisfies the facts and that
   command's goal. `bin/alloy-test` then compares the answer with `expect`.
   It does not run standard Alloy again. The differential tests (`AlloyBatch`,
   `scripts/test.sh`) also run standard Alloy and compare every answer with it.

Temporal models are translated once per trace length, as Pardinus does, and every
command that is still open is solved on each length's CNF.

Some commands run with standard Alloy instead, and are reported as `fallback`:

- commands that are not supported, for example greedy commands with a parent;
- commands whose shared CNF fails to build or solve, out-of-memory errors included.

No command is skipped, and an error is never reported as UNSAT.

## Status

| Step | What | Status |
| --- | --- | --- |
| 0 | Environment: Alloy 6.2.0 jar, pinned hash | done |
| 1 | SAT4J: SAT → UNSAT → SAT on one solver under assumptions | pass |
| 2 | Kodkod: translate once, answer several tests via selectors | pass |
| 3 | Alloy static models end to end | pass |
| 4 | Alloy 6 temporal models (Pardinus) | pass |
| 5 | Benchmarks on generated public models | pass (correctness); faster when translation dominates |
| 6 | Go/No-Go, CLI, CI | conditional Go: correct everywhere; faster when translation dominates |

Results so far:

- Step 2: 21 Kodkod-level tests in 5 scenarios match standard Kodkod.
  They need 5 translations instead of 21.
- Step 3: 30 commands in 3 Alloy files (18 SAT / 12 UNSAT) match standard Alloy and their
  `expect` values. They need 13 translations instead of 30.
- Step 4: 23 temporal commands in 2 Alloy files match standard Alloy, `expect`, and the
  trace length of each SAT instance. They need 26 translations instead of 60. Pardinus
  translates once per trace length, so the reuse is per length.
- A negative control that deliberately breaks the selector mapping is detected (exit 1).
- Step 5: 555 generated commands in 15 models match standard Alloy and `expect`.
  Translation plus solving, median, 100 commands: 3.3x faster on a model with heavier
  shared facts (242 → 73 ms) and 2.5x on a temporal model (377 → 151 ms). On a model whose
  translation is already cheap, the result was 0.85–1.3x: solving the shared CNF is slower,
  which cancels the saved translations.
- Step 6: the answers do not change when commands are reordered or repeated (1578
  commands). The `alloy-test` CLI and the differential tests run in CI. The verdict is a
  conditional Go: correct everywhere, faster only when translation takes a large share
  of the time.

Commands, method and findings for each step are in [docs/results.md](docs/results.md).

## Using a release jar

Each GitHub Release has `alloy-test-X.Y.Z.jar` and its SHA-256. The Alloy jar is not
included: download [Alloy 6.2.0](https://github.com/AlloyTools/org.alloytools.alloy/releases/tag/v6.2.0)
(`org.alloytools.alloy.dist.jar`) and put it in the same folder. Java 17 or later is required.

```bash
java -jar alloy-test-X.Y.Z.jar run path/to/models/
java -jar alloy-test-X.Y.Z.jar --version      # also shows the Alloy version found
```

`alloy-test` refuses to run with any Alloy version other than 6.2.0 (exit code 2), because
it reads Alloy internals that differ between versions.

## Quick start (from source)

Requirements: Java 17 or later (`java`, `javac`), `curl`, and `shasum` or `sha256sum`.

```bash
scripts/setup.sh    # download the Alloy 6.2.0 jar into .alloy/ and check its SHA-256

bin/alloy-test run fixtures/                       # shared CNF (default engine)
bin/alloy-test run fixtures/ --engine baseline     # standard Alloy, one translation per command
bin/alloy-test run fixtures/ --json report.json    # also write a machine-readable report
```

`bin/alloy-test` builds `dist/alloy-test-<VERSION>.jar` with `scripts/build-jar.sh` on first
use and whenever a source file is newer than the jar.

Each command gets one row: `PASS`, `FAIL`, `ERROR` (no answer; never counted as UNSAT) or
`NOEXPECT`, and the engine used (`incremental`, `fallback` or `baseline`). The exit code is
1 if any command is `FAIL` or `ERROR`. Commands the shared CNF cannot handle run with
standard Alloy and are marked `fallback`. Other options: `--batch-size N`, `--no-check-models`, `--verbose`.

The individual PoC steps and the tests:

```bash
scripts/test.sh     # all differential tests (also run in CI)

poc/incremental-sat/run.sh SatSmoke                            # Step 1
poc/incremental-sat/run.sh KodkodSmoke                         # Step 2
poc/incremental-sat/run.sh AlloyBatch fixtures/static/*.als     # Step 3
poc/incremental-sat/run.sh AlloyBatch fixtures/temporal/*.als   # Step 4
benchmarks/run.sh                                              # Step 5 (no other Java work running)
```

Each run prints a table per command and exits with 1 if any answer differs.
Add `--corrupt-mapping` to `KodkodSmoke` or `AlloyBatch` to run the negative control,
which must fail.

`poc/incremental-sat/run.sh` compiles the sources against the Alloy jar and runs the given
main class through `scripts/java.sh`, which reads these environment variables:

| Variable | Meaning |
| --- | --- |
| `JAVA_XMX` | Max heap (default `2g`) |
| `LOWPRIO=1` | Lowest CPU priority (`nice`, plus `taskpolicy -b` on macOS), so experiments do not disturb other work. Do not use it for benchmarks. |
| `DEBUG_GROUPS=1` | `AlloyBatch` prints how commands were grouped |
| `DEBUG_SOLVE=1` | `AlloyBatch` prints the solve time of each command on the shared CNF |
| `PRE_SKOLEMIZE=0` | Turn off per-goal skolemization (for comparison only; much slower) |

## Layout

```txt
scripts/                  setup.sh (jar download + hash check), java.sh (java wrapper)
poc/incremental-sat/src/  PoC sources (plain javac, no build tool yet)
  SatSmoke.java           Step 1
  CapturingSolver.java    Kodkod SATSolver on SAT4J with solve(assumptions)
  CapturingFactory.java   SATFactory handed to Kodkod; counts translations
  KodkodSmoke.java        Step 2
  AlloyFrame.java         Kodkod problem that Alloy builds for a command
  CountingSat4jFactory.java  Alloy's default SAT4J solver, counting translations (baseline)
  AlloyBatch.java         Steps 3-4: run .als files, batched and standard, and compare
  SkolemSlots.java        skolemizes each goal before guarding; goals share skolem relations
  Bench.java              Step 5: time one engine on one file (JSON line)
  AlloyTest.java          Step 6: the alloy-test CLI
bin/alloy-test            CLI wrapper (builds the jar when sources changed)
scripts/build-jar.sh      builds dist/alloy-test-<VERSION>.jar and its SHA-256
VERSION                   release version; the tag vX.Y.Z must match it
.github/workflows/        test.yml (tests on push and PRs), release.yml (release on tag)
scripts/test.sh           differential tests, run in CI
benchmarks/               gen.py (model generator), models/, sanity/, run.sh, report.py, order_check.py
fixtures/static/          static Alloy models with expect values
fixtures/temporal/        temporal (Alloy 6) models with expect values
fixtures/errors/          a file with a syntax error (CLI test)
docs/results.md           per-step results and findings
```

## Releasing

1. Set the version in `VERSION` and merge it into `main`.
2. Push a matching tag: `git tag v0.1.0 && git push origin v0.1.0`.
3. `release.yml` checks that the tag matches `VERSION`. It then runs `scripts/test.sh`,
   builds the jar and publishes a GitHub Release with the jar and its SHA-256.

## Limitations

- **Alloy 6.2.0 only.** Alloy has no public API that returns a command's Kodkod
  formula and bounds. `AlloyFrame` reads six non-public Alloy members by reflection.
  The jar is not modified. Other Alloy versions may need changes.
- **Instances and traces** are checked at the Kodkod level. They are not yet shown in Alloy's own
  instance format.
- Alloy turns symmetry breaking off for `expect 1` commands. Such commands form separate
  groups, which reduces the reuse.
- **Speed depends on the model.** When each command translates in a few ms, solving the
  shared CNF costs about as much as the saved translations (0.85–1.3x in the benchmarks).
  Measure both engines before relying on the speed-up.
- No per-command timeout yet. Temporal goals are not skolemized per goal yet.

## References

- Alloy 6.2.0: <https://github.com/AlloyTools/org.alloytools.alloy/tree/v6.2.0>
- SAT4J: <https://www.sat4j.org/>
- COMBA, Automated Combinatorial Test Generation for Alloy (ASE 2025):
  <https://nmaguirre.github.io/assets/pdf/ase2025b.pdf>. It uses SAT solving under
  assumptions to generate tests.

## License

MIT, see [LICENSE](LICENSE). The Alloy distribution jar is downloaded at setup time
and not redistributed. It bundles Kodkod/Pardinus (MIT) and SAT4J (LGPL 2.1, per
`LICENSES/SAT4J.txt` in the jar). See the jar's `LICENSES/` directory.
