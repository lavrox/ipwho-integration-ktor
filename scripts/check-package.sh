#!/usr/bin/env bash
# Publishes to the local Maven repository, then builds and starts the example app
# against it, as an application would. No calls to the API: every request here
# comes from 127.0.0.1, which is never looked up.
set -euo pipefail
cd "$(dirname "$0")/.."

./gradlew -q publishToMavenLocal
jar=build/libs/ipwho-ktor-0.1.0.jar
unzip -l "$jar" | grep 'com/lavrox/ipwho/ktor/IPWhoKt.class' >/dev/null
test -f build/libs/ipwho-ktor-0.1.0-sources.jar
test -f build/libs/ipwho-ktor-0.1.0-javadoc.jar

./gradlew -q -p example installDist

log=$(mktemp)
IPWHO_API_KEY=not-a-real-key PORT=38123 example/build/install/ipwho-ktor-example/bin/ipwho-ktor-example >"$log" 2>&1 &
server=$!
trap 'kill "$server" 2>/dev/null || true; cat "$log"; rm -f "$log"' EXIT

curl -sf --retry 30 --retry-connrefused --retry-delay 1 http://127.0.0.1:38123/ | tee /dev/stderr | grep 'error=no_public_ip' >/dev/null
curl -sf http://127.0.0.1:38123/shop | grep 'Shop open' >/dev/null
test "$(curl -s -o /dev/null -w '%{http_code}' http://127.0.0.1:38123/anz)" = 403
echo "package check passed"
