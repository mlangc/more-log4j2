#!/usr/bin/env bats
bats_require_minimum_version 1.5.0

# Source the script - BATS_TEST_FILENAME is set, so main() is skipped
source "$BATS_TEST_DIRNAME/../run-jmh.sh"

# The script skips main when BATS_TEST_FILENAME is set, so subprocess runs must unset it
run_script() {
    run env -u BATS_TEST_FILENAME "$BATS_TEST_DIRNAME/../run-jmh.sh" "$@"
}

setup() {
    TEST_TMPDIR="$(mktemp -d)"
    ROOT="$TEST_TMPDIR/repo"
    mkdir -p "$ROOT/core/src/test/java/com/example/a" \
             "$ROOT/core/src/test/java/com/example/b" \
             "$ROOT/other/src/test/java/com/example/a" \
             "$ROOT/core/target/src/test/java/com/example/a"
    touch "$ROOT/core/src/test/java/com/example/a/FooBenchmark.java" \
          "$ROOT/core/src/test/java/com/example/b/FooBenchmark.java" \
          "$ROOT/core/src/test/java/com/example/a/BarBenchmark.java" \
          "$ROOT/other/src/test/java/com/example/a/OtherBenchmark.java" \
          "$ROOT/core/target/src/test/java/com/example/a/BarBenchmark.java"
}

teardown() {
    rm -rf "$TEST_TMPDIR"
}

# Creates stubs for ./mvnw and java so that main() can run end to end.
# The java stub records its arguments and writes a fake result file.
create_stubs() {
    cat > "$ROOT/mvnw" <<'EOF'
#!/usr/bin/env bash
printf '%s\n' "$*" >> "$STUB_LOG_DIR/mvnw.args"
[[ -z "${STUB_MVNW_FAIL:-}" ]] || exit 5
# Like Maven: a relative mdep.outputFile is resolved per module (here: the -pl module)
module=""
out=""
while (( $# > 0 )); do
    case "$1" in
        -pl) module="$2"; shift ;;
        -Dmdep.outputFile=*) out="${1#*=}" ;;
    esac
    shift
done
mkdir -p "$module/target"
printf '%s' "${STUB_CLASSPATH-/dep/a.jar:/dep/b.jar}" > "$module/$out"
EOF
    mkdir -p "$TEST_TMPDIR/jdk/bin"
    cat > "$TEST_TMPDIR/jdk/bin/java" <<'EOF'
#!/usr/bin/env bash
if [[ "$1" == -version ]]; then echo 'stub java 99' >&2; exit 0; fi
printf '%s\n' "$*" >> "$STUB_LOG_DIR/java.args"
[[ -z "${STUB_JAVA_FAIL_ON:-}" || "$*" != *"$STUB_JAVA_FAIL_ON"* ]] || exit 3
[[ -z "${STUB_JAVA_NO_RESULT:-}" ]] || exit 0
while (( $# > 0 )); do
    if [[ "$1" == -rff ]]; then echo '[]' > "$2"; fi
    shift
done
EOF
    chmod +x "$ROOT/mvnw" "$TEST_TMPDIR/jdk/bin/java"
    export STUB_LOG_DIR="$TEST_TMPDIR"
    export JAVA_HOME="$TEST_TMPDIR/jdk"
}

# ---- parse_threads ----

@test "parse_threads: accepts a single value" {
    parse_threads 4
    [ "${THREAD_LIST[*]}" = "4" ]
}

@test "parse_threads: accepts a list" {
    parse_threads 1,2,16
    [ "${THREAD_LIST[*]}" = "1 2 16" ]
}

@test "parse_threads: rejects malformed lists" {
    for spec in "" "0" "01" "-1" "a" "1,,2" "1," ",1" "1 2" "1.5"; do
        run parse_threads "$spec"
        [ "$status" -ne 0 ]
        [[ "$output" == *"invalid --threads"* ]]
    done
}

@test "parse_threads: rejects duplicates" {
    run parse_threads 1,2,1
    [ "$status" -ne 0 ]
    [[ "$output" == *"duplicate"* ]]
}

# ---- validate_jmh_args ----

@test "validate_jmh_args: accepts empty and ordinary arguments" {
    JMH_ARGS=()
    validate_jmh_args
    JMH_ARGS=(-f 3 -p maxEvents=10 -prof gc)
    validate_jmh_args
}

@test "validate_jmh_args: rejects options owned by the script" {
    for opt in -t -rf -rff; do
        JMH_ARGS=(-f 1 "$opt" 2)
        run validate_jmh_args
        [ "$status" -ne 0 ]
        [[ "$output" == *"$opt"* ]]
    done
}

# ---- resolve_benchmark ----

@test "resolve_benchmark: unique simple name" {
    resolve_benchmark BarBenchmark
    [ "$BENCHMARK_FQN" = "com.example.a.BarBenchmark" ]
    [ "$BENCHMARK_SIMPLE_NAME" = "BarBenchmark" ]
    [ "$BENCHMARK_MODULE" = "core" ]
}

@test "resolve_benchmark: ignores copies below target/" {
    run find_benchmark_sources BarBenchmark
    [ "${#lines[@]}" -eq 1 ]
    [[ "$output" != *"/target/"* ]]
}

@test "resolve_benchmark: ignores copies in hidden directories such as .claude/worktrees" {
    wt="$ROOT/.claude/worktrees/x/core/src/test/java/com/example/a"
    mkdir -p "$wt"
    touch "$wt/BarBenchmark.java"
    resolve_benchmark BarBenchmark
    [ "$BENCHMARK_FILE" = "$ROOT/core/src/test/java/com/example/a/BarBenchmark.java" ]
    resolve_benchmark com.example.a.BarBenchmark
}

@test "resolve_benchmark: works when the repository itself lives below a hidden directory" {
    ROOT="$TEST_TMPDIR/.hidden/repo"
    mkdir -p "$ROOT/core/src/test/java/p"
    touch "$ROOT/core/src/test/java/p/ZedBenchmark.java"
    resolve_benchmark ZedBenchmark
    [ "$BENCHMARK_FQN" = "p.ZedBenchmark" ]
}

@test "resolve_benchmark: class in the root project has an empty module" {
    mkdir -p "$ROOT/src/test/java/p"
    touch "$ROOT/src/test/java/p/RootBenchmark.java"
    resolve_benchmark RootBenchmark
    [ "$BENCHMARK_MODULE" = "" ]
}

@test "resolve_benchmark: finds classes in other modules" {
    resolve_benchmark OtherBenchmark
    [ "$BENCHMARK_MODULE" = "other" ]
}

@test "resolve_benchmark: fully qualified name disambiguates" {
    resolve_benchmark com.example.b.FooBenchmark
    [ "$BENCHMARK_FQN" = "com.example.b.FooBenchmark" ]
    [ "$BENCHMARK_FILE" = "$ROOT/core/src/test/java/com/example/b/FooBenchmark.java" ]
}

@test "resolve_benchmark: ambiguous simple name lists the candidates and fails" {
    run resolve_benchmark FooBenchmark
    [ "$status" -ne 0 ]
    [[ "$output" == *"2 classes match"* ]]
    [[ "$output" == *"com.example.a.FooBenchmark"* ]]
    [[ "$output" == *"com.example.b.FooBenchmark"* ]]
    [[ "$output" == *"core/src/test/java/com/example/a/FooBenchmark.java"* ]]
}

@test "resolve_benchmark: unknown class fails" {
    run resolve_benchmark NoSuchBenchmark
    [ "$status" -ne 0 ]
    [[ "$output" == *"no class 'NoSuchBenchmark'"* ]]
}

@test "resolve_benchmark: a fully qualified name with the wrong package fails" {
    run resolve_benchmark com.example.c.FooBenchmark
    [ "$status" -ne 0 ]
}

@test "resolve_benchmark: rejects names that are not Java identifiers" {
    for name in "Foo*" "../Foo" "Foo Bar" "" "1Foo"; do
        run resolve_benchmark "$name"
        [ "$status" -ne 0 ]
        [[ "$output" == *"invalid benchmark name"* ]]
    done
}

# ---- naming helpers ----

@test "result_base_name: follows the documented pattern" {
    run result_base_name FooBenchmark aarch64 4 1700000000123
    [ "$output" = "FooBenchmark-aarch64-4-threads-1700000000123" ]
}

@test "epoch_millis: 13 digits and close to the clock" {
    run epoch_millis
    [[ "$output" =~ ^[0-9]{13}$ ]]
    now_s="$(date +%s)"
    [ $(( output / 1000 - now_s )) -le 2 ]
    [ $(( now_s - output / 1000 )) -le 2 ]
}

@test "epoch_millis_from_realtime: handles dot and comma as decimal separator" {
    run epoch_millis_from_realtime "1700000000.123456"
    [ "$output" = "1700000000123" ]
    run epoch_millis_from_realtime "1700000000,123456"
    [ "$output" = "1700000000123" ]
}

# ---- describe_environment ----

@test "describe_environment: reports benchmark, threads, arch, java and command" {
    BENCHMARK_FQN=com.example.a.FooBenchmark
    JAVA_HOME="$TEST_TMPDIR/jdk"
    create_stubs
    GIT_COMMIT=abc123
    GIT_STATE=dirty
    run describe_environment 4 /dep/a.jar:/dep/b.jar java -cp /dep/a.jar:/dep/b.jar -t 4 -rf json
    [ "$status" -eq 0 ]
    [[ "$output" == *"benchmark:    com.example.a.FooBenchmark"* ]]
    [[ "$output" == *"threads:      4"* ]]
    [[ "$output" == *"arch:         $(uname -m)"* ]]
    [[ "$output" == *"git commit:   abc123 (dirty)"* ]]
    cmdline="$(grep '^command:' <<< "$output")"
    [[ "$cmdline" == *"java -cp "*"classpath"*"-t 4 -rf json"* ]]
    [[ "$cmdline" != */dep/a.jar* ]]
    [[ "$output" == *"stub java 99"* ]]
    [[ "$output" == *$'classpath:\n  /dep/a.jar\n  /dep/b.jar'* ]]
}

# ---- command line handling ----

@test "--help prints usage and succeeds" {
    run_script --help
    [ "$status" -eq 0 ]
    [[ "$output" == *"Usage: run-jmh.sh"* ]]
}

@test "missing --benchmark fails" {
    run_script --root "$ROOT"
    [ "$status" -ne 0 ]
    [[ "$output" == *"--benchmark is required"* ]]
}

@test "unknown option fails" {
    run_script --benchmark Foo --bogus
    [ "$status" -ne 0 ]
    [[ "$output" == *"unknown option: --bogus"* ]]
}

@test "option without value fails" {
    run_script --benchmark
    [ "$status" -ne 0 ]
    [[ "$output" == *"--benchmark requires a value"* ]]
}

# ---- end to end with stubbed mvnw and java ----

@test "main: runs once per thread count, shares the timestamp, passes JMH args through" {
    create_stubs
    out="$TEST_TMPDIR/out/nested"
    run_script --root "$ROOT" --benchmark=BarBenchmark --threads 1,2 --output-folder "$out" -- -f 7 -p x=1
    [ "$status" -eq 0 ]

    arch="$(uname -m)"
    run ls "$out"
    [ "${#lines[@]}" -eq 4 ]
    ts="$(ls "$out/BarBenchmark-$arch-1-threads-"*.json | sed -E 's/.*-threads-([0-9]+)\.json/\1/')"
    [[ "$ts" =~ ^[0-9]{13}$ ]]
    [ -f "$out/BarBenchmark-$arch-2-threads-$ts.json" ]
    [ -f "$out/BarBenchmark-$arch-1-threads-$ts.env.txt" ]
    [ -f "$out/BarBenchmark-$arch-2-threads-$ts.env.txt" ]
    grep -q 'benchmark:    com.example.a.BarBenchmark' "$out/BarBenchmark-$arch-1-threads-$ts.env.txt"
    grep -q '^  /dep/b.jar$' "$out/BarBenchmark-$arch-1-threads-$ts.env.txt"

    # Maven: only the benchmark's module and its upstream modules, test classpath,
    # one module-relative classpath file (not dependent on the build order)
    grep -q -- '-pl core -am' "$TEST_TMPDIR/mvnw.args"
    grep -q -- '-Dmdep.includeScope=test' "$TEST_TMPDIR/mvnw.args"
    grep -q -- '-Dmdep.outputFile=target/jmh-classpath.txt' "$TEST_TMPDIR/mvnw.args"

    # JMH: pattern, thread count, json output, pass-through, and classpath order
    [ "$(wc -l < "$TEST_TMPDIR/java.args")" -eq 2 ]
    first="$(sed -n 1p "$TEST_TMPDIR/java.args")"
    second="$(sed -n 2p "$TEST_TMPDIR/java.args")"
    [[ "$first" == *"-cp $ROOT/core/target/test-classes:$ROOT/core/target/classes:/dep/a.jar:/dep/b.jar "* ]]
    [[ "$first" == *'org.openjdk.jmh.Main ^com\.example\.a\.BarBenchmark\. '* ]]
    [[ "$first" == *" -t 1 -rf json -rff $out/BarBenchmark-$arch-1-threads-$ts.json -foe true -f 7 -p x=1" ]]
    [[ "$second" == *" -t 2 "* ]]
}

@test "main: defaults to one thread and the working directory" {
    create_stubs
    mkdir "$TEST_TMPDIR/cwd"
    cd "$TEST_TMPDIR/cwd"
    run_script --root "$ROOT" --benchmark com.example.a.BarBenchmark
    [ "$status" -eq 0 ]
    run ls
    [ "${#lines[@]}" -eq 2 ]
    [[ "${lines[0]}" == BarBenchmark-*-1-threads-*.env.txt ]]
}

@test "main: stops at the first failing run" {
    create_stubs
    export STUB_JAVA_FAIL_ON=" -t 2 "
    run_script --root "$ROOT" --benchmark BarBenchmark --threads 1,2,4 --output-folder "$TEST_TMPDIR/out"
    [ "$status" -ne 0 ]
    [[ "$output" == *"JMH failed with exit code 3 for 2 thread(s)"* ]]
    [ "$(wc -l < "$TEST_TMPDIR/java.args")" -eq 2 ]
    [ -z "$(compgen -G "$TEST_TMPDIR/out/*-4-threads-*" || true)" ]
}

@test "main: a run without a result file is an error" {
    create_stubs
    export STUB_JAVA_NO_RESULT=1
    run_script --root "$ROOT" --benchmark BarBenchmark --threads 1,2 --output-folder "$TEST_TMPDIR/out"
    [ "$status" -ne 0 ]
    [[ "$output" == *"no results for 1 thread(s)"* ]]
    [ "$(wc -l < "$TEST_TMPDIR/java.args")" -eq 1 ]
}

@test "main: a failing build stops before JMH is started" {
    create_stubs
    export STUB_MVNW_FAIL=1
    run_script --root "$ROOT" --benchmark BarBenchmark --output-folder "$TEST_TMPDIR/out"
    [ "$status" -ne 0 ]
    [ ! -e "$TEST_TMPDIR/java.args" ]
}

@test "main: an empty classpath is an error" {
    create_stubs
    export STUB_CLASSPATH=""
    run_script --root "$ROOT" --benchmark BarBenchmark --output-folder "$TEST_TMPDIR/out"
    [ "$status" -ne 0 ]
    [[ "$output" == *"could not determine the classpath of module 'core'"* ]]
    [ ! -e "$TEST_TMPDIR/java.args" ]
}

@test "main: a stale classpath file from an earlier run is not reused" {
    create_stubs
    mkdir -p "$ROOT/core/target"
    echo /stale.jar > "$ROOT/core/target/jmh-classpath.txt"
    export STUB_CLASSPATH=""
    run_script --root "$ROOT" --benchmark BarBenchmark --output-folder "$TEST_TMPDIR/out"
    [ "$status" -ne 0 ]
    [ ! -e "$TEST_TMPDIR/java.args" ]
}

@test "main: uses the module of the benchmark, e.g. other/" {
    create_stubs
    run_script --root "$ROOT" --benchmark OtherBenchmark --output-folder "$TEST_TMPDIR/out"
    [ "$status" -eq 0 ]
    grep -q -- '-pl other -am' "$TEST_TMPDIR/mvnw.args"
    grep -q -- "-cp $ROOT/other/target/test-classes:$ROOT/other/target/classes:/dep/a.jar" "$TEST_TMPDIR/java.args"
}

@test "main: no output folder is created for an unknown benchmark" {
    create_stubs
    run_script --root "$ROOT" --benchmark NoSuchBenchmark --output-folder "$TEST_TMPDIR/should-not-exist"
    [ "$status" -ne 0 ]
    [ ! -e "$TEST_TMPDIR/should-not-exist" ]
}

@test "main: ambiguous benchmark fails before building anything" {
    create_stubs
    run_script --root "$ROOT" --benchmark FooBenchmark
    [ "$status" -ne 0 ]
    [[ "$output" == *"classes match"* ]]
    [ ! -e "$TEST_TMPDIR/mvnw.args" ]
}

@test "main: --root without mvnw fails with a clear message" {
    run_script --root "$ROOT" --benchmark BarBenchmark --output-folder "$TEST_TMPDIR/out"
    [ "$status" -ne 0 ]
    [[ "$output" == *"mvnw not found"* ]]
}
