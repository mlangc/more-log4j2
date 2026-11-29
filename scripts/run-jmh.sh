#!/usr/bin/env bash
set -euo pipefail

if (( BASH_VERSINFO[0] < 5 )); then
    printf 'Error: bash 5+ required (found %s)\n' "$BASH_VERSION" >&2
    exit 1
fi

BENCHMARK=""
THREADS="1"
OUTPUT_FOLDER=""
ROOT="$PWD"
JMH_ARGS=()

# Set by resolve_benchmark
BENCHMARK_FILE=""
BENCHMARK_FQN=""
BENCHMARK_SIMPLE_NAME=""
BENCHMARK_MODULE=""

# Set by main before the build, which may rewrite license headers
GIT_COMMIT="unknown"
GIT_STATE="unknown"

# Set by build_and_resolve_classpath
CLASSPATH_FILE=""

# Set by parse_threads
THREAD_LIST=()

usage() {
    cat <<'EOF'
Usage: run-jmh.sh --benchmark NAME [OPTIONS] [-- JMH_ARGS...]

Builds the project, then runs one JMH benchmark class once per requested thread
count (sequentially). Stops at the first failing run.

Options:
  --benchmark NAME       Simple or fully qualified name of the benchmark class,
                         e.g. ThrottlingFilterThrottlerBenchmark. The class is
                         looked up in src/test/java of all modules; a simple name
                         matching several classes is an error.
  --threads LIST         Comma-separated benchmark thread counts, e.g. 1,2,4
                         (default: 1)
  --output-folder DIR    Where to place the result files (default: current
                         directory; created if missing)
  --root DIR             Repository root (default: current directory)
  --help

Everything after -- is passed to JMH unchanged, e.g.
  run-jmh.sh --benchmark Foo --threads 1,2 -- -f 10 -p maxEvents=50000 -prof gc
(-t, -rf and -rff are set by this script and must not be passed.)

For every thread count N two files are written:
  <SimpleName>-<uname -m>-<N>-threads-<epochMillis>.json      JMH results
  <SimpleName>-<uname -m>-<N>-threads-<epochMillis>.env.txt   machine, JVM and git info
The timestamp is taken once per invocation, so all files of one sweep share it.

Uses the java from JAVA_HOME if set, otherwise from PATH. The build is always run
(./mvnw test-compile), which may update license headers of tracked sources.
EOF
}

die() {
    printf 'Error: %s\n' "$*" >&2
    exit 1
}

need_value() {
    (( $# >= 2 )) || die "$1 requires a value"
}

parse_args() {
    while (( $# > 0 )); do
        case "$1" in
            --help|-h) usage; exit 0 ;;
            --benchmark=*) BENCHMARK="${1#*=}"; shift ;;
            --benchmark) need_value "$@"; BENCHMARK="$2"; shift 2 ;;
            --threads=*) THREADS="${1#*=}"; shift ;;
            --threads) need_value "$@"; THREADS="$2"; shift 2 ;;
            --output-folder=*) OUTPUT_FOLDER="${1#*=}"; shift ;;
            --output-folder) need_value "$@"; OUTPUT_FOLDER="$2"; shift 2 ;;
            --root=*) ROOT="${1#*=}"; shift ;;
            --root) need_value "$@"; ROOT="$2"; shift 2 ;;
            --) shift; JMH_ARGS=("$@"); break ;;
            *) die "unknown option: $1 (JMH options go after --)" ;;
        esac
    done
}

# Fills THREAD_LIST from a comma-separated list of positive integers.
parse_threads() {
    local spec="$1" t seen=","
    [[ "$spec" =~ ^[1-9][0-9]*(,[1-9][0-9]*)*$ ]] \
        || die "invalid --threads '$spec' (expected comma-separated positive integers, e.g. 1,2,4)"
    THREAD_LIST=()
    local parts
    IFS=, read -r -a parts <<< "$spec"
    for t in "${parts[@]}"; do
        # Duplicates would produce identical file names
        [[ "$seen" != *",$t,"* ]] || die "duplicate thread count in --threads: $t"
        seen+="$t,"
        THREAD_LIST+=("$t")
    done
}

# -t, -rf and -rff are owned by this script
validate_jmh_args() {
    local arg
    for arg in ${JMH_ARGS[@]+"${JMH_ARGS[@]}"}; do
        case "$arg" in
            -t|-rf|-rff) die "JMH option $arg is set by this script; use --threads / --output-folder instead" ;;
        esac
    done
}

# Prints the paths of all src/test/java sources matching NAME (simple or fully qualified).
# Hidden directories (.git, .claude/worktrees, ...) and target/ are not searched.
find_benchmark_sources() {
    local name="$1" simple="${1##*.}" suffix="" file
    [[ "$name" == *.* ]] && suffix="/${name//.//}.java"
    while IFS= read -r file; do
        if [[ -z "$suffix" || "$file" == *"$suffix" ]]; then
            printf '%s\n' "$file"
        fi
    done < <(find "$ROOT" -mindepth 1 \( -name target -o -name '.*' \) -prune -o \
                 -type f -name "$simple.java" -path '*/src/test/java/*' -print | sort)
}

source_path_to_fqn() {
    local rel="${1##*/src/test/java/}"
    rel="${rel%.java}"
    printf '%s\n' "${rel//\//.}"
}

# Sets BENCHMARK_FILE, BENCHMARK_FQN, BENCHMARK_SIMPLE_NAME and BENCHMARK_MODULE
resolve_benchmark() {
    local name="$1" matches=() file
    [[ "$name" =~ ^[A-Za-z_][A-Za-z0-9_]*(\.[A-Za-z_][A-Za-z0-9_]*)*$ ]] \
        || die "invalid benchmark name '$name'"
    while IFS= read -r file; do
        matches+=("$file")
    done < <(find_benchmark_sources "$name")

    case "${#matches[@]}" in
        0) die "no class '$name' found in src/test/java under $ROOT" ;;
        1) ;;
        *)
            printf 'Error: %s classes match '"'%s'"' - use a fully qualified name:\n' "${#matches[@]}" "$name" >&2
            for file in "${matches[@]}"; do
                printf '  %s  (%s)\n' "$(source_path_to_fqn "$file")" "${file#"$ROOT"/}" >&2
            done
            exit 1
            ;;
    esac

    BENCHMARK_FILE="${matches[0]}"
    BENCHMARK_FQN="$(source_path_to_fqn "$BENCHMARK_FILE")"
    BENCHMARK_SIMPLE_NAME="${BENCHMARK_FQN##*.}"
    local rel="${BENCHMARK_FILE#"$ROOT"/}"
    if [[ "$rel" == src/test/java/* ]]; then
        BENCHMARK_MODULE=""   # class lives in the root project itself
    else
        BENCHMARK_MODULE="${rel%%/src/test/java/*}"
    fi
}

# Milliseconds since the epoch. EPOCHREALTIME's decimal separator is locale dependent.
epoch_millis_from_realtime() {
    local us="${1//[.,]/}"
    printf '%s\n' "${us:0:${#us}-3}"
}

epoch_millis() {
    epoch_millis_from_realtime "$EPOCHREALTIME"
}

result_base_name() {
    local simple="$1" arch="$2" threads="$3" millis="$4"
    printf '%s-%s-%s-threads-%s\n' "$simple" "$arch" "$threads" "$millis"
}

java_bin() {
    if [[ -n "${JAVA_HOME:-}" ]]; then
        printf '%s\n' "$JAVA_HOME/bin/java"
    else
        printf 'java\n'
    fi
}

cpu_model() {
    local model=""
    if [[ "$(uname -s)" == Darwin ]]; then
        model="$(sysctl -n machdep.cpu.brand_string 2>/dev/null || true)"
    elif command -v lscpu >/dev/null 2>&1; then
        model="$(LC_ALL=C lscpu | sed -n 's/^Model name:[[:space:]]*//p' | head -n 1)"
    fi
    printf '%s\n' "${model:-unknown}"
}

# Prints machine, JVM and git info. Arguments: threads, classpath, then the full JMH command line.
describe_environment() {
    local threads="$1" classpath="$2" arg display=()
    shift 2
    for arg in "$@"; do
        if [[ "$arg" == "$classpath" ]]; then display+=('<classpath, see below>'); else display+=("$arg"); fi
    done
    local clocksource="n/a"
    local clocksource_file=/sys/devices/system/clocksource/clocksource0/current_clocksource
    [[ -r "$clocksource_file" ]] && clocksource="$(<"$clocksource_file")"

    printf 'benchmark:    %s\n' "$BENCHMARK_FQN"
    printf 'threads:      %s\n' "$threads"
    printf 'date:         %s\n' "$(date -u +%Y-%m-%dT%H:%M:%SZ)"
    printf 'host:         %s\n' "$(uname -a)"
    printf 'arch:         %s\n' "$(uname -m)"
    printf 'cpu:          %s\n' "$(cpu_model)"
    printf 'online cpus:  %s\n' "$(getconf _NPROCESSORS_ONLN 2>/dev/null || echo unknown)"
    printf 'clocksource:  %s\n' "$clocksource"
    printf 'git commit:   %s (%s)\n' "$GIT_COMMIT" "$GIT_STATE"
    printf 'command:      %s\n' "$(printf '%q ' "${display[@]}")"
    printf '\njava -version:\n'
    "$(java_bin)" -version 2>&1
    printf '\nclasspath:\n'
    printf '%s\n' "$classpath" | tr ':' '\n' | sed 's/^/  /'
}

# Compiles the benchmark's module (and what it depends on) and writes its test
# classpath to target/jmh-classpath.txt of every module in the build. Maven resolves
# the relative path per module, so the result does not depend on the build order.
build_and_resolve_classpath() {
    local cp_file="$ROOT/${BENCHMARK_MODULE:+$BENCHMARK_MODULE/}target/jmh-classpath.txt" pl_args=()
    [[ -z "$BENCHMARK_MODULE" ]] || pl_args=(-pl "$BENCHMARK_MODULE" -am)
    [[ -x "$ROOT/mvnw" ]] || die "$ROOT/mvnw not found or not executable (is --root the repository root?)"
    rm -f "$cp_file"   # never trust a classpath file left behind by an earlier run
    printf 'Building %s...\n' "${BENCHMARK_MODULE:-project}"
    (cd "$ROOT" && ./mvnw -B -q test-compile dependency:build-classpath \
        -Dmdep.includeScope=test -Dmdep.outputFile=target/jmh-classpath.txt ${pl_args[@]+"${pl_args[@]}"})
    [[ -s "$cp_file" ]] || die "could not determine the classpath of module '${BENCHMARK_MODULE:-.}'"
    CLASSPATH_FILE="$cp_file"
}

main() {
    parse_args "$@"
    [[ -n "$BENCHMARK" ]] || { usage >&2; die "--benchmark is required"; }
    parse_threads "$THREADS"
    validate_jmh_args

    [[ -d "$ROOT" ]] || die "--root '$ROOT' is not a directory"
    ROOT="$(cd "$ROOT" && pwd)"
    resolve_benchmark "$BENCHMARK"

    OUTPUT_FOLDER="${OUTPUT_FOLDER:-$PWD}"
    mkdir -p "$OUTPUT_FOLDER"
    OUTPUT_FOLDER="$(cd "$OUTPUT_FOLDER" && pwd)"
    printf 'Benchmark: %s (module %s)\n' "$BENCHMARK_FQN" "${BENCHMARK_MODULE:-.}"

    GIT_COMMIT="$(git -C "$ROOT" rev-parse HEAD 2>/dev/null || echo unknown)"
    GIT_STATE="clean"
    [[ -z "$(git -C "$ROOT" status --porcelain --untracked-files=no 2>/dev/null || true)" ]] || GIT_STATE="dirty"
    build_and_resolve_classpath

    local module_dir="$ROOT/$BENCHMARK_MODULE"
    local dependency_cp classpath
    dependency_cp="$(<"$CLASSPATH_FILE")"
    classpath="$module_dir/target/test-classes:$module_dir/target/classes:$dependency_cp"
    local pattern="^${BENCHMARK_FQN//./\\.}\\."
    local arch millis java
    arch="$(uname -m)"
    millis="$(epoch_millis)"
    java="$(java_bin)"

    local threads base result_file env_file rc cmd
    for threads in "${THREAD_LIST[@]}"; do
        base="$OUTPUT_FOLDER/$(result_base_name "$BENCHMARK_SIMPLE_NAME" "$arch" "$threads" "$millis")"
        result_file="$base.json"
        env_file="$base.env.txt"
        cmd=("$java" -cp "$classpath" org.openjdk.jmh.Main "$pattern"
             -t "$threads" -rf json -rff "$result_file" -foe true ${JMH_ARGS[@]+"${JMH_ARGS[@]}"})

        describe_environment "$threads" "$classpath" "${cmd[@]}" > "$env_file"
        printf '\n=== %s with %s thread(s) ===\n' "$BENCHMARK_SIMPLE_NAME" "$threads"
        rc=0
        "${cmd[@]}" || rc=$?
        (( rc == 0 )) || die "JMH failed with exit code $rc for $threads thread(s); stopping"
        [[ -s "$result_file" ]] || die "JMH produced no results for $threads thread(s); stopping"
        printf 'Results: %s\n' "$result_file"
    done
}

# Allow sourcing by bats tests without triggering main
if [[ -z "${BATS_TEST_FILENAME:-}" ]]; then
    main "$@"
fi
