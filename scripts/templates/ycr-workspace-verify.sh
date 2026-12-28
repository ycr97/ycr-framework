#!/usr/bin/env bash
set -euo pipefail

mode="${1:-fast}"
case "$mode" in
  fast|integration|all|release) ;;
  *)
    echo "Usage: $0 [fast|integration|all|release]" >&2
    exit 2
    ;;
esac

script_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
workspace_root="${YCR_WORKSPACE_ROOT:-$(cd "${script_dir}/.." && pwd)}"
framework_dir="${workspace_root}/ycr-framework"
cloud_dir="${workspace_root}/ycr-cloud"
admin_dir="${workspace_root}/ycr-admin"

if [[ "$mode" == release ]]; then
  export YCR_LOCAL_REPO="${YCR_CANDIDATE_REPO:-}"
else
  export YCR_LOCAL_REPO="${YCR_LOCAL_REPO:-$HOME/.m2/ycr-integration}"
  mkdir -p "${YCR_LOCAL_REPO}"
fi

ensure_java_21() {
  local current_ver=""
  if [[ -n "${JAVA_HOME:-}" && -x "${JAVA_HOME}/bin/java" ]]; then
    current_ver="$("${JAVA_HOME}/bin/java" -version 2>&1 | sed -nE 's/.*version "([0-9]+).*/\1/p' | head -n 1)"
  fi
  if [[ "${current_ver}" != "21" ]]; then
    if [[ -d "/Library/Java/JavaVirtualMachines/temurin-21.jdk/Contents/Home" ]]; then
      export JAVA_HOME="/Library/Java/JavaVirtualMachines/temurin-21.jdk/Contents/Home"
    elif command -v /usr/libexec/java_home >/dev/null 2>&1; then
      export JAVA_HOME="$(/usr/libexec/java_home -v 21)"
    fi
  fi
  if [[ -n "${JAVA_HOME:-}" ]]; then
    export PATH="${JAVA_HOME}/bin:${PATH}"
  fi
  local final_ver
  final_ver="$(java -version 2>&1 | sed -nE 's/.*version "([0-9]+).*/\1/p' | head -n 1)"
  if [[ "${final_ver}" != "21" ]]; then
    echo "Java 21 is required, but detected Java ${final_ver:-unknown} (JAVA_HOME=${JAVA_HOME:-unset})." >&2
    exit 1
  fi
}

ensure_docker_host() {
  if [[ -z "${DOCKER_HOST:-}" ]] && command -v docker >/dev/null 2>&1; then
    local ctx_host
    ctx_host="$(docker context inspect --format '{{.Endpoints.docker.Host}}' 2>/dev/null || true)"
    if [[ -n "${ctx_host}" ]]; then
      export DOCKER_HOST="${ctx_host}"
    fi
  fi
}

evidence_root="${YCR_EVIDENCE_DIR:-${workspace_root}/.local/ycr-verify/$(date +%Y%m%d-%H%M%S)}"
mkdir -p "${evidence_root}"/{environment,framework,autoconfiguration,redis,mysql,postgresql,external-consumer,admin,workspace}

redis_container=""
cleanup() {
  if [[ -n "${redis_container}" ]]; then
    docker rm -f "${redis_container}" >/dev/null 2>&1 || true
  fi
}

declare -a summary_lines=()
record() {
  local stage="$1"
  local status="$2"
  local detail="$3"
  summary_lines+=("${stage}|${status}|${detail}")
  echo "[${status}] ${stage}: ${detail}"
}

print_summary() {
  {
    echo ""
    echo "==================== YCR Workspace Verification Summary ===================="
    echo "Mode: ${mode}"
    echo "Workspace Root: ${workspace_root}"
    echo "Maven Repo: ${YCR_LOCAL_REPO}"
    echo "Evidence Dir: ${evidence_root}"
    printf "%-38s %-10s %s\n" "Stage" "Status" "Detail"
    printf "%-38s %-10s %s\n" "--------------------------------------" "----------" "----------------------------------------"
    for line in "${summary_lines[@]}"; do
      IFS='|' read -r s st d <<< "${line}"
      printf "%-38s %-10s %s\n" "${s}" "${st}" "${d}"
    done
    echo "============================================================================"
  } | tee "${evidence_root}/workspace/summary.txt"
}
# 只记录完成的阶段。首错退出时，用下一项标记失败，其余阶段不再运行。
stage_plan=()
if [[ "$mode" == release ]]; then
  stage_plan+=(release:consumers)
else
  if [[ "$mode" != integration ]]; then
    stage_plan+=(framework:static-contracts framework:reactor-install framework:autoconfig-and-convergence)
  fi
  if [[ "$mode" != fast ]]; then
    if [[ "$mode" == all ]]; then
      stage_plan+=(framework:install-reuse)
    else
      stage_plan+=(framework:fresh-install)
    fi
    stage_plan+=(framework:redis-7.4-it framework:sql-mysql-it framework:sql-postgresql-it framework:external-consumer)
  fi
  if [[ -f "$cloud_dir/pom.xml" ]]; then
    stage_plan+=(framework:install-reuse cloud:reactor-install)
    if [[ "$mode" != fast ]]; then stage_plan+=(cloud:integration); fi
  else
    stage_plan+=(cloud:all)
  fi
  if [[ -f "$admin_dir/server/pom.xml" ]]; then
    stage_plan+=("admin:verify (non-A)")
    if [[ "$mode" != integration ]]; then stage_plan+=("admin:artifact-audit-fast (non-A)"); fi
    if [[ "$mode" == all ]]; then stage_plan+=("admin:backend-reuse (non-A)"); fi
    if [[ "$mode" != fast ]]; then
      stage_plan+=("admin:frontend-build (non-A)" "admin:artifact-audit (non-A)" "admin:verify-auth (non-A)")
    fi
  else
    stage_plan+=(admin:all)
    if [[ "$mode" == all ]]; then stage_plan+=(admin:all); fi
  fi
fi

on_exit() {
  local rc="$1" i="${#summary_lines[@]}"
  trap - EXIT
  set +e
  cleanup
  if [[ "$rc" != 0 ]]; then
    if [[ "$initializing" == true ]]; then
      record workspace:init FAIL "exit_code=$rc"
    else
      record "${stage_plan[$i]:-workspace:unknown}" FAIL "exit_code=$rc"
      i=$((i+1))
    fi
    for ((; i < ${#stage_plan[@]}; i++)); do
      record "${stage_plan[$i]}" NOT_RUN "aborted after first failure"
    done
  fi
  print_summary
  exit "$rc"
}
initializing=true
trap 'on_exit $?' EXIT
ensure_java_21
if [[ "$mode" != release ]]; then ensure_docker_host; fi

mvn_repo_arg="-Dmaven.repo.local=${YCR_LOCAL_REPO}"

# In-process freshness flags (only reused within the same `all` invocation)
FRAMEWORK_INSTALLED_IN_THIS_RUN=false
FRAMEWORK_INSTALL_START_EPOCH=""
ADMIN_JAR_BUILT_IN_THIS_RUN=false
ADMIN_JAR_BUILD_START_EPOCH=""
ADMIN_WEB_BUILT_IN_THIS_RUN=false
ADMIN_WEB_BUILD_START_EPOCH=""

record_environment_snapshot() {
  local env_file="${evidence_root}/environment/snapshot.txt"
  {
    echo "timestamp=$(date -u +%Y-%m-%dT%H:%M:%SZ)"
    echo "mode=${mode}"
    echo "workspace_root=${workspace_root}"
    echo "isolated_maven_repo=${YCR_LOCAL_REPO}"
    echo "java_home=${JAVA_HOME:-unset}"
    echo "java_version=$(java -version 2>&1 | head -n 1)"
    echo "mvn_version=$(mvn -version 2>&1 | head -n 1)"
    echo "node_version=$(node -v 2>/dev/null || echo 'not-installed')"
    echo "npm_version=$(npm -v 2>/dev/null || echo 'not-installed')"
    echo "docker_host=${DOCKER_HOST:-default}"
    if [[ -d "${framework_dir}/.git" ]]; then
      echo "framework_branch=$(git -C "${framework_dir}" rev-parse --abbrev-ref HEAD)"
      echo "framework_head=$(git -C "${framework_dir}" rev-parse HEAD)"
      echo "framework_dirty_entries=$(git -C "${framework_dir}" status --porcelain | wc -l | tr -d ' ')"
    fi
    if [[ -d "${cloud_dir}/.git" ]]; then
      echo "cloud_head=$(git -C "${cloud_dir}" rev-parse --verify HEAD 2>/dev/null || echo UNBORN)"
      echo "cloud_dirty_entries=$(git -C "${cloud_dir}" status --porcelain -uall | wc -l | tr -d ' ')"
    fi
    if [[ -d "${admin_dir}/.git" ]]; then
      echo "admin_branch=$(git -C "${admin_dir}" rev-parse --abbrev-ref HEAD)"
      echo "admin_head=$(git -C "${admin_dir}" rev-parse HEAD)"
      echo "admin_dirty_entries=$(git -C "${admin_dir}" status --porcelain | wc -l | tr -d ' ')"
    fi
  } > "${env_file}"
}
record_environment_snapshot
initializing=false
if [[ "$mode" == release ]]; then
  : "${YCR_CANDIDATE_REPO:?Set YCR_CANDIDATE_REPO to the immutable candidate directory}"
  [[ -d "$YCR_CANDIDATE_REPO/io/github/ycr97" ]] || { echo "Missing candidate artifacts" >&2; exit 1; }
  export YCR_RELEASE_EVIDENCE_DIR="${YCR_RELEASE_EVIDENCE_DIR:-$evidence_root/release}"
  bash "$framework_dir/scripts/check-release-consumers.sh"
  record release:consumers PASS "three independent BOM combinations"
  exit 0
fi

ensure_framework_installed_in_this_run() {
  if [[ "${FRAMEWORK_INSTALLED_IN_THIS_RUN}" == "true" ]]; then
    record "framework:install-reuse" "PASS" "reused fresh Framework artifacts installed earlier in this same run"
    return 0
  fi
  echo ">>> [Framework:integration] Installing fresh Framework artifacts into ${YCR_LOCAL_REPO}"
  FRAMEWORK_INSTALL_START_EPOCH="$(date +%s)"
  (
    cd "${framework_dir}"
    mvn -B -ntp "${mvn_repo_arg}" clean install -DskipTests | tee "${evidence_root}/framework/framework-install-skiptests.log"
  )
  FRAMEWORK_INSTALLED_IN_THIS_RUN=true
  record "framework:fresh-install" "PASS" "clean install -DskipTests from current workspace into isolated repo"
}

run_framework_fast() {
  echo ">>> [Framework:fast] Static contract checks"
  (
    cd "${framework_dir}"
    ./scripts/check-version-consistency.sh
    ./scripts/check-module-boundaries.sh
    ./scripts/check-test-method-names.sh
    ./scripts/check-module-maturity.sh
  ) | tee "${evidence_root}/framework/static-contracts.log"
  record "framework:static-contracts" "PASS" "version, boundaries, test-names, maturity"

  echo ">>> [Framework:fast] Reactor clean install -> ${YCR_LOCAL_REPO}"
  FRAMEWORK_INSTALL_START_EPOCH="$(date +%s)"
  (
    cd "${framework_dir}"
    mvn -B -ntp "${mvn_repo_arg}" clean install | tee "${evidence_root}/framework/framework-reactor.log"
  )
  # V2：在后续 Redis/SQL 集成专项覆盖 target/surefire-reports 之前，先独立归档原始 Reactor Surefire XML
  mkdir -p "${evidence_root}/framework/reactor-raw-surefire-reports"
  find "${framework_dir}" -path '*/target/surefire-reports/TEST-*.xml' -not -path '*/external-consumer/*' \
    -exec cp -pf {} "${evidence_root}/framework/reactor-raw-surefire-reports/" \;
  FRAMEWORK_INSTALLED_IN_THIS_RUN=true
  record "framework:reactor-install" "PASS" "reactor clean install into isolated repo (raw XML archived)"

  echo ">>> [Framework:fast] Autoconfiguration & dependency convergence checks"
  (
    cd "${framework_dir}"
    YCR_AUTOCONFIG_SKIP_INSTALL=true \
    YCR_AUTOCONFIG_EVIDENCE_DIR="${evidence_root}/autoconfiguration" \
      ./scripts/check-autoconfiguration-tests.sh "${mvn_repo_arg}" \
      | tee "${evidence_root}/autoconfiguration/check-autoconfiguration.log"
    ./scripts/check-dependency-convergence.sh "${mvn_repo_arg}" \
      | tee "${evidence_root}/framework/dependency-convergence.log"
  )
  record "framework:autoconfig-and-convergence" "PASS" "autoconfig XML coverage + dependency tree + dependencyConvergence"
}

preserve_files() {
  local dest_dir="$1"
  shift
  mkdir -p "${dest_dir}"
  for src in "$@"; do
    if [[ -f "${src}" ]]; then
      cp -pf "${src}" "${dest_dir}/"
    fi
  done
}

run_framework_integration() {
  ensure_framework_installed_in_this_run

  echo ">>> [Framework:integration] Starting disposable Redis 7.4 container"
  redis_container="ycr-redis-verify-$$"
  docker run -d --name "${redis_container}" -p 127.0.0.1::6379 redis:7.4-alpine >/dev/null
  redis_addr="$(docker port "${redis_container}" 6379/tcp | head -n 1)"
  for _ in $(seq 1 30); do
    if docker exec "${redis_container}" redis-cli ping 2>/dev/null | grep -q PONG; then
      break
    fi
    sleep 1
  done

  echo ">>> [Framework:integration] Running Redis 7.4 integration tests against redis://${redis_addr}"
  local redis_xml_1="${framework_dir}/starters/ycr-starter-redis/target/surefire-reports/TEST-com.ycr.framework.idempotent.integration.IdempotentRedisIntegrationTest.xml"
  local redis_txt_1="${framework_dir}/starters/ycr-starter-redis/target/surefire-reports/com.ycr.framework.idempotent.integration.IdempotentRedisIntegrationTest.txt"
  local redis_xml_2="${framework_dir}/starters/ycr-starter-auth-satoken/target/surefire-reports/TEST-com.ycr.framework.auth.integration.SaTokenRedisIntegrationTest.xml"
  local redis_txt_2="${framework_dir}/starters/ycr-starter-auth-satoken/target/surefire-reports/com.ycr.framework.auth.integration.SaTokenRedisIntegrationTest.txt"
  local redis_xml_3="${framework_dir}/starters/ycr-starter-redis/target/surefire-reports/TEST-com.ycr.framework.ratelimiter.integration.RateLimiterRedisIntegrationTest.xml"
  local redis_txt_3="${framework_dir}/starters/ycr-starter-redis/target/surefire-reports/com.ycr.framework.ratelimiter.integration.RateLimiterRedisIntegrationTest.txt"
  local redis_reports=("${redis_xml_1}" "${redis_txt_1}" "${redis_xml_2}" "${redis_txt_2}" "${redis_xml_3}" "${redis_txt_3}")
  rm -f "${redis_reports[@]}"

  local redis_start_epoch
  redis_start_epoch="$(date +%s)"
  local redis_rc=0
  (
    cd "${framework_dir}" || exit $?
    YCR_REDIS_INTEGRATION_TESTS=true \
    YCR_TEST_REDIS_ADDRESS="redis://${redis_addr}" \
      mvn -B -ntp "${mvn_repo_arg}" -pl :ycr-starter-redis,:ycr-starter-auth-satoken test -Dtest='*RedisIntegrationTest' \
      | tee "${evidence_root}/redis/redis-it.log"
  ) || redis_rc=$?
  preserve_files "${evidence_root}/redis/surefire-reports" "${redis_reports[@]}"
  docker rm -f "${redis_container}" >/dev/null 2>&1 || true
  redis_container=""
  if [[ "${redis_rc}" -ne 0 ]]; then
    return "${redis_rc}"
  fi

  (
    cd "${framework_dir}"
    ./scripts/verify-surefire-reports.sh \
      --context "redis-7.4" \
      --min-mtime "${redis_start_epoch}" \
      "${redis_xml_1}:com.ycr.framework.idempotent.integration.IdempotentRedisIntegrationTest:5" \
      "${redis_xml_3}:com.ycr.framework.ratelimiter.integration.RateLimiterRedisIntegrationTest:3" \
      "${redis_xml_2}:com.ycr.framework.auth.integration.SaTokenRedisIntegrationTest:2" \
      | tee "${evidence_root}/redis/surefire-summary.txt"
  )
  record "framework:redis-7.4-it" "PASS" "Idempotent + RateLimiter + SaToken, 0 skipped, $(tail -1 "${evidence_root}/redis/surefire-summary.txt")"

  local sql_xml_1="${framework_dir}/starters/ycr-starter-data-mp/target/surefire-reports/TEST-com.ycr.framework.data.permission.integration.SqlDialectMatrixIntegrationTest.xml"
  local sql_txt_1="${framework_dir}/starters/ycr-starter-data-mp/target/surefire-reports/com.ycr.framework.data.permission.integration.SqlDialectMatrixIntegrationTest.txt"
  local sql_xml_2="${framework_dir}/starters/ycr-starter-data-mp/target/surefire-reports/TEST-com.ycr.framework.data.permission.integration.CustomInterceptorSqlDialectIntegrationTest.xml"
  local sql_txt_2="${framework_dir}/starters/ycr-starter-data-mp/target/surefire-reports/com.ycr.framework.data.permission.integration.CustomInterceptorSqlDialectIntegrationTest.txt"
  local sql_xml_3="${framework_dir}/starters/ycr-starter-data-mp/target/surefire-reports/TEST-com.ycr.framework.data.permission.integration.DataPermissionExecutionContractDialectIntegrationTest.xml"
  local sql_txt_3="${framework_dir}/starters/ycr-starter-data-mp/target/surefire-reports/com.ycr.framework.data.permission.integration.DataPermissionExecutionContractDialectIntegrationTest.txt"
  local sql_xml_4="${framework_dir}/starters/ycr-starter-data-mp/target/surefire-reports/TEST-com.ycr.framework.data.permission.integration.SecurityAopDataPermissionDialectIntegrationTest.xml"
  local sql_txt_4="${framework_dir}/starters/ycr-starter-data-mp/target/surefire-reports/com.ycr.framework.data.permission.integration.SecurityAopDataPermissionDialectIntegrationTest.txt"

  for db in mysql postgresql; do
    echo ">>> [Framework:integration] Running SQL dialect integration tests (${db})"
    rm -f "${sql_xml_1}" "${sql_txt_1}" "${sql_xml_2}" "${sql_txt_2}" "${sql_xml_3}" "${sql_txt_3}" "${sql_xml_4}" "${sql_txt_4}"
    local sql_start_epoch
    sql_start_epoch="$(date +%s)"
    local sql_rc=0
    (
      cd "${framework_dir}" || exit $?
      YCR_DIALECT_INTEGRATION_TESTS=true \
      YCR_TEST_DATABASE="${db}" \
        mvn -B -ntp "${mvn_repo_arg}" -pl :ycr-starter-data-mp test \
        -Dtest='SqlDialectMatrixIntegrationTest,CustomInterceptorSqlDialectIntegrationTest,DataPermissionExecutionContractDialectIntegrationTest,SecurityAopDataPermissionDialectIntegrationTest' \
        | tee "${evidence_root}/${db}/sql-${db}-it.log"
    ) || sql_rc=$?
    preserve_files "${evidence_root}/${db}/surefire-reports" "${sql_xml_1}" "${sql_txt_1}" "${sql_xml_2}" "${sql_txt_2}" "${sql_xml_3}" "${sql_txt_3}" "${sql_xml_4}" "${sql_txt_4}"
    if [[ "${sql_rc}" -ne 0 ]]; then
      return "${sql_rc}"
    fi
    (
      cd "${framework_dir}"
      ./scripts/verify-surefire-reports.sh \
        --context "database-${db}" \
        --min-mtime "${sql_start_epoch}" \
        --expect-dialect "${db}" \
        "${evidence_root}/${db}/surefire-reports/TEST-com.ycr.framework.data.permission.integration.SqlDialectMatrixIntegrationTest.xml:com.ycr.framework.data.permission.integration.SqlDialectMatrixIntegrationTest:3" \
        "${evidence_root}/${db}/surefire-reports/TEST-com.ycr.framework.data.permission.integration.CustomInterceptorSqlDialectIntegrationTest.xml:com.ycr.framework.data.permission.integration.CustomInterceptorSqlDialectIntegrationTest:1" \
        "${evidence_root}/${db}/surefire-reports/TEST-com.ycr.framework.data.permission.integration.DataPermissionExecutionContractDialectIntegrationTest.xml:com.ycr.framework.data.permission.integration.DataPermissionExecutionContractDialectIntegrationTest:5" \
        "${evidence_root}/${db}/surefire-reports/TEST-com.ycr.framework.data.permission.integration.SecurityAopDataPermissionDialectIntegrationTest.xml:com.ycr.framework.data.permission.integration.SecurityAopDataPermissionDialectIntegrationTest:5" \
        | tee "${evidence_root}/${db}/surefire-summary.txt"
    )
    record "framework:sql-${db}-it" "PASS" "Matrix(3) + CustomInterceptor(1) + DataPermContract(5) + SecurityAop(5) = 14 executed, ${db} JDBC metadata verified, isolated XML archived"
  done

  echo ">>> [Framework:integration] Running external consumer container regression"
  (
    cd "${framework_dir}"
    M0_EVIDENCE_DIR="${evidence_root}/external-consumer" \
    YCR_CONSUMER_SKIP_REACTOR_INSTALL=true \
      ./scripts/check-external-consumer.sh "${mvn_repo_arg}"
  )
  record "framework:external-consumer" "PASS" "MySQL 8.4 + Redis 7.4 + S3 + 9/9 XML verified + packaged JAR health UP"
}

run_cloud() {
  if [[ ! -f "${cloud_dir}/pom.xml" ]]; then
    record "cloud:all" "NOT_RUN" "ycr-cloud missing; Milestone A requires Framework + Cloud"
    return 0
  fi
  ensure_framework_installed_in_this_run
  local out="${evidence_root}/cloud" started
  mkdir -p "$out/reactor"
  started=$(date +%s)
  (
    cd "${cloud_dir}"
    mvn -B -ntp "${mvn_repo_arg}" clean install | tee "$out/reactor.log"
    cp ycr-starter-cloud-*/target/surefire-reports/TEST-*.xml "$out/reactor/"
  )
  "${framework_dir}/scripts/verify-surefire-reports.sh" --context cloud --min-mtime "$started" \
    "$out/reactor/TEST-com.ycr.cloud.context.CloudConfigurationTest.xml:com.ycr.cloud.context.CloudConfigurationTest:5" \
    "$out/reactor/TEST-com.ycr.cloud.context.resolver.CloudResolverChainTest.xml:com.ycr.cloud.context.resolver.CloudResolverChainTest:2" \
    "$out/reactor/TEST-com.ycr.cloud.context.sign.ContextHeaderSignerTest.xml:com.ycr.cloud.context.sign.ContextHeaderSignerTest:7" \
    "$out/reactor/TEST-com.ycr.cloud.context.sign.RedissonContextReplayGuardTest.xml:com.ycr.cloud.context.sign.RedissonContextReplayGuardTest:3" \
    "$out/reactor/TEST-com.ycr.cloud.rpc.RpcSecurityRoundTripTest.xml:com.ycr.cloud.rpc.RpcSecurityRoundTripTest:5" \
    | tee "$out/surefire-summary.txt"
  record "cloud:reactor-install" "PASS" "clean install and Cloud XML verified"
  if [[ "${mode}" != "fast" ]]; then
    YCR_CLOUD_EVIDENCE_DIR="$out/integration" bash "${cloud_dir}/scripts/verify-integration.sh" | tee "$out/integration.log"
    record "cloud:integration" "PASS" "Platform + Cloud consumers, HTTP + Redis, Security + Data MP"
  fi
}

build_admin_backend() {
  if [[ "${ADMIN_JAR_BUILT_IN_THIS_RUN}" == "true" ]]; then
    record "admin:backend-reuse (non-A)" "PASS" "reused fresh ycr-admin.jar built earlier in this same run"
    return 0
  fi
  echo ">>> [Admin] Building and verifying ycr-admin backend against ${YCR_LOCAL_REPO} (tracked separately from Milestone A)"
  ADMIN_JAR_BUILD_START_EPOCH="$(date +%s)"
  (
    cd "${admin_dir}"
    mvn -B -ntp -f server/pom.xml "${mvn_repo_arg}" clean verify | tee "${evidence_root}/admin/server-verify.log"
  )
  ADMIN_JAR_BUILT_IN_THIS_RUN=true
  record "admin:verify (non-A)" "PASS" "fresh clean verify: compile, 7 ArchUnit, Enforcer, repackage against isolated repo"
}

build_admin_frontend() {
  if [[ "${ADMIN_WEB_BUILT_IN_THIS_RUN}" == "true" ]]; then
    record "admin:frontend-reuse (non-A)" "PASS" "reused fresh admin-web/dist built earlier in this same run"
    return 0
  fi
  echo ">>> [Admin] Building fresh admin-web/dist from current source"
  ADMIN_WEB_BUILD_START_EPOCH="$(date +%s)"
  rm -rf "${admin_dir}/admin-web/dist"
  (
    cd "${admin_dir}"
    if [[ ! -d admin-web/node_modules || "${YCR_ADMIN_NPM_CI:-false}" == "true" ]]; then
      npm --prefix admin-web ci | tee "${evidence_root}/admin/frontend-npm-ci.log"
    fi
    npm --prefix admin-web run build | tee "${evidence_root}/admin/frontend-build.log"
  )
  ADMIN_WEB_BUILT_IN_THIS_RUN=true
  record "admin:frontend-build (non-A)" "PASS" "fresh vue-tsc typecheck + vite build into admin-web/dist"
}

audit_admin_artifacts() {
  local require_frontend="${1:-false}"
  python3 - \
    "${framework_dir}" \
    "${admin_dir}" \
    "${YCR_LOCAL_REPO}" \
    "${evidence_root}/admin" \
    "${FRAMEWORK_INSTALL_START_EPOCH}" \
    "${ADMIN_JAR_BUILD_START_EPOCH}" \
    "${ADMIN_WEB_BUILD_START_EPOCH}" \
    "${require_frontend}" <<'PY'
import hashlib
import re
import subprocess
import sys
import zipfile
from pathlib import Path

framework_dir = Path(sys.argv[1])
admin_dir = Path(sys.argv[2])
local_repo = Path(sys.argv[3])
out_dir = Path(sys.argv[4])
fw_start = float(sys.argv[5]) if sys.argv[5] else 0.0
jar_start = float(sys.argv[6]) if sys.argv[6] else 0.0
web_start = float(sys.argv[7]) if sys.argv[7] else 0.0
require_frontend = sys.argv[8] == "true"


def sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(65536), b""):
            h.update(chunk)
    return h.hexdigest()


def git_info(repo: Path):
    if not (repo / ".git").exists():
        return ("non-git", "unknown", "unknown")
    branch = subprocess.check_output(["git", "-C", str(repo), "rev-parse", "--abbrev-ref", "HEAD"], text=True).strip()
    head = subprocess.check_output(["git", "-C", str(repo), "rev-parse", "HEAD"], text=True).strip()
    dirty = subprocess.check_output(["git", "-C", str(repo), "status", "--porcelain"], text=True).splitlines()
    return (branch, head, f"dirty({len(dirty)} entries)" if dirty else "clean")


jar_path = admin_dir / "server/target/ycr-admin.jar"
if not jar_path.is_file():
    print(f"[FAIL][admin-artifacts] missing JAR: {jar_path}", file=sys.stderr)
    sys.exit(1)

jar_stat = jar_path.stat()
if jar_start and jar_stat.st_mtime < jar_start:
    print(
        f"[FAIL][admin-artifacts] stale ycr-admin.jar mtime={jar_stat.st_mtime:.3f} < build_start={jar_start:.3f}",
        file=sys.stderr,
    )
    sys.exit(1)

jar_sha256 = sha256_file(jar_path)

# Cross-check embedded BOOT-INF/lib/ycr-*.jar against isolated Maven repo artifacts
embedded_ycr = []
dep_audit_lines = []
with zipfile.ZipFile(jar_path, "r") as zf:
    for name in sorted(zf.namelist()):
        if not (name.startswith("BOOT-INF/lib/ycr-") and name.endswith(".jar")):
            continue
        jar_filename = Path(name).name
        # Parse artifactId-version.jar (supports -SNAPSHOT)
        stem = jar_filename[:-4]
        match = re.match(r"^(ycr-[a-z0-9-]+?)-(\d+\.\d+.*)$", stem)
        if not match:
            print(
                f"[FAIL][admin-artifacts] unable to parse YCR artifact coordinate from {jar_filename}",
                file=sys.stderr,
            )
            sys.exit(1)
        artifact_id, version = match.group(1), match.group(2)

        embedded_sha = sha256_bytes(zf.read(name))
        repo_jar = local_repo / "io/github/ycr97" / artifact_id / version / jar_filename
        if not repo_jar.is_file():
            print(
                f"[FAIL][admin-artifacts] embedded {jar_filename} not found in isolated repo: {repo_jar}",
                file=sys.stderr,
            )
            sys.exit(1)
        repo_stat = repo_jar.stat()
        if fw_start and repo_stat.st_mtime < fw_start:
            print(
                f"[FAIL][admin-artifacts] isolated repo artifact {repo_jar} appears stale "
                f"(mtime={repo_stat.st_mtime:.3f} < fw_install_start={fw_start:.3f})",
                file=sys.stderr,
            )
            sys.exit(1)
        repo_sha = sha256_file(repo_jar)
        if embedded_sha != repo_sha:
            print(
                f"[FAIL][admin-artifacts] SHA-256 mismatch for {jar_filename}: "
                f"embedded={embedded_sha} vs isolated_repo={repo_sha}",
                file=sys.stderr,
            )
            sys.exit(1)
        embedded_ycr.append((jar_filename, embedded_sha))
        dep_audit_lines.append(f"MATCH {jar_filename} sha256={embedded_sha} repo={repo_jar}")

if not embedded_ycr:
    print("[FAIL][admin-artifacts] no BOOT-INF/lib/ycr-*.jar entries found in ycr-admin.jar", file=sys.stderr)
    sys.exit(1)

(out_dir / "jar-dependency-audit.txt").write_text("\n".join(dep_audit_lines) + "\n", encoding="utf-8")

dist_summary = "NOT_BUILT (fast mode)"
dist_files_count = 0
dist_manifest_sha = "n/a"
if require_frontend:
    dist_dir = admin_dir / "admin-web/dist"
    index_html = dist_dir / "index.html"
    if not index_html.is_file():
        print(f"[FAIL][admin-artifacts] missing frontend dist index.html: {index_html}", file=sys.stderr)
        sys.exit(1)
    dist_entries = []
    for file_path in sorted(p for p in dist_dir.rglob("*") if p.is_file()):
        st = file_path.stat()
        if web_start and st.st_mtime < web_start:
            print(
                f"[FAIL][admin-artifacts] stale frontend dist file {file_path} "
                f"(mtime={st.st_mtime:.3f} < build_start={web_start:.3f})",
                file=sys.stderr,
            )
            sys.exit(1)
        rel = file_path.relative_to(dist_dir).as_posix()
        dist_entries.append(f"{sha256_file(file_path)}  {rel}")
    if not dist_entries:
        print("[FAIL][admin-artifacts] admin-web/dist is empty", file=sys.stderr)
        sys.exit(1)
    dist_files_count = len(dist_entries)
    dist_manifest_text = "\n".join(dist_entries) + "\n"
    (out_dir / "frontend-dist-manifest.txt").write_text(dist_manifest_text, encoding="utf-8")
    dist_manifest_sha = sha256_bytes(dist_manifest_text.encode("utf-8"))
    dist_summary = f"fresh ({dist_files_count} files, manifest_sha256={dist_manifest_sha})"

fw_branch, fw_head, fw_dirty = git_info(framework_dir)
ad_branch, ad_head, ad_dirty = git_info(admin_dir)

manifest = "\n".join([
    f"framework_git={fw_branch}@{fw_head} ({fw_dirty})",
    f"admin_git={ad_branch}@{ad_head} ({ad_dirty})",
    f"isolated_maven_repo={local_repo}",
    f"admin_jar={jar_path}",
    f"admin_jar_size_bytes={jar_stat.st_size}",
    f"admin_jar_mtime={jar_stat.st_mtime:.3f}",
    f"admin_jar_sha256={jar_sha256}",
    f"embedded_ycr_jars_verified={len(embedded_ycr)}",
    f"frontend_dist={dist_summary}",
]) + "\n"
(out_dir / "artifact-manifest.txt").write_text(manifest, encoding="utf-8")
print(
    f"[PASS][admin-artifacts] jar_sha256={jar_sha256[:16]}... "
    f"ycr_deps_matched={len(embedded_ycr)} frontend={dist_summary}"
)
PY
}

run_admin_fast() {
  if [[ ! -f "${admin_dir}/server/pom.xml" ]]; then
    record "admin:all" "NOT_RUN" "ycr-admin/server/pom.xml not found"
    return 0
  fi
  build_admin_backend
  audit_admin_artifacts false
  record "admin:artifact-audit-fast (non-A)" "PASS" "ycr-admin.jar SHA-256 & embedded YCR JARs match isolated repo"
}

run_admin_integration() {
  if [[ ! -f "${admin_dir}/server/pom.xml" ]]; then
    record "admin:all" "NOT_RUN" "ycr-admin/server/pom.xml not found"
    return 0
  fi
  build_admin_backend
  build_admin_frontend
  audit_admin_artifacts true
  record "admin:artifact-audit (non-A)" "PASS" "fresh ycr-admin.jar + embedded YCR JARs + admin-web/dist manifest verified"

  if [[ -x "${admin_dir}/scripts/verify-auth.py" ]]; then
    echo ">>> [Admin:integration] Running existing verify-auth.py with fresh artifacts (tracked separately from Milestone A)"
    (
      cd "${admin_dir}"
      M1_EVIDENCE_DIR="${evidence_root}/admin/auth-regression" ./scripts/verify-auth.py \
        | tee "${evidence_root}/admin/verify-auth.log"
    )
    record "admin:verify-auth (non-A)" "PASS" "9-group existing auth regression passed with fresh JAR & dist (separate from Milestone A)"
  else
    record "admin:verify-auth (non-A)" "NOT_RUN" "scripts/verify-auth.py not present"
  fi
}

if [[ "${mode}" == "fast" || "${mode}" == "all" ]]; then
  run_framework_fast
fi
if [[ "${mode}" == "fast" ]]; then
  run_cloud
  run_admin_fast
elif [[ "${mode}" == "integration" ]]; then
  run_framework_integration
  run_cloud
  run_admin_integration
elif [[ "${mode}" == "all" ]]; then
  run_framework_integration
  run_cloud
  run_admin_fast
  run_admin_integration
fi
