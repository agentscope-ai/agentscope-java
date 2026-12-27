#!/usr/bin/env bash
# Copyright 2024-2026 the original author or authors. Apache-2.0.
set -euo pipefail
cd "$(dirname "$0")/../deploy"
case "${1:-}" in
    init) exec bash ./init-env.sh --local "${SERVICE_VERSION:-2.1.0-dev}" "${IMAGE_REPOSITORY:-agentscope-managed}" ;;
    test)
        cd ..
        exec node --env-file=deploy/local/.env control-plane/console/scripts/native-recovery.mjs ;;
esac
exec docker compose -p "${COMPOSE_PROJECT_NAME:-agentscope-managed}" --env-file local/.env -f compose.yaml -f local/compose.yaml "$@"
