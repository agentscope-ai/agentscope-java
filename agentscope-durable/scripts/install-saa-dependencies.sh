#!/usr/bin/env bash
# Build the two upstream modules providing resumable tools until they ship on Maven Central.
set -euo pipefail

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT

install_saa_module() {
    local module=$1 commit=$2 checksum=$3
    shift 3
    curl -fsSL --retry 3 --proto '=https' \
        "https://codeload.github.com/spring-ai-alibaba/$module/tar.gz/$commit" \
        -o "$work/$module.tar.gz"
    (cd "$work" && printf '%s  %s.tar.gz\n' "$checksum" "$module" | shasum -a 256 -c -)
    tar -xzf "$work/$module.tar.gz" -C "$work"
    mvn -B -ntp -T1C -f "$work/$module-$commit/pom.xml" -Dmaven.test.skip=true "$@" install
}

install_saa_module graph-core 016fd6f7ae0a8a33cbc0b706ccddadf03cc12abf \
    a159151ef0eac81a216bd44d8a4593345450198f0fb03f25a975d6a4e7e9d5f0 "$@"
install_saa_module agent-framework 6c8b1d129b8c3af9ba58e0b975dec73d2f1416a3 \
    d810f58fde3c0d08c0188c389ac63daa62805d4ba9944d0305ce1cde8f60c58d \
    -Dgraph-core.version=2.1.0.2-SNAPSHOT "$@"
