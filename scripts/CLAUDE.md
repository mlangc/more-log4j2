# scripts/

Bash 5+ scripts for development tooling. Each supports `--help`.

- `find-flaky-tests.sh` — reruns Maven tests in a loop and prints a flakiness report. Run it
  from the repository root, or pass `--root DIR`. Per-test results go to
  `flaky-results-<timestamp>.tsv` in the current directory (gitignored); the Surefire XML
  reports of failing iterations are copied to `target/find-flaky-tests/failures/<run>/`.
  `--rerun-failures FILE` reruns only the classes that failed in an earlier results file;
  `--fail-fast` stops at the first failing iteration. `--merge FILE... --output FILE` merges
  results files (e.g. from parallel CI jobs), renumbering iterations; summaries of merged
  files (marked by `# merged-from=` headers) omit streaks. `--fail-on-failures` makes
  `--report` and `--merge` exit 1 if any test failed. The manually triggered
  `.github/workflows/find-flaky-tests.yml` runs the script on parallel CI jobs and merges
  their results.
- `extract-surefire-failure.sh` — extracts failure messages and captured output from a
  Surefire XML report (`TEST-*.xml`), e.g. one of the copies above. Works from any
  directory.
- `run-jmh.sh` — builds the project and runs one JMH benchmark class (`--benchmark`, simple
  or fully qualified name; a simple name matching several classes is an error) once per
  thread count in `--threads` (e.g. `1,2,4`, default `1`), failing fast. Arguments after `--`
  go to JMH unchanged (`-t`, `-rf` and `-rff` are reserved). Per thread count it writes
  `<SimpleName>-<uname -m>-<N>-threads-<epochMillis>.json` plus a `.env.txt` sidecar (CPU,
  clock source, JVM, git commit, full command) into `--output-folder` (default: current
  directory); the timestamp is shared by one invocation. Runs on the machine it is started
  on, e.g. a throwaway cloud VM; the classpath comes from `dependency:build-classpath`, not
  from `JmhMain`. Hidden directories (e.g. `.claude/worktrees`) are not searched for the
  class. `--root DIR` selects the repository. The build runs every time, so tracked sources'
  license headers may be rewritten (see above). Uses `JAVA_HOME` if set. The bats suite
  stubs `mvnw` and `java`, and must unset `BATS_TEST_FILENAME` when running the script as a
  subprocess (it would skip `main`).

## Constraints

- Shebang `#!/usr/bin/env bash` — requires bash 5 on `PATH` (e.g. `brew install bash`); the
  scripts enforce this with a version check. macOS's `/bin/bash` is 3.2.
- Scripts run under `set -euo pipefail`. Use `(( ++x ))` not `(( x++ ))` when `x` starts at
  0 — post-increment evaluates to the old value (0/falsy), which kills the script under
  `set -e`.
- Must work with macOS/BSD userland: `grep -P` (PCRE) is not available on BSD grep — use
  `awk` instead.
- XML parsing uses `xmllint` (macOS built-in).

## Tests

Each script has a [bats](https://github.com/bats-core/bats-core) suite in `scripts/tests/`
(bats 1.5.0+, e.g. `brew install bats-core`), with Surefire XML fixtures under
`scripts/tests/fixtures/`. Add or update tests when changing a script.

```bash
bats scripts/tests/                          # all suites
bats scripts/tests/find-flaky-tests.bats     # one suite
```

All scripts skip `main` when `BATS_TEST_FILENAME` is set, allowing bats to source them and
test individual functions. Keep that guard at the bottom of any new script.
