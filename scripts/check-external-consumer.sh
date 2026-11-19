#!/usr/bin/env bash
set -euo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
fixture="${repo_root}/scripts/external-consumer"
"${repo_root}/scripts/check-version-consistency.sh"
smoke_dir="$(mktemp -d)"
evidence_dir="${M0_EVIDENCE_DIR:-$(mktemp -d)}"
mkdir -p "$evidence_dir"
evidence_dir="$(cd "$evidence_dir" && pwd)"
compose=(docker compose -p "ycr-boot41-m0-$$" -f "$fixture/compose.yml")
app_pid=""
cleanup() {
  if [[ -n "$app_pid" ]]; then
    kill "$app_pid" 2>/dev/null || true
    wait "$app_pid" 2>/dev/null || true
  fi
  "${compose[@]}" down --volumes
  rm -rf "$smoke_dir"
}
trap cleanup EXIT
echo "M0 evidence: $evidence_dir"

services=(mysql redis)
if [[ -z "${M0_S3_ENDPOINT:-}" ]]; then
  services+=(s3)
  export M0_S3_BUCKET=ycr-m0-fixture
  export M0_S3_ACCESS_KEY=test
  export M0_S3_SECRET_KEY=test
  export M0_CREATE_S3_BUCKET=true
else
  : "${M0_S3_BUCKET:?Set the name of an existing private test bucket}"
  : "${M0_S3_ACCESS_KEY:?Inject credentials scoped to the test bucket}"
  : "${M0_S3_SECRET_KEY:?Inject credentials scoped to the test bucket}"
  export M0_CREATE_S3_BUCKET=false
fi

"${compose[@]}" up -d --wait --wait-timeout 180 "${services[@]}"
export M0_MYSQL_URL="jdbc:mysql://$("${compose[@]}" port mysql 3306)/m0?connectionTimeZone=UTC"
export M0_REDIS_URL="redis://$("${compose[@]}" port redis 6379)"
if [[ "$M0_CREATE_S3_BUCKET" == true ]]; then
  export M0_S3_ENDPOINT="http://$("${compose[@]}" port s3 4566)"
fi
export YCR_REDIS_INTEGRATION_TESTS=true
export YCR_TEST_REDIS_ADDRESS="$M0_REDIS_URL"

(
  cd "$repo_root"
  mvn -B -ntp "$@" clean install | tee "$evidence_dir/reactor.log"
)
cp -R "$fixture/pom.xml" "$fixture/src" "$smoke_dir/"
cd "$smoke_dir"
mvn -B -ntp "$@" clean verify | tee "$evidence_dir/consumer.log"
mvn -B -ntp "$@" org.apache.maven.plugins:maven-dependency-plugin:3.8.1:tree \
  -Dscope=runtime -DoutputFile="$evidence_dir/runtime-dependencies.txt"
mvn -B -ntp "$@" org.apache.maven.plugins:maven-enforcer-plugin:3.5.0:enforce \
  -Drules=dependencyConvergence | tee "$evidence_dir/convergence.log"

test -s "$evidence_dir/runtime-dependencies.txt"
boot_version="$(sed -n 's:.*<spring-boot.version>\([^<]*\)</spring-boot.version>.*:\1:p' "$repo_root/build/ycr-dependencies/pom.xml")"
jackson_version="$(sed -n 's:.*<jackson.version>\([^<]*\)</jackson.version>.*:\1:p' "$repo_root/build/ycr-dependencies/pom.xml")"
if ! grep -Fq "org.springframework.boot:spring-boot:jar:$boot_version:" "$evidence_dir/runtime-dependencies.txt" ||
   ! grep -Fq "tools.jackson.core:jackson-databind:jar:$jackson_version:" "$evidence_dir/runtime-dependencies.txt"; then
  echo "M0 runtime Spring Boot or Jackson version mismatch."
  exit 1
fi
if grep -Eq 'org\.springframework\.boot:[^:]+:jar:3\.|org\.springframework\.security:|spring-boot3-starter|ycr-starter-(crud|business|sdk|ddd(-|:))' \
    "$evidence_dir/runtime-dependencies.txt"; then
  echo "M0 runtime dependency boundary failed."
  exit 1
fi

"${JAVA_HOME:+$JAVA_HOME/bin/}java" -jar target/ycr-external-consumer-0.1.0-SNAPSHOT.jar \
  --server.port=0 --server.address=127.0.0.1 >"$evidence_dir/jar.log" 2>&1 &
app_pid=$!
for attempt in $(seq 1 45); do
  port="$(sed -nE 's/.*Tomcat started on port ([0-9]+).*/\1/p' "$evidence_dir/jar.log" | tail -1)"
  if [[ -n "$port" ]] && curl -fs --max-time 3 "http://127.0.0.1:$port/actuator/health" \
      >"$evidence_dir/jar-health.json" && grep -Eq '"status"[[:space:]]*:[[:space:]]*"UP"' "$evidence_dir/jar-health.json"; then
    echo "M0 packaged JAR health UP."
    exit 0
  fi
  if ! kill -0 "$app_pid" 2>/dev/null; then
    break
  fi
  sleep 1
done
echo "M0 packaged JAR failed to reach health UP. See $evidence_dir/jar.log."
exit 1
