#!/usr/bin/env bash
set -euo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "${repo_root}"

revision="$(sed -n 's/^-Drevision=//p' .mvn/maven.config)"
if [[ -z "${revision}" ]]; then
  echo ".mvn/maven.config 缺少 -Drevision"
  exit 1
fi

for pom in pom.xml build/ycr-dependencies/pom.xml build/ycr-framework-bom/pom.xml; do
  declared="$(sed -n 's:.*<revision>\([^<]*\)</revision>.*:\1:p' "${pom}" | head -n 1)"
  if [[ "${declared}" != "${revision}" ]]; then
    echo "版本源不一致: ${pom}=${declared}, .mvn/maven.config=${revision}"
    exit 1
  fi
done

fixture_pom=scripts/external-consumer/pom.xml
fixture_revision="$(sed -n 's:.*<ycr.version>\([^<]*\)</ycr.version>.*:\1:p' "$fixture_pom")"
boot_version="$(sed -n 's:.*<spring-boot.version>\([^<]*\)</spring-boot.version>.*:\1:p' build/ycr-dependencies/pom.xml)"
fixture_boot="$(sed -n 's:.*<boot.version>\([^<]*\)</boot.version>.*:\1:p' "$fixture_pom")"
if [[ "$fixture_revision" != "$revision" || -z "$boot_version" || "$fixture_boot" != "$boot_version" ]]; then
  echo "独立消费应用的 YCR 或 Boot 版本与框架不一致"
  exit 1
fi

if [[ "${revision}" != *-SNAPSHOT ]]; then
  tag="v${revision}"
  tag_commit="$(git rev-list -n 1 "${tag}" 2>/dev/null || true)"
  if [[ -n "${tag_commit}" ]]; then
    if [[ "$(git rev-parse HEAD)" != "${tag_commit}" || -n "$(git status --porcelain)" ]]; then
      echo "版本 ${revision} 已由 ${tag} 固定，只能从对应的干净工作树构建"
      exit 1
    fi
  fi
fi

echo "版本一致性与不可变性契约通过。"
