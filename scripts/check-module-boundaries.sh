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
    build/*|foundation/*|platform/*|extensions/*|incubator/*) ;;
    *) fail "根 reactor 模块不在约定架构分区: ${module}" ;;
  esac
done

selected_poms=()
for module in "${module_paths[@]}"; do
  selected_poms+=("$module/pom.xml")
  while IFS= read -r child; do
    [[ -f "$module/$child/pom.xml" ]] || fail "子模块不存在: $module/$child"
    selected_poms+=("$module/$child/pom.xml")
  done < <(sed -n 's:.*<module>\([^<]*\)</module>.*:\1:p' "$module/pom.xml")
done

while IFS= read -r pom; do
  parent_artifact="$(parent_artifact "${pom}")"
  [[ -z "${parent_artifact}" ]] && continue

  relative_path="$(parent_relative_path "${pom}")"
  [[ -z "${relative_path}" ]] && relative_path="../pom.xml"
  parent_pom="$(cd "$(dirname "${pom}")" && realpath "${relative_path}")"
  [[ -f "${parent_pom}" ]] || fail "parent relativePath 不存在: ${pom} -> ${relative_path}"

  actual_parent="$(project_artifact "${parent_pom}")"
  [[ "${actual_parent}" == "${parent_artifact}" ]] \
    || fail "parent 坐标不匹配: ${pom} 声明 ${parent_artifact}，实际 ${actual_parent}"
done < <(printf '%s\n' "${selected_poms[@]}")

module_layer() {
  local artifact="$1"
  local module

  for module in "${selected_poms[@]}"; do
    if [[ "$(project_artifact "$module")" == "${artifact}" ]]; then
      echo "${module%%/*}"
      return
    fi
  done
}

check_runtime_dependencies() {
  local pom="$1"
  local source_layer="$2"
  local dependency_artifact
  local dependency_layer

  while IFS= read -r dependency_artifact; do
    [[ -z "${dependency_artifact}" ]] && continue
    dependency_layer="$(module_layer "${dependency_artifact}")"
    if [[ -z "${dependency_layer}" ]]; then
      if [[ "$dependency_artifact" == ycr-* ]]; then
        fail "M0 制品依赖未迁移模块: $pom -> $dependency_artifact"
      fi
      continue
    fi

    case "${source_layer}:${dependency_layer}" in
      foundation:platform|foundation:extensions|foundation:incubator|platform:extensions|platform:incubator)
        fail "非法生产依赖 ${pom}: ${source_layer} -> ${dependency_layer} (${dependency_artifact})"
        ;;
      build:*|incubator:*|extensions:*|foundation:foundation|platform:foundation|platform:platform)
        ;;
    esac
  done < <(runtime_dependencies "${pom}")
}

for pom in "${selected_poms[@]}"; do
  case "${pom%%/*}" in
    foundation|platform|extensions) check_runtime_dependencies "$pom" "${pom%%/*}" ;;
    incubator) fail "M0 reactor 不允许实验模块: $pom" ;;
  esac
done

expected_bom="$(
  for pom in "${selected_poms[@]}"; do
    artifact="$(project_artifact "$pom")"
    if [[ "$artifact" != ycr-framework-bom && "$artifact" != ycr-starter-data ]]; then
      printf '%s\n' "$artifact"
    fi
  done | sort
)"
actual_bom="$(sed -n '/<dependencyManagement>/,/<\/dependencyManagement>/p' build/ycr-framework-bom/pom.xml \
  | sed -n 's:.*<artifactId>\(ycr-[^<]*\)</artifactId>.*:\1:p' | sort)"
[[ "$expected_bom" == "$actual_bom" ]] || fail "BOM 与 M0 reactor 制品清单不一致"

echo "M0 reactor、parent relativePath、生产依赖方向和 BOM 制品清单通过。"
