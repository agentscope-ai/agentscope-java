#!/usr/bin/env bash
set -euo pipefail
durable_root="$(cd "$(dirname "$0")/../../../.." && pwd)"
durable_tmp="$(mktemp -d)"
trap 'rm -rf "$durable_tmp"' EXIT
cd "$durable_root"
durable_maven_args=()
if [[ -n "${DURABLE_MAVEN_REPOSITORY:-}" ]]; then
  durable_maven_args+=("-Dmaven.repo.local=$DURABLE_MAVEN_REPOSITORY")
fi
mvn -B -ntp -T1C "${durable_maven_args[@]}" -pl :agentscope-durable-example-quickstart -am package \
  -DskipTests -Djacoco.skip=true
durable_jar="$durable_root/agentscope-examples/durable/integrated/quickstart/target/agentscope-durable-example-quickstart.jar"
run_quickstart() {
  java -jar "$durable_jar" --durable.quickstart.data-directory="$durable_tmp/backend" "$@"
}

mkdir -p "$durable_tmp/backend/workspace"
echo 'You are a concise local assistant.' > "$durable_tmp/backend/workspace/AGENTS.md"
run_quickstart --durable.quickstart.start-runtime=false | tee "$durable_tmp/queued.log"
grep -q 'status=QUEUED.*modelInvocations=0' "$durable_tmp/queued.log"
turn_id="$(sed -n 's/.*turn=\([^ ]*\).*/\1/p' "$durable_tmp/queued.log")"
test -n "$turn_id"

run_quickstart --durable.quickstart.turn-id="$turn_id" | tee "$durable_tmp/recovered.log"
grep -F "turn=$turn_id status=SUCCEEDED" "$durable_tmp/recovered.log" | grep -q 'modelInvocations=1'
grep -Fxq 'answer=Durable hello' "$durable_tmp/recovered.log"

run_quickstart --durable.quickstart.turn-id="$turn_id" | tee "$durable_tmp/reopened.log"
grep -F "turn=$turn_id status=SUCCEEDED" "$durable_tmp/reopened.log" | grep -q 'modelInvocations=0'
grep -Fxq 'answer=Durable hello' "$durable_tmp/reopened.log"
echo 'Recovered the queued Turn and reopened its saved answer. The model ran once.'
