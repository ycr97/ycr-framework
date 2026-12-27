#!/usr/bin/env bash
set -euo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
fixture="${repo_root}/scripts/external-consumer"
"${repo_root}/scripts/check-version-consistency.sh"

revision="$(sed -n 's/^-Drevision=//p' "$repo_root/.mvn/maven.config")"
boot_version="$(sed -n 's:.*<spring-boot.version>\([^<]*\)</spring-boot.version>.*:\1:p' "$repo_root/build/ycr-platform-bom/pom.xml")"
jackson_version="$(sed -n 's:.*<jackson.version>\([^<]*\)</jackson.version>.*:\1:p' "$repo_root/build/ycr-platform-bom/pom.xml")"
if [[ -z "$revision" || -z "$boot_version" || -z "$jackson_version" ]]; then
  echo "Failed to resolve revision / spring-boot.version / jackson.version from repo POMs." >&2
  exit 1
fi

smoke_dir="$(mktemp -d)"
evidence_dir="${M0_EVIDENCE_DIR:-$(mktemp -d)}"
remote_repo_dir=""
mkdir -p "$evidence_dir"
evidence_dir="$(cd "$evidence_dir" && pwd)"
compose=(docker compose -p "ycr-boot41-consumer-$$" -f "$fixture/compose.yml")
app_pid=""

preserve_consumer_reports() {
  if [[ -d "$smoke_dir/target/surefire-reports" ]]; then
    mkdir -p "$evidence_dir/surefire-reports"
    cp -pf "$smoke_dir/target/surefire-reports/"*.xml "$evidence_dir/surefire-reports/" 2>/dev/null || true
    cp -pf "$smoke_dir/target/surefire-reports/"*.txt "$evidence_dir/surefire-reports/" 2>/dev/null || true
  fi
}

cleanup() {
  preserve_consumer_reports
  if [[ -n "$app_pid" ]]; then
    kill "$app_pid" 2>/dev/null || true
    wait "$app_pid" 2>/dev/null || true
  fi
  "${compose[@]}" down --volumes >/dev/null 2>&1 || true
  rm -rf "$smoke_dir"
  if [[ -n "$remote_repo_dir" ]]; then
    rm -rf "$remote_repo_dir"
  fi
}
trap cleanup EXIT

consumer_mode="local-snapshot"
if [[ "${YCR_CONSUMER_REMOTE_ONLY:-false}" == "true" ]]; then
  consumer_mode="remote-release-only"
fi
echo "External consumer evidence: $evidence_dir (ycr.version=$revision, mode=$consumer_mode)"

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

mvn_args=("$@")
if [[ "${YCR_CONSUMER_REMOTE_ONLY:-false}" == "true" ]]; then
  remote_repo_dir="$(mktemp -d)"
  mvn_args+=("-Dmaven.repo.local=$remote_repo_dir")
  attempts="${YCR_CONSUMER_ATTEMPTS:-1}"
else
  if [[ "${YCR_CONSUMER_SKIP_REACTOR_INSTALL:-false}" != "true" ]]; then
    (
      cd "$repo_root"
      mvn -B -ntp "${mvn_args[@]}" clean install | tee "$evidence_dir/reactor.log"
    )
  fi
  attempts=1
fi

cp -R "$fixture/pom.xml" "$fixture/src" "$smoke_dir/"
cd "$smoke_dir"

verified=false
consumer_start_epoch=""
for attempt in $(seq 1 "$attempts"); do
  rm -rf "$smoke_dir/target/surefire-reports"
  consumer_start_epoch="$(date +%s)"
  if mvn -B -ntp "${mvn_args[@]}" "-Dycr.version=$revision" "-Dboot.version=$boot_version" clean verify | tee "$evidence_dir/consumer.log"; then
    verified=true
    break
  fi
  preserve_consumer_reports
  if [[ "$attempt" -lt "$attempts" ]]; then
    echo "Consumer verify attempt $attempt/$attempts failed; retrying in 15s..."
    sleep 15
  fi
done
if [[ "$verified" != "true" ]]; then
  echo "External consumer verification failed after $attempts attempt(s)." >&2
  exit 1
fi

preserve_consumer_reports
"${repo_root}/scripts/verify-surefire-reports.sh" \
  --context "external-consumer" \
  --min-mtime "${consumer_start_epoch}" \
  "${evidence_dir}/surefire-reports/TEST-com.ycr.m0.ConsumerIntegrationTest.xml:com.ycr.m0.ConsumerIntegrationTest:6" \
  "${evidence_dir}/surefire-reports/TEST-com.ycr.m0.WechatSdkTest.xml:com.ycr.m0.WechatSdkTest:3" \
  | tee "${evidence_dir}/surefire-summary.txt"

mvn -B -ntp "${mvn_args[@]}" "-Dycr.version=$revision" "-Dboot.version=$boot_version" \
  org.apache.maven.plugins:maven-dependency-plugin:3.8.1:tree \
  -Dscope=runtime -DoutputFile="$evidence_dir/runtime-dependencies.txt"
mvn -B -ntp "${mvn_args[@]}" "-Dycr.version=$revision" "-Dboot.version=$boot_version" \
  org.apache.maven.plugins:maven-enforcer-plugin:3.5.0:enforce \
  -Denforcer.rules=dependencyConvergence | tee "$evidence_dir/convergence.log"

test -s "$evidence_dir/runtime-dependencies.txt"
if ! grep -Fq "org.springframework.boot:spring-boot:jar:$boot_version:" "$evidence_dir/runtime-dependencies.txt" ||
   ! grep -Fq "tools.jackson.core:jackson-databind:jar:$jackson_version:" "$evidence_dir/runtime-dependencies.txt"; then
  echo "External consumer runtime Spring Boot or Jackson version mismatch." >&2
  exit 1
fi
if grep -Eq 'org\.springframework\.boot:[^:]+:jar:3\.|org\.springframework\.security:|spring-boot3-starter|com\.ycr\.framework:|ycr-starter-(crud|business|sdk|ddd(-|:)|validation|cache|rpc|cloud-)' \
    "$evidence_dir/runtime-dependencies.txt"; then
  echo "External consumer runtime dependency boundary failed." >&2
  exit 1
fi

"${JAVA_HOME:+$JAVA_HOME/bin/}java" -jar target/ycr-external-consumer-0.1.0-SNAPSHOT.jar \
  --server.port=0 --server.address=127.0.0.1 >"$evidence_dir/jar.log" 2>&1 &
app_pid=$!
for attempt in $(seq 1 45); do
  port="$(sed -nE 's/.*Tomcat started on port ([0-9]+).*/\1/p' "$evidence_dir/jar.log" | tail -1)"
  if [[ -n "$port" ]] && curl -fs --max-time 3 "http://127.0.0.1:$port/actuator/health" \
      >"$evidence_dir/jar-health.json" && grep -Eq '"status"[[:space:]]*:[[:space:]]*"UP"' "$evidence_dir/jar-health.json"; then
    echo "External consumer packaged JAR health UP."
    exit 0
  fi
  if ! kill -0 "$app_pid" 2>/dev/null; then
    break
  fi
  sleep 1
done
echo "External consumer packaged JAR failed to reach health UP. See $evidence_dir/jar.log." >&2
exit 1
