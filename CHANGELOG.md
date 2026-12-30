# Changelog

## Unreleased - 1.0.0-rc1

> 候选版本变更记录（`ycr-framework` 与 `ycr-cloud` 匹配同一候选版本；验收以工作区脚本实际运行结果为准）。

### Changed

- 底座升级并收敛为 Java 21 + Spring Boot 4.1.2 + Jackson 3，提供 `ycr-platform-bom`（可选）与 `ycr-framework-bom`（仅托管自有 12 个业务模块，不含 RPC、不反向导入 Cloud）。
- 拆分独立的 `ycr-starter-security`（零 Sa-Token/Redis/Data-MP 依赖），`ycr-starter-auth-satoken` 改为传递依赖 `ycr-starter-security`；认证适配与全局路由保护（`ycr.security.route-protection-enabled`、`ycr.security.permit-paths`）解耦。
- 明确业务接口显式返回 `R<T>`，ORM 持久化与查询直接使用 MyBatis-Plus 原生 `BaseMapper` / `LambdaQueryWrapper` / XML 与原生主键策略，`ycr-starter-data-mp` 聚焦 `BaseDO`、自动填充、`MpPageHelper`、多租户与结构化数据权限。
- 明确 `ycr-starter-redis`（`RedissonClient` 缺省跳过、显式 `enabled=true` 启动失败）、`ycr-starter-log`（统一 `@Log` 与按事务最终状态记录）及 `ycr-starter-encrypt`、`ycr-starter-storage`、`ycr-starter-api-doc` 可选组件边界。

### Removed

- 跨服务内部身份协议（`gateway-trust`/`mixed`、签名头、防重放、`AppContext`）与 `ycr-starter-rpc` 退出 `ycr-framework`，迁至独立仓库 `ycr-cloud`（`ycr-starter-cloud-context`、`ycr-starter-cloud-rpc`，其中 `AppContext` 仅保留 `appId`）。
- 退出 Web 全局响应包装、全局 XSS、通用 CORS 与通用 i18n（对应旧键显式设为 `true` 时触发启动快速失败）。
- 退出查询 DSL（`Query`）、自研 ID 生成器、`BaseMapperX`、`WrapperHelper` 与 `@MethodLog`。

### Security

- 已退役的云端信任配置（`ycr.context.security-mode`、`trust-headers`、`header-sign.*`）与远程权限旧键（`ycr.security.permission.mode`、`sensitive-permissions`）触发启动快速失败，阻断静默降级。
- 强化 `@Idempotent` 规范化摘要键（按应用/可信租户/可信主体隔离、标量 SpEL 失败直拒、事务边界条件释放）与 `@Log` 审计边界（`remoteAddr`、敏感头强制脱敏、异常仅保留类型与 TraceId）。
- 数据权限收敛为结构化谓词与 `Predicate.allowAll()` 显式放行，受治理表无匹配规则或缺少可信依据时 fail-closed；`ycr.api-doc.enabled=false` 时通过 Filter 阻断文档与 Swagger UI 并返回 404。

## Unreleased - 0.9.0-RC3-SNAPSHOT

### Added

- 独立的 OAuth2 Resource Server Starter，支持 JWT、Opaque Token、Claims 映射与 YCR 权限注解。

### Security

- MIXED 模式强制启用 Header HMAC 签名并配置密钥，阻断裸 Header 权限和租户注入。
- OAuth2 上下文桥接统一拒绝缺少 userId/username 的无效身份。
- YCR Bearer 处理器按固定 Bean 名称隔离，避免无关业务 Bean 改写 401/403/503 语义。
- JWT 算法配置在启动阶段拒绝不受支持的算法。

## 0.9.0-RC2 - 2026-08-01

### Added

- Sa-Token 生产闭环：显式启用、全局端点保护、memory/redis 会话存储、真实 Web/Redis 集成测试。

### Changed

- 认证模块更名为 ycr-starter-auth-satoken。
- 业务授权统一使用 YCR 注解与 PermissionChecker。
- 测试方法名统一为 ASCII lowerCamelCase。

### Security

- Redis 模式强制 auth-domain，并绑定 Sa-Token loginType，隔离共享 Redis 的认证命名空间。
- 标准 CORS preflight 绕过登录拦截器，实际业务请求继续校验认证。
- 默认认证依赖路径不包含 Spring Security 和 sa-token-jwt。
- 认证异常日志不记录 token 原文。

## 0.9.0-RC1 - 2026-07-31

首个企业后端生产基线候选版本。

### Added

- Redis 原子 nonce 防重放与签名上下文 fail-closed 自动配置。
- 企业级上下文、认证、权限、Feign、日志、Trace、数据权限与自动配置测试基线。
- MVC 与 DDD 两套脚手架适配的框架能力。
- 可执行的自动配置语义门禁和副作用能力契约。

### Security

- 上下文附加字段全部纳入 HMAC，阻断租户、应用和昵称字段篡改。
- 修复权限检查器异常降级和 mixed 模式身份/租户冲突漏检。
- 修复 nonce 在验签前消耗及时间戳溢出边界。
- 移除未生效的端点放行配置，避免错误安全假设。

完整审查结论见 [0.9.0-RC1 生产安全审查](https://github.com/ycr97/ycr-framework/blob/ef7c4b5d9ed3e6afa0652ae7116c78e5f76f89e8/docs/security-audit-0.9.0-RC1.md)。
