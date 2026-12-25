#!/usr/bin/env bash
set -euo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "${repo_root}"

starters_dir="${YCR_AUTOCONFIG_STARTERS_DIR:-starters}"
evidence_dir="${YCR_AUTOCONFIG_EVIDENCE_DIR:-}"

"${repo_root}/scripts/check-version-consistency.sh"
"${repo_root}/scripts/check-test-method-names.sh"
"${repo_root}/scripts/check-module-maturity.sh"

if [[ ! -d "${starters_dir}" ]]; then
  echo "自动配置扫描目录不存在: ${starters_dir}" >&2
  exit 1
fi

imports_files=()
while IFS= read -r imports_file; do
  imports_files+=("${imports_file}")
done < <(find "${starters_dir}" -path '*/src/main/resources/*' -type f -name 'org.springframework.boot.autoconfigure.AutoConfiguration.imports' | sort)

if [[ "${#imports_files[@]}" -eq 0 ]]; then
  echo "未发现任何 AutoConfiguration.imports 文件 (${starters_dir})" >&2
  exit 1
fi

missing=0
autoconfig_count=0
declare -a expected_specs=()
declare -a expected_xml_paths=()
declare -a discovered_modules=()

for imports_file in "${imports_files[@]}"; do
  module_dir="${imports_file%%/src/main/resources/*}"
  discovered_modules+=("${module_dir}")
  while IFS= read -r class_name; do
    class_name="${class_name%$'\r'}"
    [[ -z "${class_name}" || "${class_name}" == \#* ]] && continue
    autoconfig_count=$((autoconfig_count + 1))
    simple_name="${class_name##*.}"
    test_file="$(find "${module_dir}/src/test" -type f -name "${simple_name}Test.java" -print -quit 2>/dev/null || true)"
    if [[ -z "${test_file}" ]]; then
      echo "缺少自动配置测试: ${class_name} (${imports_file})" >&2
      missing=1
      continue
    fi
    pkg="$(sed -nE 's/^[[:space:]]*package[[:space:]]+([^;[:space:]]+)[[:space:]]*;.*/\1/p' "${test_file}" | head -n 1)"
    if [[ -z "${pkg}" ]]; then
      echo "无法解析测试类包名: ${test_file}" >&2
      missing=1
      continue
    fi
    test_fqcn="${pkg}.${simple_name}Test"
    xml_path="${module_dir}/target/surefire-reports/TEST-${test_fqcn}.xml"
    expected_xml_paths+=("${xml_path}")
    expected_specs+=("${xml_path}:${test_fqcn}:1")
  done < "${imports_file}"
done

if [[ "${autoconfig_count}" -eq 0 || "${#expected_specs[@]}" -eq 0 ]]; then
  echo "未发现任何待校验的 AutoConfiguration 类 (${starters_dir})" >&2
  exit 1
fi

if [[ "${starters_dir}" == "starters" ]]; then
  contracts_file="scripts/autoconfiguration-side-effect-contracts.tsv"
  while IFS='|' read -r class_name property default_case enabled_case; do
    [[ -z "${class_name}" || "${class_name}" == \#* ]] && continue
    simple_name="${class_name##*.}"
    prefix="${property%.*}"
    name="${property##*.}"
    source_file="$(find starters -type f -path '*/src/main/java/*' -name "${simple_name}.java" -print -quit)"
    test_file="$(find starters -type f -path '*/src/test/java/*' -name "${simple_name}Test.java" -print -quit)"

    if [[ -z "${source_file}" || -z "${test_file}" ]]; then
      echo "副作用自动配置契约缺少源码或测试: ${class_name}" >&2
      missing=1
      continue
    fi
    if ! grep -Eq "@ConditionalOnProperty\\(prefix = \"${prefix}\", name = \"${name}\", havingValue = \"true\"\\)" "${source_file}"; then
      echo "副作用能力必须显式开启且不得 matchIfMissing: ${property} (${source_file})" >&2
      missing=1
    fi
    if ! grep -Fq "${default_case}" "${test_file}"; then
      echo "缺少默认关闭语义用例: ${default_case} (${test_file})" >&2
      missing=1
    fi
    if ! grep -Fq "${enabled_case}" "${test_file}"; then
      echo "缺少显式开启语义用例: ${enabled_case} (${test_file})" >&2
      missing=1
    fi
  done < "${contracts_file}"
fi

if [[ "${missing}" -ne 0 ]]; then
  exit "${missing}"
fi

security_dependency_tree="starters/ycr-starter-security/target/security-compile-dependencies.txt"
rm -f "${security_dependency_tree}"
sec_dep_start_epoch="$(date +%s)"
mvn -B -ntp -q "$@" -pl :ycr-starter-security -am \
  org.apache.maven.plugins:maven-dependency-plugin:3.8.1:tree \
  -Dscope=compile \
  -DoutputFile="target/security-compile-dependencies.txt"

"${repo_root}/scripts/verify-dependency-tree.sh" \
  --file "${security_dependency_tree}" \
  --expect-root "io.github.ycr97:ycr-starter-security:" \
  --min-mtime "${sec_dep_start_epoch}" \
  --forbid 'cn\.dev33:sa-token' \
  --forbid 'org\.redisson:' \
  --forbid 'org\.springframework\.security:' \
  --forbid 'com\.baomidou:' \
  --forbid 'ycr-starter-auth-satoken' \
  --forbid 'ycr-starter-data-mp' \
  --forbid 'ycr-starter-redis' \
  --forbid 'ycr-starter-rpc'

auth_dependency_tree="starters/ycr-starter-auth-satoken/target/auth-satoken-compile-dependencies.txt"
rm -f "${auth_dependency_tree}"
dep_start_epoch="$(date +%s)"
mvn -B -ntp -q "$@" -pl :ycr-starter-auth-satoken -am \
  org.apache.maven.plugins:maven-dependency-plugin:3.8.1:tree \
  -Dscope=compile \
  -DoutputFile="target/auth-satoken-compile-dependencies.txt"

"${repo_root}/scripts/verify-dependency-tree.sh" \
  --file "${auth_dependency_tree}" \
  --expect-root "io.github.ycr97:ycr-starter-auth-satoken:" \
  --min-mtime "${dep_start_epoch}" \
  --forbid 'org\.springframework\.security:' \
  --forbid 'cn\.dev33:sa-token-jwt:'

starter_modules="$(printf '%s\n' "${discovered_modules[@]}" | sort -u | paste -sd, -)"
if [[ -z "${starter_modules}" ]]; then
  echo "未发现任何待测试的 Starter 模块" >&2
  exit 1
fi

preserve_autoconfig_evidence() {
  if [[ -z "${evidence_dir}" ]]; then
    return 0
  fi
  mkdir -p "${evidence_dir}/surefire-reports"
  if [[ -f "${security_dependency_tree}" ]]; then
    cp -pf "${security_dependency_tree}" "${evidence_dir}/security-compile-dependencies.txt"
  fi
  if [[ -f "${auth_dependency_tree}" ]]; then
    cp -pf "${auth_dependency_tree}" "${evidence_dir}/auth-satoken-compile-dependencies.txt"
  fi
  for xml_path in "${expected_xml_paths[@]}"; do
    if [[ -f "${xml_path}" ]]; then
      cp -pf "${xml_path}" "${evidence_dir}/surefire-reports/"
    fi
    txt_path="${xml_path/TEST-/}"
    txt_path="${txt_path%.xml}.txt"
    if [[ -f "${txt_path}" ]]; then
      cp -pf "${txt_path}" "${evidence_dir}/surefire-reports/"
    fi
  done
}
trap preserve_autoconfig_evidence EXIT

echo "自动配置静态契约通过（发现 ${#imports_files[@]} 份 imports、${autoconfig_count} 个 AutoConfiguration），清理目标旧报告并执行全部 Starter AutoConfiguration 行为测试..."
for xml_path in "${expected_xml_paths[@]}"; do
  rm -f "${xml_path}"
  txt_path="${xml_path/TEST-/}"
  txt_path="${txt_path%.xml}.txt"
  rm -f "${txt_path}"
done

if [[ "${YCR_AUTOCONFIG_SKIP_INSTALL:-false}" != "true" ]]; then
  mvn -B -ntp -q "$@" -pl "${starter_modules}" -am -DskipTests install
fi

test_start_epoch="$(date +%s)"
mvn -B -ntp -q "$@" -pl "${starter_modules}" -Dtest='*AutoConfigurationTest' test

preserve_autoconfig_evidence
if [[ -n "${evidence_dir}" ]]; then
  "${repo_root}/scripts/verify-surefire-reports.sh" \
    --context "autoconfiguration" \
    --min-mtime "${test_start_epoch}" \
    "${expected_specs[@]}" | tee "${evidence_dir}/surefire-summary.txt"
else
  "${repo_root}/scripts/verify-surefire-reports.sh" \
    --context "autoconfiguration" \
    --min-mtime "${test_start_epoch}" \
    "${expected_specs[@]}"
fi
