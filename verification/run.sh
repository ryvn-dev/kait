#!/usr/bin/env bash
# Model-checks the tool operation design with TLC inside a container.
# TLC is never a build dependency: this script downloads a pinned
# tla2tools.jar, checks its SHA-256 and runs it in eclipse-temurin:21-jdk.
#
# Usage: verification/run.sh [all|base|large|reach|findings|mutants]
#   base      the model against every property; must find no violation
#   large     the same at the larger bounds of ToolOperationLarge.cfg
#   reach     each of the twelve states and the happy path must be reachable
#   findings  known counterexamples against the design; reported, never hidden
#   mutants   each mutant must make TLC report a violation of its target
#   all       all of the above, then writes evidence/tool-operation.json
#   evidence  rewrites evidence/tool-operation.json from the last run's logs
#
# Prints PASS only if the base run finds no violation, the happy path and
# every state are reached, and every mutant is caught.
set -euo pipefail

TLA_VERSION="v1.8.0"
TLA_SHA256="b6cd3c359d6b9f5ee8af6699fb8e0e87606cbbff644954fbe79fd8f4b68da6f7"
TLA_URL="https://github.com/tlaplus/tlaplus/releases/download/${TLA_VERSION}/tla2tools.jar"
IMAGE="eclipse-temurin:21-jdk"

here="$(cd "$(dirname "$0")" && pwd)"
jar="$here/tools/tla2tools.jar"
work="$here/.work"
base_cfg="$here/tla/ToolOperation.cfg"
model="$here/tla/ToolOperation.tla"
mode="${1:-all}"
ok=1

REACH="NoHappyPath Never_Proposed Never_Denied Never_AwaitingApproval Never_Rejected
Never_Expired Never_Authorized Never_Substituted Never_Executing Never_Confirmed
Never_Failed Never_Unknown Never_Cancelled"
FINDINGS="F1_NoEffectAfterUnknown"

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
  start="$(date +%s)"
  docker run --rm -v "$here":/v -w /v/tla "$IMAGE" \
    java -XX:+UseParallelGC -DTLA-Library=/v/tla -cp /v/tools/tla2tools.jar tlc2.TLC \
      -workers auto -noGenerateSpecTE -metadir /tmp/tlc-states \
      -config "/v/$1" "/v/$2" >"$3" 2>&1 || rc=$?
  end="$(date +%s)"
  echo "$rc $((end - start))" >"$3.meta"
}

# def_at <line> <module>: the top-level definition that contains the line
def_at() {
  local f="$here/tla/$2.tla"
  [ -f "$f" ] || f="$here/tla/mutants/$2.tla"
  [ -f "$f" ] || f="$here/tla/proposals/$2.tla"
  awk -v n="$1" 'NR > n { exit } /^[A-Za-z][A-Za-z0-9_]*(\(.*\))? *==/ { d = $1 } END { print d }' "$f"
}

# PASS, VIOLATED <name>, or ERROR. TLC names a violated property, or, for one
# conjunct of a conjoined property, gives its line; the line is mapped back.
verdict() {
  local name at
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
distinct_of() { sed -n -E 's/.* ([0-9,]+) distinct states found.*/\1/p' "$1" | tail -n1 | num; }
generated_of() { sed -n -E 's/^([0-9,]+) states generated.*/\1/p' "$1" | tail -n1 | num; }
depth_of() { sed -n -E 's/^The depth of the complete state graph search is ([0-9]+).*/\1/p' "$1" | tail -n1; }
tlc_time_of() { sed -n -E 's/^Finished in (.*) at .*/\1/p' "$1" | tail -n1; }
wall_of() { cut -d' ' -f2 "$1.meta"; }
trace_of() { grep -c '^State [0-9]*:' "$1" || true; }

kind_of() {
  case "$1" in
    TypeOK|P5_*|P6_*|P7_*|Never_*|NoHappyPath) echo INVARIANT ;;
    *) echo PROPERTY ;;
  esac
}

# make_cfg <out> <checks> [override ...]: the base bounds, the named checks
make_cfg() {
  local out="$1" checks="$2" c
  shift 2
  {
    awk '/^SPECIFICATION/ { exit } { print }' "$base_cfg"
    for o in "$@"; do printf '    %s\n' "$o"; done
    printf '\nSPECIFICATION Spec\nCHECK_DEADLOCK FALSE\n'
    for c in $checks; do printf '%s %s\n' "$(kind_of "$c")" "$c"; done
  } >"$out"
}

header_of() { sed -n -E "s/^\\\\\\* $2: *(.*)\$/\\1/p" "$1"; }

run_base() {
  tlc tla/ToolOperation.cfg tla/ToolOperation.tla "$work/base.log"
  local r
  r="$(verdict "$work/base.log")"
  printf 'base      %-8s %s distinct states, %s generated, depth %s, TLC %s, wall %ss\n' \
    "$r" "$(distinct_of "$work/base.log")" "$(generated_of "$work/base.log")" \
    "$(depth_of "$work/base.log")" "$(tlc_time_of "$work/base.log")" "$(wall_of "$work/base.log")"
  [ "$r" = "PASS" ] || { ok=0; grep -m3 '^Error' "$work/base.log" || true; }
}

run_large() {
  tlc tla/ToolOperationLarge.cfg tla/ToolOperation.tla "$work/large.log"
  local r
  r="$(verdict "$work/large.log")"
  printf 'large     %-8s %s distinct states, %s generated, depth %s, TLC %s, wall %ss\n' \
    "$r" "$(distinct_of "$work/large.log")" "$(generated_of "$work/large.log")" \
    "$(depth_of "$work/large.log")" "$(tlc_time_of "$work/large.log")" "$(wall_of "$work/large.log")"
  [ "$r" = "PASS" ] || { ok=0; grep -m3 '^Error' "$work/large.log" || true; }
}

run_reach() {
  local n r
  for n in $REACH; do
    make_cfg "$work/$n.cfg" "$n"
    tlc ".work/$n.cfg" tla/ToolOperation.tla "$work/$n.log"
    r="$(verdict "$work/$n.log")"
    if [ "$r" = "VIOLATED $n" ]; then
      printf 'reach     %-24s reached, trace of %s states\n' "${n#Never_}" "$(trace_of "$work/$n.log")"
    else
      printf 'reach     %-24s NOT REACHED (%s)\n' "${n#Never_}" "$r"; ok=0
    fi
  done
}

run_findings() {
  local n r
  for n in $FINDINGS; do
    make_cfg "$work/$n.cfg" "$n"
    tlc ".work/$n.cfg" tla/ToolOperation.tla "$work/$n.log"
    r="$(verdict "$work/$n.log")"
    if [ "$r" = "VIOLATED $n" ]; then
      printf 'finding   %-24s counterexample against the design, trace of %s states\n' "$n" "$(trace_of "$work/$n.log")"
    else
      printf 'finding   %-24s no longer reproduced (%s)\n' "$n" "$r"
    fi
  done
}

# A proposal is a marked change to the design, not the design. It is checked
# against the findings and the properties; its result does not change PASS.
run_proposals() {
  local m b line
  local -a overrides
  for m in "$here"/tla/proposals/*.tla; do
    [ -f "$m" ] || continue
    b="$(basename "$m" .tla)"
    overrides=()
    while IFS= read -r line; do overrides+=("$line"); done < <(header_of "$m" override)
    make_cfg "$work/proposal_$b.cfg" "$(header_of "$m" checks | head -n1)" ${overrides[@]+"${overrides[@]}"}
    tlc ".work/proposal_$b.cfg" "tla/proposals/$b.tla" "$work/proposal_$b.log"
    printf 'proposal  %-24s %s, %s distinct states, TLC %s\n' "$b" "$(verdict "$work/proposal_$b.log")" \
      "$(distinct_of "$work/proposal_$b.log")" "$(tlc_time_of "$work/proposal_$b.log")"
  done
}

run_mutants() {
  local m b target r line
  local -a overrides
  for m in "$here"/tla/mutants/M*.tla; do
    b="$(basename "$m" .tla)"
    target="$(header_of "$m" target | head -n1)"
    overrides=()
    while IFS= read -r line; do overrides+=("$line"); done < <(header_of "$m" override)
    make_cfg "$work/$b.cfg" "$target" ${overrides[@]+"${overrides[@]}"}
    tlc ".work/$b.cfg" "tla/mutants/$b.tla" "$work/$b.log"
    r="$(verdict "$work/$b.log")"
    if [ "$r" = "VIOLATED $target" ]; then
      printf 'mutant    %-36s caught by %s, trace of %s states\n' "$b" "$target" "$(trace_of "$work/$b.log")"
    else
      printf 'mutant    %-36s MISSED by %s (%s, %s distinct states)\n' "$b" "$target" "$r" "$(distinct_of "$work/$b.log")"
      ok=0
    fi
  done
}

json_str() { sed -e 's/\\/\\\\/g' -e 's/"/\\"/g'; }

# bounds_json <cfg>: the constants of a configuration as a JSON object
bounds_json() {
  local first=1 line
  printf '{'
  while IFS= read -r line; do
    [ "$first" = 1 ] || printf ', '
    first=0
    printf '"%s": "%s"' "$(printf '%s' "$line" | sed -E 's/^ *([A-Za-z]+) = .*/\1/')" \
      "$(printf '%s' "$line" | sed -E 's/^ *[A-Za-z]+ = (.*)$/\1/' | json_str)"
  done < <(awk '/^CONSTANTS/ { on = 1; next } /^SPECIFICATION/ { on = 0 } on && / = / { print }' "$1" | grep -v -E '^ *No[A-Za-z]+ = ')
  printf '}'
}

# run_json <log> <cfg>: one model-checking run as a JSON object
run_json() {
  printf '{"config": "verification/tla/%s", "bounds": %s, "result": "%s", "distinct_states": %s, "states_generated": %s, "depth": %s, "tlc_time": "%s", "wall_seconds": %s, "checks": "TypeOK, P1 to P7, TransitionsFollowTable"}' \
    "$(basename "$2")" "$(bounds_json "$2")" "$(verdict "$1")" "$(distinct_of "$1")" "$(generated_of "$1")" \
    "$(depth_of "$1")" "$(tlc_time_of "$1")" "$(wall_of "$1")"
}

# PASS or FAIL, recomputed from the logs of the last run
overall_from_logs() {
  local n m b target
  [ "$(verdict "$work/base.log")" = "PASS" ] || { echo FAIL; return; }
  [ "$(verdict "$work/large.log")" = "PASS" ] || { echo FAIL; return; }
  for n in $REACH; do
    [ "$(verdict "$work/$n.log")" = "VIOLATED $n" ] || { echo FAIL; return; }
  done
  for m in "$here"/tla/mutants/M*.tla; do
    b="$(basename "$m" .tla)"
    target="$(header_of "$m" target | head -n1)"
    [ "$(verdict "$work/$b.log")" = "VIOLATED $target" ] || { echo FAIL; return; }
  done
  echo PASS
}

write_evidence() {
  local out="$here/evidence/tool-operation.json" commit modified tlcv first n r m b target claim id
  mkdir -p "$here/evidence"
  commit="$(git -C "$here" log -1 --format=%H -- tla 2>/dev/null || true)"
  [ -n "$commit" ] || commit="uncommitted"
  if git -C "$here" diff --quiet HEAD -- tla 2>/dev/null \
     && [ -z "$(git -C "$here" ls-files --others --exclude-standard -- tla 2>/dev/null)" ]; then
    modified=false
  else
    modified=true
  fi
  tlcv="$(sed -n -E 's/^TLC2 Version (.*)$/\1/p' "$work/base.log" | head -n1)"
  {
    printf '{\n'
    printf '  "subject": "Managed tool operation lifecycle with human approval, 0.2 target design",\n'
    printf '  "evidence_label": "Model-checked within the stated bounds, against a model of the design; not yet tied to the implementation",\n'
    printf '  "implementation_conformance": "none yet",\n'
    printf '  "date": "%s",\n' "$(date -u -r "$work/base.log" +%Y-%m-%dT%H:%M:%SZ 2>/dev/null || date -u +%Y-%m-%dT%H:%M:%SZ)"
    printf '  "model": {"files": ["verification/tla/ToolOperation.tla", "verification/tla/ToolOperation.cfg", "verification/tla/ToolOperationLarge.cfg", "verification/tla/mutants/", "verification/tla/proposals/"], "commit": "%s", "modified_since_commit": %s},\n' "$commit" "$modified"
    printf '  "tool": {"name": "TLC", "version": "%s", "release": "%s", "jar": "tla2tools.jar", "sha256": "%s", "image": "%s"},\n' "$tlcv" "$TLA_VERSION" "$TLA_SHA256" "$IMAGE"
    printf '  "bounds_note": "reachability, findings, proposals and mutants use the base_run bounds",\n'
    printf '  "base_run": %s,\n' "$(run_json "$work/base.log" "$base_cfg")"
    printf '  "large_run": %s,\n' "$(run_json "$work/large.log" "$here/tla/ToolOperationLarge.cfg")"
    printf '  "properties": [\n'
    first=1
    while IFS= read -r line; do
      id="${line%%:*}"
      claim="$(printf '%s' "${line#*: }" | json_str)"
      n="$(grep -o -E "^${id}_[A-Za-z]+ ==" "$model" | head -n1 | cut -d' ' -f1)"
      if [ "$(verdict "$work/base.log")" = "PASS" ] && [ "$(verdict "$work/large.log")" = "PASS" ]; then
        r="no violation within the bounds"
      else
        r="see base_run and large_run"
      fi
      if [ "${id#F}" != "$id" ]; then
        if [ "$(verdict "$work/$n.log")" = "VIOLATED $n" ]; then r="violated by the design (finding)"; else r="no violation within the bounds"; fi
      fi
      caught=""
      for m in "$here"/tla/mutants/M*.tla; do
        b="$(basename "$m" .tla)"
        target="$(header_of "$m" target | head -n1)"
        if [ "$target" = "$n" ] && [ "$(verdict "$work/$b.log")" = "VIOLATED $target" ]; then
          caught="$caught${caught:+, }\"${b%%_*}\""
        fi
      done
      [ "$first" = 1 ] || printf ',\n'
      first=0
      printf '    {"id": "%s", "name": "%s", "claim": "%s", "result": "%s", "mutants_caught": [%s]}' "$id" "$n" "$claim" "$r" "$caught"
    done < <(sed -n -E 's/^\(\* ((P|F)[0-9]): (.*) \*\)$/\1: \3/p' "$model")
    n="TransitionsFollowTable"
    if [ "$(verdict "$work/base.log")" = "PASS" ] && [ "$(verdict "$work/large.log")" = "PASS" ]; then
      r="no violation within the bounds"
    else
      r="see base_run and large_run"
    fi
    claim="$(sed -n -E 's/^\(\* (Every change of an operation.*) \*\)$/\1/p' "$model" | head -n1 | json_str)"
    caught=""
    for m in "$here"/tla/mutants/M*.tla; do
      b="$(basename "$m" .tla)"
      target="$(header_of "$m" target | head -n1)"
      if [ "$target" = "$n" ] && [ "$(verdict "$work/$b.log")" = "VIOLATED $target" ]; then
        caught="$caught${caught:+, }\"${b%%_*}\""
      fi
    done
    printf ',\n    {"id": "Table", "name": "%s", "claim": "%s", "result": "%s", "mutants_caught": [%s]}' "$n" "$claim" "$r" "$caught"
    printf '\n  ],\n'
    printf '  "reachability": ['
    first=1
    for n in $REACH; do
      [ "$first" = 1 ] || printf ', '
      first=0
      if [ "$(verdict "$work/$n.log")" = "VIOLATED $n" ]; then r="reached"; else r="not reached"; fi
      b="${n#Never_}"
      [ "$b" != "NoHappyPath" ] || b="HappyPath"
      printf '{"target": "%s", "result": "%s", "trace_states": %s}' "$b" "$r" "$(trace_of "$work/$n.log")"
    done
    printf '],\n'
    printf '  "findings": ['
    first=1
    for n in $FINDINGS; do
      [ "$first" = 1 ] || printf ', '
      first=0
      if [ "$(verdict "$work/$n.log")" = "VIOLATED $n" ]; then r="counterexample against the design"; else r="not reproduced"; fi
      printf '{"id": "%s", "property": "%s", "result": "%s", "trace_states": %s}' "${n%%_*}" "$n" "$r" "$(trace_of "$work/$n.log")"
    done
    printf '],\n'
    printf '  "proposals": ['
    first=1
    for m in "$here"/tla/proposals/*.tla; do
      [ -f "$m" ] || continue
      b="$(basename "$m" .tla)"
      [ "$first" = 1 ] || printf ', '
      first=0
      printf '{"module": "%s", "status": "proposed change, not the design", "checks": "%s", "result": "%s", "distinct_states": %s}' \
        "$b" "$(header_of "$m" checks | head -n1)" "$(verdict "$work/proposal_$b.log")" "$(distinct_of "$work/proposal_$b.log")"
    done
    printf '],\n'
    printf '  "mutants": [\n'
    first=1
    for m in "$here"/tla/mutants/M*.tla; do
      b="$(basename "$m" .tla)"
      target="$(header_of "$m" target | head -n1)"
      claim="$(header_of "$m" mutant | head -n1 | json_str)"
      if [ "$(verdict "$work/$b.log")" = "VIOLATED $target" ]; then r="caught"; else r="missed"; fi
      [ "$first" = 1 ] || printf ',\n'
      first=0
      printf '    {"id": "%s", "module": "%s", "defect": "%s", "target": "%s", "result": "%s", "trace_states": %s, "distinct_states": %s}' \
        "${b%%_*}" "$b" "$claim" "$target" "$r" "$(trace_of "$work/$b.log")" "$(distinct_of "$work/$b.log")"
    done
    printf '\n  ],\n'
    caught=0 missed=""
    for m in "$here"/tla/mutants/M*.tla; do
      b="$(basename "$m" .tla)"
      target="$(header_of "$m" target | head -n1)"
      if [ "$(verdict "$work/$b.log")" = "VIOLATED $target" ]; then caught=$((caught + 1))
      else missed="$missed${missed:+, }\"${b%%_*}\""; fi
    done
    printf '  "mutants_caught": %s,\n  "mutants_missed": [%s],\n' "$caught" "$missed"
    printf '  "overall": "%s"\n' "$(overall_from_logs)"
    printf '}\n'
  } >"$out"
  echo "evidence  written to verification/evidence/tool-operation.json"
}

command -v docker >/dev/null 2>&1 || { echo "docker is required" >&2; exit 1; }
mkdir -p "$work"
fetch_jar
case "$mode" in
  base) run_base ;;
  large) run_large ;;
  reach) run_reach ;;
  findings) run_findings; run_proposals ;;
  mutants) run_mutants ;;
  all) run_base; run_large; run_reach; run_findings; run_proposals; run_mutants; write_evidence ;;
  evidence) write_evidence; [ "$(overall_from_logs)" = "PASS" ] || ok=0 ;;
  *) echo "usage: $0 [all|base|large|reach|findings|mutants|evidence]" >&2; exit 2 ;;
esac
if [ "$ok" = 1 ]; then echo "PASS"; else echo "FAIL"; exit 1; fi
