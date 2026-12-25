#!/usr/bin/env bash
set -euo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "${repo_root}"

revision="$(sed -n 's/^-Drevision=//p' .mvn/maven.config)"
if [[ -z "${revision}" ]]; then
  echo ".mvn/maven.config 缺少 -Drevision"
  exit 1
fi
if [[ "${ALLOW_SNAPSHOT_CHECK:-false}" != "true" && "${revision}" == *-SNAPSHOT ]]; then
  echo "Maven Central 禁止发布 Snapshot 版本: ${revision}"
  exit 1
fi

expected_tag="v${revision}"
if [[ "${REQUIRE_RELEASE_TAG:-false}" == "true" ]]; then
  release_tag="${RELEASE_TAG:-${GITHUB_REF_NAME:-}}"
  if [[ -z "${release_tag}" ]]; then
    release_tag="$(git describe --exact-match --tags HEAD 2>/dev/null || true)"
  fi
  if [[ "${release_tag}" != "${expected_tag}" ]]; then
    echo "发布 Tag 不匹配: expected=${expected_tag}, actual=${release_tag:-<none>}"
    exit 1
  fi
  if [[ "$(git cat-file -t "refs/tags/${release_tag}")" != "tag" ]]; then
    echo "发布 Tag 必须是 annotated/signed tag: ${release_tag}"
    exit 1
  fi
  tag_commit="$(git rev-parse "${release_tag}^{commit}")"
  if [[ "${tag_commit}" != "$(git rev-parse HEAD)" ]]; then
    echo "发布 Tag ${release_tag} 未指向当前 HEAD"
    exit 1
  fi
fi

./scripts/check-version-consistency.sh
./scripts/check-module-boundaries.sh

if [[ ! -f LICENSE ]] || ! grep -q 'Apache License' LICENSE; then
  echo "缺少 Apache-2.0 LICENSE"
  exit 1
fi

metadata_poms=(pom.xml build/ycr-platform-bom/pom.xml build/ycr-framework-bom/pom.xml)
for pom in "${metadata_poms[@]}"; do
  for element in url licenses developers scm; do
    if ! grep -q "<${element}>" "${pom}"; then
      echo "Maven Central 元数据缺失: ${pom} <${element}>"
      exit 1
    fi
  done
done

while IFS= read -r pom; do
  if ! grep -q '<name>' "${pom}"; then
    echo "Maven Central 元数据缺失: ${pom} <name>"
    exit 1
  fi
  if ! grep -q '<description>' "${pom}"; then
    echo "Maven Central 元数据缺失: ${pom} <description>"
    exit 1
  fi
done < <(find . -name pom.xml -not -path '*/target/*' -not -path './scripts/external-consumer/*' -print | sort)

for artifact in maven-source-plugin maven-javadoc-plugin maven-gpg-plugin central-publishing-maven-plugin; do
  if ! grep -R -q "<artifactId>${artifact}</artifactId>" pom.xml build/ycr-platform-bom/pom.xml build/ycr-framework-bom/pom.xml; then
    echo "Maven Central 发布插件缺失: ${artifact}"
    exit 1
  fi
done

echo "Maven Central 发布契约通过: ${revision}"
