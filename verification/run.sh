#!/usr/bin/env bash
# Model-checks the designs under verification/tla with TLC inside a container.
# TLC is never a build dependency: this script downloads a pinned
# tla2tools.jar, checks its SHA-256 and runs it in eclipse-temurin:21-jdk.
#
# Usage: verification/run.sh [tool|durable|child] [all|base|large|reach|findings|mutants|evidence]
#   tool      the managed tool operation suite, ToolOperation.tla (the default)
#   durable   the durable step suite under a run lease, DurableStep.tla
#   child     the child run suite, one delegation under two leases, ChildRun.tla
#   base      the model against every property; must find no violation
#   large     the same at the larger bounds of the suite's Large.cfg
#   reach     each witness of the suite must be reachable
#   findings  each finding drops one named assumption; TLC must still report
#             the violation the finding records
#   mutants   each mutant must make TLC report a violation of its target, and
#             a mutant's control run, if it has one, must find none
#   all       all of the above, then writes the suite's evidence file
#   evidence  rewrites the suite's evidence file from the last run's logs
#
# Each suite keeps its logs in its own directory, verification/.work/<suite>.
# Prints PASS only if the base model has no violation at both bounds, every
# witness is reached, every finding is reproduced, every mutant is caught by
# its target and every control run finds no violation.
set -euo pipefail

TLA_VERSION="v1.8.0"
TLA_SHA256="b6cd3c359d6b9f5ee8af6699fb8e0e87606cbbff644954fbe79fd8f4b68da6f7"
TLA_URL="https://github.com/tlaplus/tlaplus/releases/download/${TLA_VERSION}/tla2tools.jar"
IMAGE="eclipse-temurin:21-jdk"
# TLC worker threads; at most 6, so that other containers on the machine keep room
WORKERS="${TLC_WORKERS:-6}"
case "$WORKERS" in ''|*[!0-9]*) WORKERS=6 ;; esac
[ "$WORKERS" -ge 1 ] && [ "$WORKERS" -le 6 ] || WORKERS=6
# TLC's heap, such as 6g; unset leaves the JVM default. With a heap set, half
# of it holds fingerprints, so that a large run spills less to disk.
HEAP="${TLC_HEAP:-}"
case "$HEAP" in ''|[1-9]g|[1-9][0-9]g) ;; *) echo "TLC_HEAP must be like 6g" >&2; exit 2 ;; esac

here="$(cd "$(dirname "$0")" && pwd)"
jar="$here/tools/tla2tools.jar"
suite="tool"
case "${1:-}" in tool|durable|child) suite="$1"; shift ;; esac
mode="${1:-all}"
ok=1

case "$suite" in
  tool)
    name="ToolOperation"
    mutant_dir="tla/mutants"
    mutant_prefix="M"
    findings_dir="tla/findings"
    REACH="NoHappyPath NoUnknownWhileCallInFlight NoEditedRun NoEditRefused NoSweep Never_Proposed Never_Denied
Never_AwaitingApproval Never_Rejected Never_Expired Never_Authorized
Never_Substituted Never_Executing Never_Confirmed Never_Failed Never_Unknown
Never_Cancelled"
    CHECKS="TypeOK, P1 to P11, TransitionsFollowTable"
    property_prefix="P"
    table_property="TransitionsFollowTable"
    assumption_constants="TimeoutWithinLease|CancelStopsHandler"
    evidence_name="tool-operation.json"
    subject="Managed tool operation lifecycle with human approval, approval with changed arguments, the expiry sweep and an owner lease on Executing, 0.2 target design"
    ;;
  durable)
    name="DurableStep"
    mutant_dir="tla/durable-mutants"
    mutant_prefix="DM"
    findings_dir="tla/durable-findings"
    REACH="NoTakeoverBeforeStart NoCrashAfterEntry NoReconciliation NoStaleRejection NoReplay
Never_Started Never_Completed Never_Failed"
    CHECKS="TypeOK, D1 to D7"
    property_prefix="D"
    table_property=""
    assumption_constants="NoAssumptionConstant"
    evidence_name="durable-step.json"
    subject="Durable steps of one run under a run lease: acquire, renewal, release, start, entry, outcome, reconciliation and replay, 0.2 target design"
    ;;
  child)
    name="ChildRun"
    mutant_dir="tla/child-mutants"
    mutant_prefix="CM"
    findings_dir="tla/child-findings"
    REACH="NoFinish NoCrashBeforeReceipt NoCrashAfterReceipt NoStaleParent NoLateWrite NoUnknownWrite"
    CHECKS="TypeOK, C1 to C7"
    property_prefix="C"
    table_property=""
    assumption_constants="NoAssumptionConstant"
    evidence_name="child-run.json"
    subject="One delegation of a root run to a child run under both runs' leases: link, creation, model attempts, approvals through the root, writes, receipt and takeover, 0.2 target design"
    ;;
esac

work="$here/.work/$suite"
base_cfg="$here/tla/$name.cfg"
large_cfg="$here/tla/${name}Large.cfg"
model="$here/tla/$name.tla"
model_paths="tla/$name.tla tla/$name.cfg tla/${name}Large.cfg $mutant_dir $findings_dir"

sha256_of() {
  if command -v sha256sum >/dev/null 2>&1; then sha256sum "$1" | cut -d' ' -f1
  else shasum -a 256 "$1" | cut -d' ' -f1; fi
}

fetch_jar() {
  if [ ! -f "$jar" ]; then
    mkdir -p "$here/tools"
    curl -fsSL -o "$jar.part" "$TLA_URL"
    mv "$jar.part" "$jar"
  fi
  local got
  got="$(sha256_of "$jar")"
  if [ "$got" != "$TLA_SHA256" ]; then
    echo "tla2tools.jar: SHA-256 is $got, expected $TLA_SHA256" >&2
    exit 1
  fi
}

# tlc <config> <module> <log>; paths relative to verification/
tlc() {
  local rc=0 start end
  local -a jvm=() fp=()
  [ -z "$HEAP" ] || { jvm=("-Xmx$HEAP"); fp=(-fpmem 0.5); }
  start="$(date +%s)"
  docker run --rm -v "$here":/v -w /v/tla "$IMAGE" \
    java -XX:+UseParallelGC ${jvm[@]+"${jvm[@]}"} -DTLA-Library=/v/tla -cp /v/tools/tla2tools.jar tlc2.TLC \
      -workers "$WORKERS" ${fp[@]+"${fp[@]}"} -noGenerateSpecTE -metadir /tmp/tlc-states \
      -config "/v/$1" "/v/$2" >"$3" 2>&1 || rc=$?
  end="$(date +%s)"
  echo "$rc $((end - start)) ${HEAP:-default}" >"$3.meta"
}

# module_file <module>: the .tla file of a module of this suite
module_file() {
  local d
  for d in tla "$mutant_dir" "$findings_dir"; do
    if [ -f "$here/$d/$1.tla" ]; then echo "$here/$d/$1.tla"; return; fi
  done
}

# mutant_files, finding_files: the suite's mutant and finding modules, sorted
mutant_files() { ls "$here/$mutant_dir"/"$mutant_prefix"[0-9]*.tla 2>/dev/null | LC_ALL=C sort || true; }
finding_files() { ls "$here/$findings_dir"/F[0-9]*.tla 2>/dev/null | LC_ALL=C sort || true; }

# def_at <line> <module>: the top-level definition that contains the line
def_at() {
  awk -v n="$1" 'NR > n { exit } /^[A-Za-z][A-Za-z0-9_]*(\(.*\))? *==/ { d = $1 } END { print d }' "$(module_file "$2")"
}

# PASS, VIOLATED <name>, or ERROR. TLC names a violated property, or, for one
# conjunct of a conjoined property, gives its line; the line is mapped back.
verdict() {
  local name at
  [ -f "$1" ] || { echo "NOT RUN"; return; }
  if grep -q '^Model checking completed. No error has been found.' "$1" \
     && grep -Eq ' 0 states left on queue' "$1"; then
    echo "PASS"; return
  fi
  name="$(sed -n -E 's/^Error: (Invariant|Action property|Property) ([A-Za-z0-9_]+) is violated.*/\2/p' "$1" | head -n1)"
  if [ -z "$name" ]; then
    at="$(sed -n -E 's/^Error: (Invariant|Action property|Property) line ([0-9]+), col .* of module ([A-Za-z0-9_]+) is violated.*/\2 \3/p' "$1" | head -n1)"
    [ -z "$at" ] || name="$(def_at "${at% *}" "${at#* }")"
  fi
  if [ -n "$name" ]; then echo "VIOLATED $name"; return; fi
  if grep -q '^Error: Temporal properties were violated' "$1"; then echo "VIOLATED temporal"; return; fi
  echo "ERROR"
}

num() { tr -d ',' ; }
distinct_of() { [ -f "$1" ] || { echo null; return; }; sed -n -E 's/.* ([0-9,]+) distinct states found.*/\1/p' "$1" | tail -n1 | num; }
generated_of() { sed -n -E 's/^([0-9,]+) states generated.*/\1/p' "$1" | tail -n1 | num; }
depth_of() { sed -n -E 's/^The depth of the complete state graph search is ([0-9]+).*/\1/p' "$1" | tail -n1; }
tlc_time_of() { sed -n -E 's/^Finished in (.*) at .*/\1/p' "$1" | tail -n1; }
wall_of() { cut -d' ' -f2 "$1.meta"; }
heap_of() { local h; h="$(cut -d' ' -f3 "$1.meta")"; echo "${h:-default}"; }
trace_of() { [ -f "$1" ] || { echo 0; return; }; grep -c '^State [0-9]*:' "$1" || true; }

kind_of() {
  case "$suite:$1" in
    *:TypeOK|*:Never_*|*:No[A-Z]*) echo INVARIANT ;;
    tool:P5_*|tool:P6_*|tool:P7_*) echo INVARIANT ;;
    durable:D1_*|durable:D2_*|durable:D3_*|durable:D5_*|durable:D6_*) echo INVARIANT ;;
    child:C1_*|child:C2_*|child:C3_*|child:C5_*|child:C6_*|child:C7_*) echo INVARIANT ;;
    *) echo PROPERTY ;;
  esac
}

# reach_target <witness>: the name a witness is reported under
reach_target() {
  case "$1" in
    NoHappyPath) echo "HappyPath" ;;
    NoUnknownWhileCallInFlight) echo "UnknownWhileCallInFlight" ;;
    NoEditedRun) echo "EditedRun" ;;
    NoEditRefused) echo "EditRefused" ;;
    NoSweep) echo "Sweep" ;;
    Never_*) echo "${1#Never_}" ;;
    No*) echo "${1#No}" ;;
    *) echo "$1" ;;
  esac
}

# make_cfg <out> <checks> <constraint> [override ...]: the base bounds, the
# named checks. An override "Name <- Def" substitutes a definition; an
# override "Name = Value" replaces the base value of a constant.
make_cfg() {
  local out="$1" checks="$2" constraint="$3" c o drop=""
  shift 3
  for o in "$@"; do
    case "$o" in *" = "*) drop="$drop ${o%% = *}" ;; esac
  done
  {
    awk -v drop="$drop" '
      BEGIN { n = split(drop, d, " "); for (i = 1; i <= n; i++) skip[d[i]] = 1 }
      /^SPECIFICATION/ { exit }
      ($1 in skip) && $2 == "=" { next }
      { print }' "$base_cfg"
    for o in "$@"; do printf '    %s\n' "$o"; done
    printf '\nSPECIFICATION Spec\nCHECK_DEADLOCK FALSE\n'
    [ -z "$constraint" ] || printf 'CONSTRAINT %s\n' "$constraint"
    for c in $checks; do printf '%s %s\n' "$(kind_of "$c")" "$c"; done
  } >"$out"
}

header_of() { sed -n -E "s/^\\\\\\* $2: *(.*)\$/\\1/p" "$1"; }

# overrides_of <module file>: its override lines, one per line
overrides_of() { header_of "$1" override; }

# check_with_overrides <name> <module file> <checks> <constraint>
check_with_overrides() {
  local name="$1" file="$2" checks="$3" constraint="$4" rel line
  local -a overrides=()
  while IFS= read -r line; do overrides+=("$line"); done < <(overrides_of "$file")
  make_cfg "$work/$name.cfg" "$checks" "$constraint" ${overrides[@]+"${overrides[@]}"}
  rel="${file#"$here"/}"
  tlc ".work/$suite/$name.cfg" "$rel" "$work/$name.log"
}

run_bound() {
  local label="$1" cfg="$2" r
  tlc "tla/$(basename "$cfg")" "tla/$name.tla" "$work/$label.log"
  r="$(verdict "$work/$label.log")"
  printf '%-9s %-8s %s distinct states, %s generated, depth %s, TLC %s, wall %ss\n' \
    "$label" "$r" "$(distinct_of "$work/$label.log")" "$(generated_of "$work/$label.log")" \
    "$(depth_of "$work/$label.log")" "$(tlc_time_of "$work/$label.log")" "$(wall_of "$work/$label.log")"
  [ "$r" = "PASS" ] || { ok=0; grep -m3 '^Error' "$work/$label.log" || true; }
}

run_base() { run_bound base "$base_cfg"; }
run_large() { run_bound large "$large_cfg"; }

run_reach() {
  local n r
  for n in $REACH; do
    make_cfg "$work/$n.cfg" "$n" ""
    tlc ".work/$suite/$n.cfg" "tla/$name.tla" "$work/$n.log"
    r="$(verdict "$work/$n.log")"
    if [ "$r" = "VIOLATED $n" ]; then
      printf 'reach     %-28s reached, trace of %s states\n' "$(reach_target "$n")" "$(trace_of "$work/$n.log")"
    else
      printf 'reach     %-28s NOT REACHED (%s)\n' "$(reach_target "$n")" "$r"; ok=0
    fi
  done
}

# A finding drops one named assumption; TLC must report the violation of its
# target, so that the claim "the design needs this assumption" stays checked.
run_findings() {
  local m b target r
  for m in $(finding_files); do
    b="$(basename "$m" .tla)"
    target="$(header_of "$m" target | head -n1)"
    check_with_overrides "$b" "$m" "$target" ""
    r="$(verdict "$work/$b.log")"
    if [ "$r" = "VIOLATED $target" ]; then
      printf 'finding   %-36s reproduced: %s violated, trace of %s states\n' "$b" "$target" "$(trace_of "$work/$b.log")"
    else
      printf 'finding   %-36s NOT REPRODUCED (%s)\n' "$b" "$r"; ok=0
    fi
  done
}

run_mutants() {
  local m b target holds constraint r
  for m in $(mutant_files); do
    b="$(basename "$m" .tla)"
    target="$(header_of "$m" target | head -n1)"
    check_with_overrides "$b" "$m" "$target" ""
    r="$(verdict "$work/$b.log")"
    if [ "$r" = "VIOLATED $target" ]; then
      printf 'mutant    %-36s caught by %s, trace of %s states\n' "$b" "$target" "$(trace_of "$work/$b.log")"
    else
      printf 'mutant    %-36s MISSED by %s (%s, %s distinct states)\n' "$b" "$target" "$r" "$(distinct_of "$work/$b.log")"
      ok=0
    fi
    holds="$(header_of "$m" holds | head -n1)"
    [ -n "$holds" ] || continue
    constraint="$(header_of "$m" constraint | head -n1)"
    check_with_overrides "${b}_holds" "$m" "$holds" "$constraint"
    r="$(verdict "$work/${b}_holds.log")"
    if [ "$r" = "PASS" ]; then
      printf 'control   %-36s %s holds, %s distinct states, TLC %s\n' "$b" "$holds" \
        "$(distinct_of "$work/${b}_holds.log")" "$(tlc_time_of "$work/${b}_holds.log")"
    else
      printf 'control   %-36s %s does NOT hold (%s)\n' "$b" "$holds" "$r"; ok=0
    fi
  done
}

json_str() { sed -e 's/\\/\\\\/g' -e 's/"/\\"/g'; }

# bounds_json <cfg>: the bounds of a configuration as a JSON object; the
# assumption constants are reported separately
bounds_json() {
  local first=1 line
  printf '{'
  while IFS= read -r line; do
    [ "$first" = 1 ] || printf ', '
    first=0
    printf '"%s": "%s"' "$(printf '%s' "$line" | sed -E 's/^ *([A-Za-z]+) = .*/\1/')" \
      "$(printf '%s' "$line" | sed -E 's/^ *[A-Za-z]+ = (.*)$/\1/' | json_str)"
  done < <(awk '/^CONSTANTS/ { on = 1; next } /^SPECIFICATION/ { on = 0 } on && / = / { print }' "$1" \
           | grep -v -E '^ *No[A-Za-z]+ = ' | grep -v -E "^ *($assumption_constants) = ")
  printf '}'
}

# run_json <log> <cfg>: one model-checking run as a JSON object
run_json() {
  printf '{"config": "verification/tla/%s", "bounds": %s, "result": "%s", "distinct_states": %s, "states_generated": %s, "depth": %s, "tlc_time": "%s", "wall_seconds": %s, "heap": "%s", "checks": "%s"}' \
    "$(basename "$2")" "$(bounds_json "$2")" "$(verdict "$1")" "$(distinct_of "$1")" "$(generated_of "$1")" \
    "$(depth_of "$1")" "$(tlc_time_of "$1")" "$(wall_of "$1")" "$(heap_of "$1")" "$CHECKS"
}

# caught_by <property>: the ids of the mutants caught by it, as JSON strings
caught_by() {
  local m b target caught=""
  for m in $(mutant_files); do
    b="$(basename "$m" .tla)"
    target="$(header_of "$m" target | head -n1)"
    if [ "$target" = "$1" ] && [ "$(verdict "$work/$b.log")" = "VIOLATED $target" ]; then
      caught="$caught${caught:+, }\"${b%%_*}\""
    fi
  done
  printf '%s' "$caught"
}

# PASS or FAIL, recomputed from the logs of the last run
overall_from_logs() {
  local n m b target holds
  [ "$(verdict "$work/base.log")" = "PASS" ] || { echo FAIL; return; }
  [ "$(verdict "$work/large.log")" = "PASS" ] || { echo FAIL; return; }
  for n in $REACH; do
    [ "$(verdict "$work/$n.log")" = "VIOLATED $n" ] || { echo FAIL; return; }
  done
  for m in $(finding_files); do
    b="$(basename "$m" .tla)"
    target="$(header_of "$m" target | head -n1)"
    [ "$(verdict "$work/$b.log")" = "VIOLATED $target" ] || { echo FAIL; return; }
  done
  for m in $(mutant_files); do
    b="$(basename "$m" .tla)"
    target="$(header_of "$m" target | head -n1)"
    [ "$(verdict "$work/$b.log")" = "VIOLATED $target" ] || { echo FAIL; return; }
    holds="$(header_of "$m" holds | head -n1)"
    [ -z "$holds" ] || [ "$(verdict "$work/${b}_holds.log")" = "PASS" ] || { echo FAIL; return; }
  done
  echo PASS
}

# inputs_json: the SHA-256 of every model input of the suite, by path from the
# repository root, sorted by path
inputs_json() {
  local first=1 f rel
  printf '['
  while IFS= read -r f; do
    [ -n "$f" ] || continue
    rel="verification/${f#"$here"/}"
    [ "$first" = 1 ] || printf ', '
    first=0
    printf '{"path": "%s", "sha256": "%s"}' "$rel" "$(sha256_of "$f")"
  done < <({ for p in $model_paths; do
               if [ -d "$here/$p" ]; then ls "$here/$p"/*.tla 2>/dev/null || true
               elif [ -f "$here/$p" ]; then echo "$here/$p"; fi
             done; } | LC_ALL=C sort)
  printf ']'
}

write_evidence() {
  local out="$here/evidence/$evidence_name" commit modified tlcv first n r m b target claim id line
  local both holds constraint hj constant value dropped
  mkdir -p "$here/evidence"
  # shellcheck disable=SC2086
  commit="$(cd "$here" && git log -1 --format=%H -- $model_paths 2>/dev/null || true)"
  [ -n "$commit" ] || commit="uncommitted"
  # shellcheck disable=SC2086
  if (cd "$here" && git diff --quiet HEAD -- $model_paths 2>/dev/null) \
     && [ -z "$(cd "$here" && git ls-files --others --exclude-standard -- $model_paths 2>/dev/null)" ]; then
    modified=false
  else
    modified=true
  fi
  tlcv="$(sed -n -E 's/^TLC2 Version (.*)$/\1/p' "$work/base.log" | head -n1)"
  if [ "$(verdict "$work/base.log")" = "PASS" ] && [ "$(verdict "$work/large.log")" = "PASS" ]; then
    both="no violation within the bounds"
  else
    both="see base_run and large_run"
  fi
  {
    printf '{\n'
    printf '  "subject": "%s",\n' "$subject"
    printf '  "evidence_label": "Model-checked within the stated bounds, against a model of the design; not yet tied to the implementation",\n'
    printf '  "implementation_conformance": "none yet",\n'
    printf '  "date": "%s",\n' "$(date -u -r "$work/base.log" +%Y-%m-%dT%H:%M:%SZ 2>/dev/null || date -u +%Y-%m-%dT%H:%M:%SZ)"
    printf '  "model": {"files": ['
    first=1
    for n in $model_paths; do
      [ -e "$here/$n" ] || continue
      [ "$first" = 1 ] || printf ', '
      first=0
      if [ -d "$here/$n" ]; then printf '"verification/%s/"' "$n"; else printf '"verification/%s"' "$n"; fi
    done
    printf '], "commit": "%s", "modified_since_commit": %s},\n' "$commit" "$modified"
    printf '  "inputs": %s,\n' "$(inputs_json)"
    printf '  "tool": {"name": "TLC", "version": "%s", "release": "%s", "jar": "tla2tools.jar", "sha256": "%s", "image": "%s", "workers": %s},\n' "$tlcv" "$TLA_VERSION" "$TLA_SHA256" "$IMAGE" "$WORKERS"
    printf '  "bounds_note": "reachability, findings and mutants use the base_run bounds",\n'
    printf '  "assumptions": ['
    first=1
    while IFS= read -r line; do
      id="${line%% *}"
      line="${line#* }"
      constant="${line%%: *}"
      claim="$(printf '%s' "${line#*: }" | json_str)"
      value="$(sed -n -E "s/^ *${constant} = (.*)\$/\\1/p" "$base_cfg" | head -n1)"
      dropped=""
      for m in $(finding_files); do
        if header_of "$m" override | grep -q -E "^${constant} = "; then
          b="$(basename "$m" .tla)"
          dropped="$dropped${dropped:+, }\"${b%%_*}\""
        fi
      done
      [ "$first" = 1 ] || printf ', '
      first=0
      printf '{"id": "%s", "constant": "%s", "claim": "%s", "value_in_base_and_large_runs": "%s", "dropped_in_findings": [%s]}' \
        "$id" "$constant" "$claim" "$value" "$dropped"
    done < <(sed -n -E 's/^\(\* (A[0-9]) ([A-Za-z]+): (.*) \*\)$/\1 \2: \3/p' "$model")
    printf '],\n'
    printf '  "base_run": %s,\n' "$(run_json "$work/base.log" "$base_cfg")"
    printf '  "large_run": %s,\n' "$(run_json "$work/large.log" "$large_cfg")"
    printf '  "properties": [\n'
    first=1
    while IFS= read -r line; do
      id="${line%%:*}"
      claim="$(printf '%s' "${line#*: }" | json_str)"
      n="$(grep -o -E "^${id}_[A-Za-z]+ ==" "$model" | head -n1 | cut -d' ' -f1)"
      [ "$first" = 1 ] || printf ',\n'
      first=0
      printf '    {"id": "%s", "name": "%s", "claim": "%s", "result": "%s", "mutants_caught": [%s]}' \
        "$id" "$n" "$claim" "$both" "$(caught_by "$n")"
    done < <(sed -n -E "s/^\\(\\* (${property_prefix}[0-9]+): (.*) \\*\\)\$/\\1: \\2/p" "$model")
    if [ -n "$table_property" ]; then
      n="$table_property"
      claim="$(sed -n -E 's/^\(\* (Every change of an operation.*) \*\)$/\1/p' "$model" | head -n1 | json_str)"
      printf ',\n    {"id": "Table", "name": "%s", "claim": "%s", "result": "%s", "mutants_caught": [%s]}' "$n" "$claim" "$both" "$(caught_by "$n")"
    fi
    printf '\n  ],\n'
    printf '  "reachability": ['
    first=1
    for n in $REACH; do
      [ "$first" = 1 ] || printf ', '
      first=0
      if [ "$(verdict "$work/$n.log")" = "VIOLATED $n" ]; then r="reached"; else r="not reached"; fi
      printf '{"target": "%s", "result": "%s", "trace_states": %s}' "$(reach_target "$n")" "$r" "$(trace_of "$work/$n.log")"
    done
    printf '],\n'
    printf '  "findings": [\n'
    first=1
    for m in $(finding_files); do
      b="$(basename "$m" .tla)"
      target="$(header_of "$m" target | head -n1)"
      claim="$(header_of "$m" finding | head -n1 | json_str)"
      if [ "$(verdict "$work/$b.log")" = "VIOLATED $target" ]; then r="reproduced: the property is violated without the assumption"; else r="not reproduced"; fi
      [ "$first" = 1 ] || printf ',\n'
      first=0
      printf '    {"id": "%s", "module": "%s", "finding": "%s", "override": "%s", "property": "%s", "result": "%s", "trace_states": %s}' \
        "${b%%_*}" "$b" "$claim" "$(header_of "$m" override | head -n1 | json_str)" "$target" "$r" "$(trace_of "$work/$b.log")"
    done
    printf '\n  ],\n'
    printf '  "mutants": [\n'
    first=1
    for m in $(mutant_files); do
      b="$(basename "$m" .tla)"
      target="$(header_of "$m" target | head -n1)"
      claim="$(header_of "$m" mutant | head -n1 | json_str)"
      if [ "$(verdict "$work/$b.log")" = "VIOLATED $target" ]; then r="caught"; else r="missed"; fi
      holds="$(header_of "$m" holds | head -n1)"
      if [ -n "$holds" ]; then
        constraint="$(header_of "$m" constraint | head -n1)"
        hj="$(printf '{"checks": "%s", "constraint": "%s", "result": "%s", "distinct_states": %s}' \
          "$holds" "$constraint" "$(verdict "$work/${b}_holds.log")" "$(distinct_of "$work/${b}_holds.log")")"
      else
        hj="null"
      fi
      [ "$first" = 1 ] || printf ',\n'
      first=0
      printf '    {"id": "%s", "module": "%s", "defect": "%s", "target": "%s", "result": "%s", "trace_states": %s, "distinct_states": %s, "control": %s}' \
        "${b%%_*}" "$b" "$claim" "$target" "$r" "$(trace_of "$work/$b.log")" "$(distinct_of "$work/$b.log")" "$hj"
    done
    printf '\n  ],\n'
    caught=0 missed=""
    for m in $(mutant_files); do
      b="$(basename "$m" .tla)"
      target="$(header_of "$m" target | head -n1)"
      if [ "$(verdict "$work/$b.log")" = "VIOLATED $target" ]; then caught=$((caught + 1))
      else missed="$missed${missed:+, }\"${b%%_*}\""; fi
    done
    printf '  "mutants_caught": %s,\n  "mutants_missed": [%s],\n' "$caught" "$missed"
    printf '  "overall": "%s"\n' "$(overall_from_logs)"
    printf '}\n'
  } >"$out"
  echo "evidence  written to verification/evidence/$evidence_name"
}

command -v docker >/dev/null 2>&1 || { echo "docker is required" >&2; exit 1; }
mkdir -p "$work"
fetch_jar
case "$mode" in
  base) run_base ;;
  large) run_large ;;
  reach) run_reach ;;
  findings) run_findings ;;
  mutants) run_mutants ;;
  all) run_base; run_large; run_reach; run_findings; run_mutants; write_evidence
       [ "$(overall_from_logs)" = "PASS" ] || ok=0 ;;
  evidence) write_evidence; [ "$(overall_from_logs)" = "PASS" ] || ok=0 ;;
  *) echo "usage: $0 [tool|durable] [all|base|large|reach|findings|mutants|evidence]" >&2; exit 2 ;;
esac
if [ "$ok" = 1 ]; then echo "PASS"; else echo "FAIL"; exit 1; fi
