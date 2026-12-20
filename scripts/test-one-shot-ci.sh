#!/usr/bin/env bash
set -euo pipefail

mode=${1:-}
variant=${2:-}
case "$mode:$variant" in
    jvm:minimal|jvm:sync-queue|native:minimal|native:sync-queue) ;;
    *) echo "Usage: $0 {jvm|native} {minimal|sync-queue}" >&2; exit 2 ;;
esac

recipe="recipes/one-shot-local-$mode.yaml"
evidence=".gradle/one-shot-ci/$mode/$variant"
results=platform/modules/offload/build/test-results/oneShotE2e
diagnostics=platform/modules/offload/build/test-diagnostics
rm -rf "$evidence" "$results" "$diagnostics"
mkdir -p "$evidence"
collect_evidence() {
    for directory in "$results" "$diagnostics"; do
        if [[ -d "$directory" ]]; then cp -R "$directory" "$evidence/"; fi
    done
    return 0
}
trap collect_evidence EXIT

if [[ "$variant" == sync-queue ]]; then
    generated="$evidence/one-shot-local-$mode-sync-queue.yaml"
    python3 - "$recipe" "$generated" "$mode" <<'PYTHON'
import re
import sys
from pathlib import Path

source, destination, mode = sys.argv[1:]
recipe = Path(source).read_text()
name = f"one-shot-local-{mode}"
recipe, names = re.subn(rf"^name: {name}$", f"name: {name}-sync-queue", recipe, flags=re.MULTILINE)
recipe, selections = re.subn(r"^(  modules: \[[^\]\n]+)\]$", r"\1, sync-queue]", recipe, flags=re.MULTILINE)
if names != 1 or selections != 1 or recipe.count("sync-queue]") != 1 or recipe.count(", sync-queue") != 1:
    raise SystemExit(f"Cannot derive the sync-queue recipe from {source}")
Path(destination).write_text(recipe)
PYTHON
    recipe="$generated"
fi

options=(-Precipe="$recipe" -PnanofaasRole=java)
if [[ "$mode" == native ]]; then
    ./gradlew :control-plane:nativeCompile "${options[@]}" -PnativeParallelism=2 -PnativeBuildMemory=4g
    binary="$PWD/platform/control-plane/app/build/native/nativeCompile/control-plane"
    scripts/assert-native-executable.sh "$binary"
    options+=(-DoneShot.controlPlaneBinary="$binary")
fi
./gradlew :control-plane-modules:offload:oneShotE2e "${options[@]}" \
    -DoneShot.queueVariant="$variant"

python3 - "$results" <<'PYTHON'
import sys
from pathlib import Path
from xml.etree import ElementTree

report = next(Path(sys.argv[1]).glob("TEST-*OneShotLocalClusterE2eTest.xml"), None)
if report is None:
    raise SystemExit("Missing OneShotLocalClusterE2eTest results")
cases = ElementTree.parse(report).findall("./testcase")
required = {
    "qualifiedAutomaticWindowsAreContiguousAndRejectGridChange()",
    "fullAuctionReadinessRoutingAndFaultedNextEpoch()",
}
# Gradle may include output elements for a successful test case.
passed = {
    case.attrib["name"] for case in cases
    if all(case.find(outcome) is None for outcome in ("skipped", "failure", "error"))
}
if not required <= passed:
    raise SystemExit(f"Missing successful one-shot tests: {sorted(required - passed)}")
PYTHON
