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
   It does not run standard Alloy again. The differential tests (`EngineComparisonTest`,
   `scripts/test.sh`) also run standard Alloy and compare every answer with it.

Temporal models are translated once per trace length, as Pardinus does, and every
command that is still open is solved on each length's CNF.

Some commands run with standard Alloy instead, and are reported as `fallback`:

- commands that are not supported, for example greedy commands with a parent;
- commands whose shared CNF fails to build or solve, out-of-memory errors included;
- a command whose answer on the shared CNF cannot be checked against the model (the others keep
  the shared CNF).

Sharing a CNF saves translations, but a solve on the shared CNF can be much slower than in
standard Alloy, because each goal is reached through its selector. Three rules send commands
to standard Alloy when sharing would not save time. They are reported as `standard`:

1. A group of one command: there is no translation to share.
2. The first command of each group is answered by standard Alloy, and its time is
   measured. If it took less than `--min-shared-ms` (default 100 ms), the whole group runs
   with standard Alloy: translations are cheap, so sharing saves almost nothing.
3. A command whose solves on the shared CNF take longer in total than that first command
   took is answered again by standard Alloy (turn this off with `--no-solve-limit`).
   It loses at most about the time standard Alloy needs for one command.

The rules choose only which engine answers a command; they never change an answer. With
`--min-shared-ms 0 --no-solve-limit`, every group of two or more commands shares one CNF.

A command whose goal declares a variable over a set, such as `check { all rs: set Room | ... }`,
also runs with standard Alloy (`standard`). Standard Alloy skolemizes the negated assertion
(`some rs: set Room`) at the top level; on the shared CNF the goal is under its selector, and
temporal goals are not skolemized, so Kodkod cannot translate it. The other commands of the
group still share the CNF.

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

Requirements: a JDK 17 or later, `curl`, and `shasum` or `sha256sum`. The build uses
Gradle through the wrapper (`./gradlew`), which downloads Gradle on first use.

```bash
scripts/setup.sh    # download the Alloy 6.2.0 jar into .alloy/ and check its SHA-256

bin/alloy-test run fixtures/                       # shared CNF (default engine)
bin/alloy-test run fixtures/ --min-shared-ms 0     # share even the small fixtures (see below)
bin/alloy-test run fixtures/ --engine baseline     # standard Alloy, one translation per command
bin/alloy-test run fixtures/ --json report.json    # also write a machine-readable report
```

`bin/alloy-test` builds `dist/alloy-test-<VERSION>.jar` with Gradle (`scripts/build-jar.sh`)
on first use and whenever a source file is newer than the jar.

### Output

`alloy-test run` prints one line per file and the details of every command that needs
attention, like a unit-test runner:

```txt
fixtures/static/graph.als .............. ok (14)
fixtures/runner/library.als F.xX.F FAIL (6)

FAIL  fixtures/runner/library.als:25  Check EveryBookHasLoan for 3 expect 0
      expected UNSAT, got SAT
      counterexample: out/fixtures/runner/library/EveryBookHasLoan-solution-0.md
XFAIL fixtures/runner/library.als:27  Run LoanExists for 3 expect 0
      expected UNSAT, got SAT  [known failure: expect is wrong on purpose (XFAIL)]
      instance: out/fixtures/runner/library/LoanExists-solution-0.md
XPASS fixtures/runner/library.als:28  Run NoLoanAtAll for 3 expect 1
      matched expect (SAT) but is in --known-failures (...); remove it from the list
...

20 commands in 2 files: 16 passed, 2 failed, 1 xfail, 1 xpass, 0 errors
(0.25s, engine incremental, 20 translations, 0 shared CNFs, 20 standard, 0 fallback, 0.02s writing solutions)
```

| Mark | Result | Meaning |
| --- | --- | --- |
| `.` | `PASS` | the answer matches `expect` |
| `F` | `FAIL` | the answer differs from `expect` |
| `x` | `XFAIL` | differs from `expect`, and is listed in `--known-failures` |
| `X` | `XPASS` | matches `expect`, but is listed in `--known-failures` (the list is out of date) |
| `E` | `ERROR` | no answer (parse error, solver error, ...); never counted as UNSAT |
| `?` | `NOEXPECT` | the command has no `expect` |

The exit code is 1 if any command is `FAIL`, `XPASS` or `ERROR`, 2 for usage errors, and 0
otherwise. `--verbose` prints a table of every command, with the engine used (`incremental`,
`standard`, `fallback` or `baseline`). `--json FILE` writes all results. Colors are used only on a
terminal and not when `NO_COLOR` is set or `--no-color` is given. Control characters in file
names, messages and known-failure reasons are printed as `\uXXXX`.

`--timeout SECONDS` ends the whole run with exit code 1 when it takes longer. Without it there
is no time limit. The process is ended at once, so no summary and no `--json` file is written.

### Known failures

`--known-failures FILE` (repeatable) lists commands that are expected not to match their
`expect` value, one per line: `<file> <command label> [reason]`. `#` starts a comment.
File paths are relative to the current directory. A listed command that fails is `XFAIL`
and does not fail the run. A listed command that passes is `XPASS`, and a listed label
that is not a command in the file is an `ERROR`, so the list does not go out of date
unnoticed. `ERROR` is never turned into `XFAIL`.

### Options of `alloy exec`

`alloy-test run` accepts the options of `alloy exec` (Alloy 6.2.0) with the same names:

| Option | Meaning |
| --- | --- |
| `-o`, `--output DIR` | write `receipt.json` and solution files (see below) |
| `-t`, `--type T` | solution file type: `none`, `text`, `table` (default), `json`, `xml` |
| `-c`, `--command C` | only the command with this index, or labels matching this glob |
| `-r`, `--repeat N` | solutions per command in solution files (`0` = all; default 1) |
| `-s`, `--solver S` | SAT solver (default `sat4j`). The shared CNF needs SAT4J, so other solvers run every command with standard Alloy |
| `-y`, `--ymmetry N` | symmetry breaking (default 20) |
| `-d`, `--depth N` | skolem depth (default 0) |
| `-u`, `--unrolls N` | recursion unrolls (default -1) |
| `-n`, `--nooverflow` | exclude models with arithmetic overflow |
| `-q`, `--quiet` | no per-file lines |
| `-f`, `--force` | accepted; files of an earlier run are always replaced |

Differences from `alloy exec` 6.2.0:

- `-e` (evaluator) is interactive and is not supported.
- In `alloy exec` 6.2.0, `-y` has no effect and `-d` sets both the skolem depth and the
  symmetry. `alloy-test` applies `-y` to symmetry and `-d` to skolem depth only.

Runner options: `--engine incremental|baseline`, `--batch-size N`, `--min-shared-ms MS`,
`--no-solve-limit`, `--known-failures FILE`, `--solutions failed|all|none`, `--json FILE`,
`--timeout SECONDS`, `--verbose`, `--no-color`, `--no-check-models`.

### Output directory

With `--output DIR`, `receipt.json` and `<command label>-solution-<n>.<txt|md|json|xml>`
are written in the format of `alloy exec --output`. When the only PATH is one `.als` file,
they go into `DIR` itself, as with `alloy exec`. Otherwise each file gets
`DIR/<path of the .als without .als>/`. Before writing, `receipt.json` and
`*-solution-*` files of an earlier run are deleted from that directory; other files are kept.
The directory of a file is always below `DIR`. A file gets an ERROR, and nothing is deleted
or written for it, when its name without `.als` is empty, `.` or `..`, when another file
already has the same directory (files outside the current directory are named by their file
name only), or when a directory on the way is a symbolic link. The `/` of a qualified label
(`L/p`) is written as `.` in the file name (`L.p-solution-0.md`).
A command answered by standard Alloy (engine `standard` or `fallback`) has its solution files
written from that answer. The shared CNF does not produce Alloy instances, so a command answered
there is solved again with standard Alloy, which costs one translation per written command.
`--solutions` chooses which commands get solution files:

| `--solutions` | Solution files for |
| --- | --- |
| `failed` (default) | SAT commands that are `FAIL`, `XFAIL` or `XPASS` (for a `check`, the counterexample) |
| `all` | every SAT command, as `alloy exec` writes them |
| `none` | no command (only `receipt.json`) |

`receipt.json` has the fields of `alloy exec` (options, sigs, and each command with its
`solution` list). Each command also has an `alloyTest` object: `satisfiable`
(`true`/`false`/`null`), `result` (`PASS`, `FAIL`, ...), `engine` and `solutionFiles`.
Because solution files are written only for some commands, read SAT/UNSAT from
`alloyTest.satisfiable`, not from whether a solution file exists.

With `--solutions all`, the solution files and `receipt.json` equal those of `alloy exec`
for the same file and options, apart from run times and the `alloyTest` objects.
`scripts/test.sh` checks this with `scripts/compare_exec_output.py` for every `-t` type.

The individual PoC steps and the tests:

```bash
scripts/test.sh     # all tests (also run in CI): ./gradlew test, then the checks below
./gradlew test      # JUnit only: both engines on every fixture, and the CLI
./gradlew jar       # dist/alloy-test-<VERSION>.jar
./gradlew -Plint lint   # javac -Werror with Error Prone (JDK 21+) and PMD (also run in CI)

scripts/run-class.sh SatSmoke                            # Step 1
scripts/run-class.sh KodkodSmoke                         # Step 2
scripts/run-class.sh CompareEngines fixtures/static/*.als     # Step 3
scripts/run-class.sh CompareEngines fixtures/temporal/*.als   # Step 4
benchmarks/run.sh                                        # Step 5 (no other Java process running)
```

Each run prints a table per command and exits with 1 if any answer differs.
Add `--corrupt-mapping` to `KodkodSmoke` or `CompareEngines` to run the negative control,
which must fail.

`scripts/run-class.sh` compiles with Gradle and runs the given main class (package
`io.github.jun06t.alloytest`) through `scripts/java.sh`, which reads these environment variables:

| Variable | Meaning |
| --- | --- |
| `JAVA_XMX` | Max heap (default `2g`) |
| `LOWPRIO=1` | Lowest CPU priority (`nice`, plus `taskpolicy -b` on macOS), so experiments do not disturb other work. Do not use it for benchmarks. |
| `DEBUG_GROUPS=1` | `CompareEngines` prints how commands were grouped |
| `DEBUG_SOLVE=1` | `CompareEngines` prints the solve time of each command on the shared CNF |
| `PRE_SKOLEMIZE=0` | Turn off per-goal skolemization (for comparison only; much slower) |

## Layout

```txt
src/main/java/io/github/jun06t/alloytest/   the CLI and its engine (in the release jar)
  CapturingSolver.java    Kodkod SATSolver on SAT4J with solve(assumptions)
  CapturingFactory.java   SATFactory handed to Kodkod; counts translations
  AlloyFrame.java         Kodkod problem that Alloy builds for a command
  CountingSat4jFactory.java  Alloy's default SAT4J solver, counting translations (baseline)
  AlloyBatch.java         Steps 3-4: both engines (shared CNF and standard Alloy) and compare()
  SkolemSlots.java        skolemizes each goal before guarding; goals share skolem relations
  AlloyTest.java          Step 6: the alloy-test CLI (runs the files)
  CliOptions.java         alloy-test options, parsed into a record
  TestReport.java         alloy-test output: progress lines, details, summary, JSON
  KnownFailures.java      --known-failures lists
  SolutionFiles.java      solution files and receipt.json in the format of alloy exec
experiments/java/io/github/jun06t/alloytest/  PoC experiments (not in the jar)
  SatSmoke.java           Step 1
  KodkodSmoke.java        Step 2
  CompareEngines.java     Steps 3-4: table comparing both engines per command (benchmarks, order_check)
  Bench.java              Step 5: time one engine on one file (JSON line)
src/test/java/io/github/jun06t/alloytest/   JUnit tests
  EngineComparisonTest.java  both engines on every fixture and benchmark model, fallback, negative control
  AlloyTestCliTest.java   the CLI: exit codes, output, --json, --known-failures, --output
build.gradle.kts          Gradle build: jar, test, lint (Error Prone, PMD); gradlew is the wrapper
scripts/                  setup.sh (Alloy jar download + hash check), java.sh (java wrapper),
                          run-class.sh (run one main class)
bin/alloy-test            CLI wrapper (builds the jar when sources changed)
scripts/build-jar.sh      builds dist/alloy-test-<VERSION>.jar and its SHA-256
VERSION                   release version; the tag vX.Y.Z must match it
.github/workflows/        test.yml (tests on push and PRs), release.yml (release on tag)
scripts/test.sh           all tests (JUnit, smoke tests, alloy exec output, release jar), run in CI
config/pmd-ruleset.xml    PMD rules; each excluded rule says why
benchmarks/               gen.py (model generator), models/, sanity/, run.sh, report.py, order_check.py
fixtures/static/          static Alloy models with expect values
fixtures/temporal/        temporal (Alloy 6) models with expect values
fixtures/errors/          a file with a syntax error (CLI test)
fixtures/runner/          a model with wrong expect values and a known-failures list (CLI test)
docs/results.md           per-step results and findings
```

## Releasing

1. Set the version in `VERSION` and merge it into `main`.
2. Push a matching tag: `git tag v0.1.0 && git push origin v0.1.0`.
3. `release.yml` checks that the tag matches `VERSION`. It then runs `scripts/test.sh`,
   builds the jar and publishes a GitHub Release with the jar and its SHA-256.
   The tests and the build run in a job that can only read the repository; a second job,
   which runs no code of the repository or of its dependencies, publishes the jar.
   The build stops if the tag no longer points to the commit of the push that started it.
4. The release job also records where the jar was built (a build provenance attestation).
   Check a downloaded jar with
   `gh attestation verify alloy-test-X.Y.Z.jar --repo jun06t/alloy-incremental-runner`.

The actions used by the workflows are locked to commits in `.github/workflows/actions.lock`.
After changing a `uses:` line, run `gh actions-lock` (the
[gh-actions-lock](https://github.com/github/gh-actions-lock) extension) and commit the lockfile.

Gradle checks the SHA-256 of every plugin and library it downloads against
`gradle/verification-metadata.xml`, and CI checks `gradle-wrapper.jar` against the checksums
published by Gradle. After changing a plugin or dependency version, write the file again from
an empty Gradle cache (with a filled cache, files that are already there are left out) and
review the diff:

```bash
GRADLE_USER_HOME="$(mktemp -d)" ./gradlew --write-verification-metadata sha256 \
  -Plint lint test jar experimentsClasses
```

`scripts/setup.sh` gives the Alloy jar its final name only after its SHA-256 matches. A jar
that is already in `.alloy/` and does not match is moved to `*.rejected`.

## Models you did not write

`alloy-test` runs with your permissions and is not a sandbox. With models from someone else:

- `open` reads `.als` and `.md` files outside the PATH you gave: Alloy looks them up from the
  directory that the `module` declaration of the file points to, which can be a parent directory.
  A symbolic link to a file is followed. `receipt.json` contains the source of each `.als` file.
- A model can ask for large scopes, and `--repeat 0` writes every solution. Use `--timeout`,
  and `JAVA_XMX` (default `2g`) with `bin/alloy-test`, to limit time and memory.
- Run them in a container or a CI job that has nothing else to read.

## Limitations

- **Alloy 6.2.0 only.** Alloy has no public API that returns a command's Kodkod
  formula and bounds. `AlloyFrame` reads six non-public Alloy members by reflection.
  The jar is not modified. Other Alloy versions may need changes.
- **Instances and traces** are checked at the Kodkod level. Solution files of commands answered
  on the shared CNF are written by solving the command again with standard Alloy (see "Output directory").
- Alloy turns symmetry breaking off for `expect 1` commands. Such commands form separate
  groups, which reduces the reuse.
- **Speed depends on the model.** Sharing helps when translation takes a large share of
  the time. When standard Alloy answers a command in a few ms, rule 2 runs the group with
  standard Alloy, so the result is about as fast as standard Alloy. Rule 3 uses wall-clock
  time, so on a busy machine a command may be answered by the other engine; the answer is
  the same. Measure both engines before relying on the speed-up.
- Groups are formed by identical bounds and options, so commands with different `steps`
  or scopes do not share a CNF. Temporal goals are not skolemized per goal yet.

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
