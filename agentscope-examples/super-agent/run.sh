#!/usr/bin/env bash
set -euo pipefail
example_dir="$(cd "$(dirname "$0")" && pwd)"
repo_dir="$(cd "$example_dir/../.." && pwd)"
usage() {
  echo "Usage: $0 [--steer | --late] [data-directory] or $0 --manual data-directory" >&2
  exit 2
}
phases=(dispatch resume)
case "${1:-}" in
  --steer) phases=(steer resume); shift ;;
  --late) phases=(draft finance); shift ;;
  --manual) phases=(draft jobs); shift; [[ $# -eq 1 ]] || usage ;;
  --*) usage ;;
esac
[[ $# -le 1 ]] || usage
if [[ $# -eq 1 ]]; then
  mkdir -p "$1"
  data_dir="$(cd "$1" && pwd)"
else
  data_dir="$(mktemp -d)"
  trap 'rm -rf "$data_dir"' EXIT
fi
maven_args=()
if [[ -n "${DURABLE_MAVEN_REPOSITORY:-}" ]]; then
  maven_args+=("-Dmaven.repo.local=$DURABLE_MAVEN_REPOSITORY")
fi
cd "$repo_dir"
mvn -B -ntp -T1C "${maven_args[@]}" \
  -pl :agentscope-durable-example-super-agent -am package -DskipTests -Djacoco.skip=true
for phase in "${phases[@]}"; do
  java -jar "$example_dir/target/agentscope-durable-example-super-agent.jar" \
    "--durable.super-agent.data-directory=$data_dir" "--durable.super-agent.phase=$phase"
done
