#!/usr/bin/env bash
# Copyright 2024-2026 the original author or authors. Apache-2.0.
set -euo pipefail
base=$(cd "$(dirname "$0")/.." && pwd)
sdk_check="$base/tools/managed-sdk.py"
repo=$(cd "$base/../.." && pwd)
personal="$base/../personal-agent"
cd "$base"

build_clients() {
    pnpm run build
    pnpm --dir "$personal" run build
}

# Build the example with the framework from this checkout, without installing snapshots.
build_java() {
    (
        cd "$repo"
        modules=:managed-agents-platform,:managed-agents-common,:managed-agents-client,:managed-agents-gateway,:managed-agents-tool-worker,:managed-agents-agent-service
        mvn -B -ntp -T1C -Pmanaged-agents -pl "$modules" -am package -DskipTests -Dmaven.javadoc.skip=true
        python3 "$sdk_check" record
    )
    python3 "$sdk_check" built
}

case "${1:-}" in
    cli|acp)
        client=$1
        shift
        entry="$personal/$client/dist/index.js"
        if [[ -z "${AGENTSCOPE_URL:-}${SAA_URL:-}" && -f deploy/local/.env ]]; then
            port=$(sed -n 's/^GATEWAY_PORT=//p' deploy/local/.env)
            export AGENTSCOPE_URL="http://127.0.0.1:${GATEWAY_PORT:-${port:-18080}}"
        fi
        cd - >/dev/null
        exec node "$entry" "$@" ;;
    test-bundle)
        bundle=$(cd "${2:?Supply a running distribution directory}" && pwd)
        export SAA_TEST_BUNDLE="$bundle" SAA_TEST_JAVA_CP="$bundle/java/*"
        unset SAA_TEST_RESTART SAA_TEST_TEAM_FAULTS
        exec node --env-file="$bundle/local/.env" ../personal-agent/tests/e2e/personal-management.mjs --team-only ;;
    release)
        target=${2:?Specify a new distribution directory}
        [[ ! -e "$target" ]] || { echo 'Use a new output directory' >&2; exit 1; }
        "$base/tools/managed-native.sh" init
        "$base/tools/managed-native.sh" build
        node --test conformance/managed-contract.test.mjs
        "$base/tools/managed-native.sh" up -d --wait
        "$base/tools/managed-native.sh" sdk-info
        "$base/tools/managed-native.sh" test-clients
        "$base/tools/managed-native.sh" bundle "$target"
        python3 "$target/run.py" verify ;;
    test-outage)
        exec node --env-file=deploy/local/.env ../personal-agent/tests/e2e/control-outage.mjs ;;
    test-transfer)
        build_clients
        exec node --env-file=deploy/local/.env ../personal-agent/tests/e2e/personal-transfer.mjs ;;
    test-devices)
        exec node --env-file=deploy/local/.env ../personal-agent/tests/e2e/personal-management.mjs --devices-only ;;
    test-clients|test-management|test-sharing|test-tasks|test-team|test-delivery)
        mkdir -p .artifacts/ma-personal
        mvn -B -ntp -T1C -f "$repo/pom.xml" -Pmanaged-agents -pl :managed-agents-client compile dependency:build-classpath \
            -DincludeScope=runtime -Dmdep.outputFile="$PWD/.artifacts/ma-personal/managed-classpath.txt"
        env_file=deploy/local/.env
        if [[ "$1" == test-delivery ]]; then
            exec node --env-file="$env_file" ../personal-agent/tests/e2e/personal-management.mjs --delivery-only
        fi
        if [[ "$1" == test-team ]]; then
            exec node --env-file="$env_file" ../personal-agent/tests/e2e/personal-management.mjs --team-only
        fi
        if [[ "$1" == test-tasks ]]; then
            exec node --env-file="$env_file" ../personal-agent/tests/e2e/personal-management.mjs --tasks-only
        fi
        if [[ "$1" == test-sharing ]]; then
            exec node --env-file="$env_file" ../personal-agent/tests/e2e/personal-management.mjs --sharing-only
        fi
        if [[ "$1" == test-clients ]]; then
            node --env-file="$env_file" ../personal-agent/tests/e2e/personal-native.mjs
            node --env-file="$env_file" ../personal-agent/tests/e2e/personal-management.mjs --devices-only
            node --env-file="$env_file" ../personal-agent/tests/e2e/personal-management.mjs --sharing-only
            node --env-file="$env_file" ../personal-agent/tests/e2e/personal-management.mjs --tasks-only
            node --env-file="$env_file" ../personal-agent/tests/e2e/personal-management.mjs --team-only
            node --env-file="$env_file" ../personal-agent/tests/e2e/personal-management.mjs --delivery-only
        fi
        exec node --env-file="$env_file" ../personal-agent/tests/e2e/personal-management.mjs ;;
    clients)
        build_clients
        exec scripts/build-local-images.sh control-plane ;;
    bundle)
        exec python3 "$base/tools/managed-release.py" bundle "${2:?Specify a new distribution directory}" ;;
    sdk-info)
        exec python3 "$sdk_check" running ;;
    sdk|java) build_java ;;
    build)
        build_clients
        build_java
        exec scripts/build-local-images.sh ;;
    *) exec scripts/native-local.sh "$@" ;;
esac
