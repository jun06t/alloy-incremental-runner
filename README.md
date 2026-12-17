# alloy-incremental-runner

An experiment in running many Alloy `run`/`check` commands with **one CNF translation**
instead of one translation per command.

Each command's condition is guarded by a selector variable. The guarded problem is
translated to CNF once, and each command is answered by solving that CNF with SAT4J
under assumptions that switch on its selector. The goal is to reuse the
Kodkod/Pardinus translation, not to make the SAT solver itself faster.
Answers must match standard Alloy exactly.

**Status: proof of concept.** Nothing here is a usable test runner yet.

| Step | What | Status |
| --- | --- | --- |
| 0 | Environment: Alloy 6.2.0 jar, pinned hash | done |
| 1 | SAT4J: SAT → UNSAT → SAT on one solver under assumptions | pass |
| 2 | Kodkod: translate once, answer several tests via selectors | pass |
| 3 | Alloy static models end to end | pass |
| 4 | Alloy 6 temporal models (Pardinus) | not started |
| 5 | Benchmarks on public models | not started |
| 6 | Go/No-Go, CLI | not started |

Results, commands and findings for each step are in [docs/results.md](docs/results.md).

## Requirements

- Java 17 or later (`java` and `javac` on `PATH`)
- `curl`, `shasum` or `sha256sum`

## Setup

```bash
scripts/setup.sh   # downloads the Alloy 6.2.0 jar into .alloy/ and checks its SHA-256
```

## Run the PoC

```bash
poc/incremental-sat/run.sh SatSmoke       # Step 1
poc/incremental-sat/run.sh KodkodSmoke    # Step 2
poc/incremental-sat/run.sh KodkodSmoke --corrupt-mapping   # negative control: must FAIL
poc/incremental-sat/run.sh StaticBatch fixtures/static/*.als                    # Step 3
poc/incremental-sat/run.sh StaticBatch --corrupt-mapping fixtures/static/*.als  # must FAIL
```

`run.sh` compiles everything under `poc/incremental-sat/src` against the Alloy jar and
runs the given main class through `scripts/java.sh`.

`scripts/java.sh` options (environment variables):

- `JAVA_XMX`: max heap, default `2g`
- `LOWPRIO=1`: run at the lowest CPU priority (`nice`, plus `taskpolicy -b` on macOS)
  so experiments do not disturb other work. Do not use it for benchmarks.

## Layout

```txt
scripts/                 setup and java wrapper
poc/incremental-sat/src  PoC sources (plain javac, no build tool yet)
fixtures/static/         static Alloy models with expect values
docs/results.md          per-step results and findings
```

## Not supported yet

- Temporal (`var`, LTL) models: they fall back to standard Alloy.
- Turning SAT instances back into Alloy's own instance output.
- Alloy versions other than 6.2.0: Step 3 reads non-public Alloy members by reflection
  (see docs/results.md).
- A CLI and machine-readable reports.

## License

MIT, see [LICENSE](LICENSE). The Alloy distribution jar is downloaded at setup time
and not redistributed. It bundles Kodkod/Pardinus (MIT) and SAT4J (LGPL 2.1, per
`LICENSES/SAT4J.txt` in the jar); see the jar's `LICENSES/` directory.
