# 如何验证 Framework 变更

[接入入口](../README.md) · [Agent 契约](../AGENT_CONTRACT.md) · [GitHub Actions 工作流](../.github/workflows/ci.yml)

## 单仓基础验证

使用 Java 21 和 Maven 3.9+，在 `ycr-framework` 根目录执行。以下检查对应 CI 的基础构建部分。需要在其他本地项目消费时，再用同一 Maven 仓执行 `mvn -B -ntp install`。

```bash
(
  set -e
  ./scripts/check-version-consistency.sh
  ./scripts/check-module-boundaries.sh
  ./scripts/check-test-method-names.sh
  ./scripts/check-module-maturity.sh
  mvn -B -ntp clean verify
  ./scripts/check-autoconfiguration-tests.sh
  ./scripts/check-dependency-convergence.sh
)
```

[版本脚本](../scripts/check-version-consistency.sh) 比对 [.mvn/maven.config](../.mvn/maven.config)、父 POM 和两个 BOM。非 SNAPSHOT 版本在本地已有对应 `v<revision>` 标签时，还要求 HEAD 等于标签提交且 `git status --porcelain` 为空。文档改动和未跟踪文件也会触发拒绝。复核历史版本应从对应标签的干净副本执行。后续提交即使只改文档，也要在发版前明确下一版本，不能移动旧标签。

## 需要外部服务的回归

基础构建成功不能证明下列用例已执行。按 [工作流](../.github/workflows/ci.yml) 对应作业依次准备依赖、执行测试和核验报告，测试类名单以该文件为准。

| 范围 | 环境与选择条件 | 必查结果 |
|---|---|---|
| Redis 与 Sa-Token | 专用 Redis 7.4，`YCR_REDIS_INTEGRATION_TESTS=true`，`YCR_TEST_REDIS_ADDRESS=redis://127.0.0.1:6379` | 两个模块的 `*RedisIntegrationTest` 均实际运行，含会话与幂等场景 |
| 租户与数据权限 | Docker 可用，`YCR_DIALECT_INTEGRATION_TESTS=true`，`YCR_TEST_DATABASE` 分别设为 `mysql` 和 `postgresql` | 两次分别核验 SQL 方言、定制拦截器、执行契约及真实授权代理的结果 |

逐次保留本轮 Surefire XML，按作业调用 [报告检查脚本](../scripts/verify-surefire-reports.sh)。缺报告、漏选测试或跳过时不得记录为通过。不要用上一次或另一种方言的报告补数。

## 三仓工作区与候选制品

只有同时具备三个仓库以及父目录编排脚本时才执行以下命令。脚本在工作区根目录，单独克隆 Framework 不包含它。

```bash
# 在包含 ycr-framework、ycr-cloud、ycr-admin 的父目录执行
bash scripts/ycr-workspace-verify.sh all

# 另行验证已准备好的候选 Maven 仓，按实际位置替换路径
YCR_CANDIDATE_REPO="$PWD/.local/candidates/1.0.0-rc1" bash scripts/ycr-workspace-verify.sh release
```

`all` 验证三仓当前源码联调。`release` 使用候选制品，覆盖 [三种 BOM 消费组合](../scripts/check-release-consumers.sh) 与 Admin 干净缓存消费。记录各仓提交、工作树差异、制品摘要和对应报告目录，分别给出结果。
