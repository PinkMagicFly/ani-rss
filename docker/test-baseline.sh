#!/usr/bin/env bash
# Work in the container's disposable filesystem. Never mount a deployment or a Docker socket.
set -euo pipefail
cd "$(dirname "$0")/.."
docker run --rm --pull=never --network=none \
  --mount "type=bind,src=${MAVEN_REPO:-$HOME/.m2/repository},dst=/repository,readonly" \
  --mount "type=bind,src=$PWD/pom.xml,dst=/workspace/pom.xml,readonly" \
  --mount "type=bind,src=$PWD/ani-rss-ui/pom.xml,dst=/workspace/ani-rss-ui/pom.xml,readonly" \
  --mount "type=bind,src=$PWD/ani-rss-application/pom.xml,dst=/workspace/ani-rss-application/pom.xml,readonly" \
  --mount "type=bind,src=$PWD/ani-rss-application/src,dst=/workspace/ani-rss-application/src,readonly" \
  --workdir /workspace "${MAVEN_IMAGE:-maven:3.9-eclipse-temurin-25-libatomic}" \
  mvn -B -o -Dmaven.repo.local=/repository -Dexec.skip=true -Dfrontend.skip=true \
    -pl ani-rss-application -am test
