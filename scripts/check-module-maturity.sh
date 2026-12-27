#!/usr/bin/env bash
set -euo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "${repo_root}"

if [[ -d incubator ]]; then
  while IFS= read -r pom; do
    if ! grep -Eq '<ycr\.module\.maturity>experimental</ycr\.module\.maturity>' "${pom}"; then
      echo "实验性模块缺少 maturity 标记: ${pom}"
      exit 1
    fi
    if ! grep -Eq '<description>\[Experimental\]' "${pom}"; then
      echo "实验性模块 POM description 缺少标记: ${pom}"
      exit 1
    fi
  done < <(find incubator -name pom.xml -type f | sort)
fi

while IFS= read -r pom; do
  case "${pom}" in
    incubator/*)
      ;;
    *)
      echo "活跃主线模块不得依赖已退出或实验性模块: ${pom}"
      exit 1
      ;;
  esac
done < <(find . -name pom.xml -type f -not -path '*/target/*' -exec grep -El \
  '<artifactId>ycr-starter-(crud|sdk|business|ddd[^<]*|captcha|validation|cache|mq-rocketmq|auth-oauth2|rpc|cloud-[^<]*)</artifactId>' {} + | sed 's#^\./##')

echo "模块成熟度与依赖边界契约通过。"
