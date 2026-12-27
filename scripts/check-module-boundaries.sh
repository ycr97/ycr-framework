#!/usr/bin/env bash
set -euo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "${repo_root}"

fail() {
  echo "模块边界检查失败: $*" >&2
  exit 1
}

project_artifact() {
  perl -0777 -ne 's#<parent>.*?</parent>##s; print $1 if /<artifactId>([^<]+)<\/artifactId>/' "$1"
}

parent_artifact() {
  perl -0777 -ne 'print $1 if /<parent>.*?<artifactId>([^<]+)<\/artifactId>.*?<\/parent>/s' "$1"
}

parent_relative_path() {
  perl -0777 -ne 'print $1 if /<parent>.*?<relativePath>([^<]+)<\/relativePath>.*?<\/parent>/s' "$1"
}

runtime_dependencies() {
  perl -0777 -ne '
    while (/<dependency>(.*?)<\/dependency>/sg) {
      my $dependency = $1;
      next if $dependency =~ /<scope>test<\/scope>/;
      print "$1\n" if $dependency =~ /<artifactId>([^<]+)<\/artifactId>/;
    }
  ' "$1"
}

module_paths=()
while IFS= read -r module; do
  module_paths+=("${module}")
done < <(sed -n '/<modules>/,/<\/modules>/p' pom.xml \
  | sed -n 's:.*<module>\([^<]*\)</module>.*:\1:p')

[[ "${#module_paths[@]}" -gt 0 ]] || fail "根 reactor 无模块"

duplicates="$(printf '%s\n' "${module_paths[@]}" | sort | uniq -d)"
[[ -z "${duplicates}" ]] || fail "根 reactor 存在重复模块: ${duplicates}"

for module in "${module_paths[@]}"; do
  [[ -f "${module}/pom.xml" ]] || fail "根 reactor 模块不存在: ${module}"
  case "${module}" in
    build/*|ycr-core|starters/*) ;;
    *) fail "根 reactor 模块不在约定结构 (build/ | ycr-core | starters/): ${module}" ;;
  esac
done

selected_poms=()
for module in "${module_paths[@]}"; do
  selected_poms+=("$module/pom.xml")
done

# 校验 parent relativePath 与坐标一致
for pom in "${selected_poms[@]}"; do
  p_artifact="$(parent_artifact "${pom}")"
  [[ -z "${p_artifact}" ]] && continue

  relative_path="$(parent_relative_path "${pom}")"
  [[ -z "${relative_path}" ]] && relative_path="../pom.xml"
  parent_pom="$(cd "$(dirname "${pom}")" && realpath "${relative_path}")"
  [[ -f "${parent_pom}" ]] || fail "parent relativePath 不存在: ${pom} -> ${relative_path}"

  actual_parent="$(project_artifact "${parent_pom}")"
  [[ "${actual_parent}" == "${p_artifact}" ]] \
    || fail "parent 坐标不匹配: ${pom} 声明 ${p_artifact}，实际 ${actual_parent}"
done

# 校验 ycr-core 纯净性：不得生产依赖任何 Spring / Servlet / Starter
while IFS= read -r dep; do
  case "${dep}" in
    spring-*|*servlet*|ycr-starter-*)
      fail "ycr-core 禁止生产依赖 Spring/Servlet/Starter: ${dep}"
      ;;
  esac
done < <(runtime_dependencies "ycr-core/pom.xml")

# 校验 ycr-starter-security 独立边界：不得依赖 Sa-Token / Redis / Data-MP / Auth / RPC / Spring Security
while IFS= read -r dep; do
  case "${dep}" in
    sa-token*|redisson*|*redis*|mybatis*|ycr-starter-auth-satoken|ycr-starter-data-mp|ycr-starter-redis|ycr-starter-rpc|spring-security*)
      fail "ycr-starter-security 禁止生产依赖 ${dep}"
      ;;
  esac
done < <(runtime_dependencies "starters/ycr-starter-security/pom.xml")

# 校验 ycr-starter-auth-satoken 传递依赖 ycr-starter-security
if ! runtime_dependencies "starters/ycr-starter-auth-satoken/pom.xml" | grep -qx 'ycr-starter-security'; then
  fail "ycr-starter-auth-satoken 必须声明依赖 ycr-starter-security"
fi

# 校验不存在其他模块重复打包 com.ycr.framework.security.* 主代码
duplicate_security_sources="$(find starters ycr-core -path '*/src/main/java/com/ycr/framework/security/*.java' \
  -not -path 'starters/ycr-starter-security/*' 2>/dev/null || true)"
if [[ -n "${duplicate_security_sources}" ]]; then
  fail "发现 ycr-starter-security 之外的重复 security 主源码: ${duplicate_security_sources}"
fi

# 校验不存在已迁出或禁止引用的 RPC / Cloud 模块依赖
for pom in "${selected_poms[@]}"; do
  while IFS= read -r dep; do
    case "${dep}" in
      ycr-starter-rpc|ycr-cloud*|ycr-starter-cloud-*)
        fail "${pom} 禁止引用已迁出模块或 Cloud 依赖: ${dep}"
        ;;
    esac
  done < <(runtime_dependencies "${pom}")
done

# 校验 ycr-framework-bom 仅包含自有构件，不嵌套导入 ycr-platform-bom，且不含 RPC/Cloud
if grep -q 'ycr-platform-bom' build/ycr-framework-bom/pom.xml; then
  fail "ycr-framework-bom 不得嵌套导入 ycr-platform-bom"
fi
if grep -Eq 'ycr-starter-rpc|ycr-cloud|ycr-starter-cloud-' build/ycr-framework-bom/pom.xml; then
  fail "ycr-framework-bom 不得包含已迁出的 RPC 或 Cloud 坐标"
fi

expected_bom="$(
  for pom in "${selected_poms[@]}"; do
    artifact="$(project_artifact "$pom")"
    if [[ "$artifact" != ycr-framework-bom && "$artifact" != ycr-platform-bom ]]; then
      printf '%s\n' "$artifact"
    fi
  done | sort
)"
actual_bom="$(sed -n '/<dependencyManagement>/,/<\/dependencyManagement>/p' build/ycr-framework-bom/pom.xml \
  | sed -n 's:.*<artifactId>\(ycr-[^<]*\)</artifactId>.*:\1:p' | sort)"
[[ "$expected_bom" == "$actual_bom" ]] || fail "ycr-framework-bom 清单与 reactor 制品不一致"

business_module_count="$(printf '%s\n' "${expected_bom}" | wc -l | tr -d ' ')"
[[ "${business_module_count}" -eq 12 ]] || fail "P3 收口后业务模块数应为 12，实际为 ${business_module_count}"
echo "${business_module_count} 个业务模块架构边界、ycr-core 纯净性、ycr-starter-security 独立边界、解耦 BOM 与 parent relativePath 全部通过。"
