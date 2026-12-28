# YCR Framework Agent Contract

> 面向 Coding Agent 与开发者的精炼契约速查（Java 21 · Spring Boot 4.1.2 · Jackson 3 · `io.github.ycr97`）。
> 状态：`ycr-framework` 与 `ycr-cloud` 处于 **`1.0.0-rc1` 发布候选准备阶段**。
> 原则：**零私有魔术 DSL，核心安全红线由底座硬化兜底；常规业务优先编写直白显式的标准 Spring / MyBatis-Plus 代码。**

---

## 1. 坐标、BOM 与三仓边界

| 坐标 | 用途与消费关系 |
| --- | --- |
| `io.github.ycr97:ycr-framework-bom` | **必选 import**：仅管理 Framework 自有 12 个业务模块（不含 RPC、不嵌套导入 Platform/Cloud） |
| `io.github.ycr97:ycr-platform-bom` | **可选 import**：对齐 Spring Boot 4.1.2、Jackson 3.1.8、MyBatis-Plus 3.5.18、Redisson 4.8.0、Sa-Token 1.46.0、AWS SDK 2.42.24、SpringDoc 3.1.1 |
| 关联仓库消费方式 | `ycr-cloud`（`ycr-starter-cloud-context`、`ycr-starter-cloud-rpc`）经 `ycr-platform-bom` + `ycr-cloud-bom`（传递导入 `ycr-framework-bom`）消费，其中 `AppContext` 仅含 `appId`；`ycr-admin` 消费 `ycr-platform-bom` + `ycr-framework-bom` |

## 2. 模块一览（12 个业务模块，含独立 security，不含 rpc）

| 模块 | 职责与核心类 |
| --- | --- |
| `ycr-core` | 纯 Java 21 内核（零 Spring/Servlet）：`R<T>`、`BizException`/`SysException`/`ErrorCode`、`BaseEnum`、`PageQuery`/`PageResult`、`TreeUtils`/`BaseTreeDTO`、`@Mobile`/`@EnumValue`/`@ForbiddenContent`（无 Query DSL、无自研 ID） |
| `ycr-starter-context` | 本地上下文与链路追踪：`UserContext`/`TenantContext`/`AuthorizedOperationContext` 及 Holder、`YcrAspectOrder`、`ContextFilter`（公开 `DEFAULT_ORDER`、Filter 阶段 401 与 `ContextResolutionErrorHandler`）、`ServletContextBinder`、`UserContextResolver`/`UserContextResolverChain`/`ContextCredentialSkipPolicy`、`TraceFilter`/`TraceUtils`、`ContextTaskDecorator`/`ThreadContextAccessor`、`SpringContextHolder`、`YcrStartupDiagnostics` |
| `ycr-starter-json` | Jackson 3（`tools.jackson.*`）大整数转字符串、`BaseEnum` 序列化、日期格式、`JsonUtils`、`@JsonMask` 脱敏 |
| `ycr-starter-web` | `GlobalExceptionHandler`（`SysException` 返回安全错误码与通用提示，不回显内部 message）、`ServletUtils`；业务接口显式返回 `R<T>` |
| `ycr-starter-security` | 独立通用授权与统一入口保护（零 Sa-Token/Redis/Data-MP 依赖）：`@RequireLogin`/`@RequireRole`/`@RequireAnyRole`/`@RequirePermission`/`@RequireAnyPermission`、唯一 `AuthorizeAspect`（类+方法全叠加 + 栈式操作依据）、`PermissionChecker` SPI、`ContextPermissionChecker`、`SecurityUtils`、`SecurityAuthenticationInterceptor`、`ycr.security.permit-paths` |
| `ycr-starter-auth-satoken` | Sa-Token 本地认证适配（传递依赖 `ycr-starter-security`）：`SaTokenSessionManager`、严格三态 `SaTokenUserContextResolver`、`SaTokenExceptionHandler`、Redis 会话存储及本地 `TOKEN` 会话有效性校验（`SecuritySessionValidator`） |
| `ycr-starter-data-mp` | `BaseDO`、`AutoFillMetaObjectHandler`、`MpPageHelper`、`YcrTenantLineHandler`、结构化 `And`/`Or`/`ALLOW_ALL` 数据权限（`DataScopeResolver`/`DataScopeContext.runWithScope`，多资源域未声明域 fail-closed、非受治理表短路、受治理表 fail-closed）与拦截器链序校验（`Tenant → DataPermission → Pagination`）；查询用 MP 原生 `BaseMapper`/`LambdaQueryWrapper`/XML，主键沿用自增或 MP 原生 `@TableId` |
| `ycr-starter-encrypt` | 版本化 AES-GCM Envelope（`AesEncryptHandler`）、`KeyProvider` SPI（默认 `StaticKeyProvider`）、MyBatis `EncryptTypeHandler`（仅支持 AES，兼容只读解密历史 AES-CBC） |
| `ycr-starter-redis` | `RedisUtils`、`RedisLockUtils`、`@RateLimiter`（`trusted-proxies` 与键 TTL）、`@Idempotent`（SpEL / `Idempotency-Key` / 简单 Record 指纹与事务边界协同） |
| `ycr-starter-log` | 统一 `@Log` 操作审计（已退出 `@MethodLog`）、`LogHandler` SPI、`LogJsonSupport` 脱敏、`IpRegionResolver` SPI、按事务最终状态记录、可选 Micrometer 错误计数 |
| `ycr-starter-storage` | `FileStorageService`（Local 路径穿越防护 / S3 兼容实现，`software.amazon.awssdk:s3` 为可选依赖） |
| `ycr-starter-api-doc` | SpringDoc 3.x OpenAPI 自动配置 + `ycr.api-doc.enabled=false` 由 `ApiDocDisabledFilter` 彻底阻断文档与 Swagger UI（返回 404） |

> 跨服务内部身份协议（`gateway-trust`/`mixed`、签名头、防重放、`AppContext`）与内部 HTTP RPC 客户端已退出 `ycr-framework`，由独立仓库 `ycr-cloud` 提供。

## 3. 两级装配策略与统一 AOP 顺序

| 级别 | 规则 | 能力清单 |
| --- | --- | --- |
| **Level 1（注解/调用触发）** | 满足前置条件时默认装配，开关以各模块配置为准 | `ycr.cache.enabled`、`@RateLimiter`、`@Idempotent`、`@Require*`（`ycr.security.enabled`）、`@Log`（`ycr.log.enabled`）、`@JsonMask`、`GlobalExceptionHandler`、`TraceFilter`、`ycr.data.mp.auto-fill-enabled`/`pagination-enabled`、`ycr.api-doc.enabled` |
| **Level 2（全局隐式副作用）** | **默认关闭**，必须显式配置 `enabled: true` | `ycr.security.route-protection-enabled`、`ycr.tenant.enabled`、`ycr.data.permission.enabled`、`ycr.encrypt.enabled`、`ycr.auth.satoken.enabled`、`ycr.storage.enabled` |

统一 AOP 顺序（`YcrAspectOrder`）：`LogAspect(100)` → `RateLimiterAspect(200)` → `AuthorizeAspect(300)` → `DataPermissionAspect(400)` → `IdempotentAspect(500)` → Spring Transaction(`LOWEST_PRECEDENCE`)。

## 4. 关键配置键、退出能力与组件边界

```yaml
ycr:
  security:
    enabled: true                        # Level 1：@Require* 授权切面默认就绪
    route-protection-enabled: false      # Level 2：全局 MVC 路由认证拦截器，显式开启
    permit-paths: [/error]               # 公开路径（不豁免无效 Token）
  tenant:
    enabled: false
    ignore-tables: []
  data.permission:
    enabled: false
    governed-tables: []                  # 开启时必填且与 DataPermissionRule 一致，无匹配均 fail-closed
  encrypt:
    enabled: false
    current-key-id: default
    keys: {}                             # 或 ycr.encrypt.aes-key（两者互斥）或自定义 KeyProvider Bean
  cache.enabled: true                    # 缺 RedissonClient 默认跳过，显式 true 则启动失败
  ratelimiter:
    enabled: true
    key-prefix: ycr:ratelimiter
    trusted-proxies: []                  # 仅命中可信代理 IP 时才读 X-Forwarded-For
  idempotent:
    enabled: true
    key-prefix: ycr:idempotent
    idempotency-header: Idempotency-Key
  log:
    enabled: true
    async: false                         # 默认同步输出到 SLF4J；默认仅采集 IP_ADDRESS
  auth.satoken:
    enabled: false
    session-store: memory                # memory | redis（redis 模式缺失 RedissonClient 或 auth-domain 失败）
    # auth-domain: orders                # Redis 会话必须显式指定认证域
  storage:
    enabled: false
    type: local                          # local（须配 local.path）| s3（须引 awssdk:s3 并配 bucket/凭据）
    max-file-size: 100MB
  api-doc:
    enabled: true                        # 生产环境设为 false 彻底阻断文档与 Swagger UI 并返回 404
```

### P2 / P3 / P5 迁移与已退出能力（必读）

1. **认证与入口保护分离**：`ycr.auth.satoken.enabled=true` 不再自动开启全局路由保护，须显式开启 `ycr.security.route-protection-enabled=true` 并将公开路径迁至 `ycr.security.permit-paths`（旧键 `ycr.auth.satoken.permit-paths`、`endpoint-policy` 触发启动失败）。
2. **远程权限与云端信任配置已退出 Framework**：旧键 `ycr.security.permission.mode`、`sensitive-permissions` 与 `ycr.context.security-mode` / `trust-headers` / `header-sign.*` 均触发启动快速失败；本地应用移除旧键，跨服务模式迁往 `ycr-cloud`。
3. **身份三态与重新登录例外**：携带无效/过期/撤销凭据时（含普通公开路径），Filter 直接返回 401；仅 `ContextCredentialSkipPolicy` 精确声明的登录入口可跳过旧 Token，且仍须校验本次登录凭据。
4. **P5 退出能力与替代**：
   - Web 退出响应包装、XSS、CORS、通用 i18n：`ycr.web.response.enabled`、`ycr.web.cors.enabled`、`ycr.protect.xss.enabled`、`ycr.i18n.enabled` 显式设为 `true` 启动快速失败（`false` 或未配置不报错）。业务接口显式返回 `R<T>`，协议回调保留原始响应；CORS 用 `WebMvcConfigurer`，i18n 用 Spring `MessageSource`/`LocaleResolver`，XSS 按场景做校验/清洗/编码。
   - Data/Core 退出 `Query` DSL、自研 ID、`BaseMapperX`、`WrapperHelper`：持久化与查询直接使用 MP 原生 `BaseMapper` / `LambdaQueryWrapper` / XML，主键沿用数据库自增或 MP 原生 `@TableId`，分页用 `MpPageHelper`。
   - Log 退出 `@MethodLog`：统一使用 `@Log`。

### Redis / Log / 可选组件边界

- **Redis（`ycr-starter-redis`）**：`ycr.cache.enabled`、`ycr.ratelimiter.enabled`、`ycr.idempotent.enabled` 存在 `RedissonClient` 时装配；缺 `RedissonClient` 默认跳过并记诊断，显式 `enabled=true` 时启动失败。`RedisUtils` 关闭时仅解绑不代关客户端。共享 Redis 各应用须配置不同 `spring.application.name` 或独立键前缀，升级后键格式变更，避免新旧实例在防重窗口混跑。`@RateLimiter` 令牌桶键自动设置最小 60s（或 `2*interval`）TTL。`@Idempotent` 键优先级：显式标量 SpEL（失败/空值直拒不回退）→ 最长 128 字符 `Idempotency-Key` → 标量/枚举/时间类型/单层简单 Record 指纹（文件、流、集合、复杂 DTO 须显式给键）；主体仅取已验证上下文；放在对应写事务 Service 入口，手工事务管理器须接入 Spring `TransactionExecutionListener` Bean，仅确认回滚条件释放，提交或结果不明保留至 TTL，关键写入仍需业务唯一约束。
- **Log（`ycr-starter-log`）**：仅取容器 `remoteAddr`（反代清洗由部署方负责）；强制脱敏 `Authorization`/`Cookie`/`X-Api-Key`/`Idempotency-Key` 等头，其余敏感字段通过 `ycr.log.sensitive-keys` 扩展；异常仅保留类型与 TraceId，不记凭据与原文；存在事务时延后至 `afterCompletion` 按最终状态交给 LogHandler。
- **可选组件**：`ycr-starter-encrypt` 启用时须配置 `keys` 或 `aes-key`（互斥）或自定义 `KeyProvider`/`EncryptHandler` Bean，并在实体字段/ResultMap 显式指定 `EncryptTypeHandler`；`ycr-starter-storage` 启用 `local` 须配 `ycr.storage.local.path`，启用 `s3` 须显式引入 `software.amazon.awssdk:s3` 并配置 `bucket` 与凭据（或自定义 `S3Client`/`FileStorageService`），缺依赖或不支持类型启动失败；`ycr-starter-api-doc` 生产环境务必设 `ycr.api-doc.enabled=false`。

每个防重注解只覆盖一笔业务操作。多笔独立交易应分别控制幂等性。

### Controller 示例（显式 `R<T>`，查询交由 Service 和 Mapper）

```java
@GetMapping("/api/items/{id}")
@RequirePermission("item:read")
@Log(module = "item", value = "读取条目")
public R<ItemDTO> getItem(@PathVariable Long id) {
    return R.ok(itemService.getItem(id));
}
```

## 5. Coding Agent 不可触碰的 7 条红线

1. **Jackson 3 包路径**：序列化/反序列化使用 `tools.jackson.databind.*`，仅注解使用 `com.fasterxml.jackson.annotation.*`。
2. **数据权限行范围放行**：角色级全量范围必须返回 `Predicate.allowAll()`（仅放开当前层行范围，保留租户、原 WHERE 与外层约束）；禁止用 `Predicate.skip()`、`Raw("1=1")` 或内层 `@DataPermissionIgnore` 替代 `ALL`；受治理表无匹配命令或 Mapper、全 `SKIP` 或歧义操作缺少可信依据时拒绝访问。同帧嵌套 `runWithOperationBasis` 只能复用相同权限码，额外收窄使用 `runWithScope`。
3. **防 SQL 注入**：数据权限规则优先使用 `Predicate.in`/`eq`/`and`/`or`；`new Predicate.Raw(...)` 仅作逃生口，严禁拼接请求入参。
4. **范围与谓词**：`DataScopeResolver` 返回 `DataScope`。缺少可信授权依据时拒绝访问，行过滤规则需要显式拒绝时返回 `Predicate.deny()`。
5. **不伪造上下文**：禁止在业务 Controller 直接信任 `X-User-Id` / `X-Tenant-Id` / `X-Tenant-Code` 裸头，统一从 `UserContextHolder` / `TenantContextHolder` 读取。
6. **MyBatis-Plus 拦截器链序**：自定义 `MybatisPlusInterceptor` 必须满足 `TenantLineInnerInterceptor → DataPermissionInterceptor → PaginationInnerInterceptor`，禁止重复注册安全插件。
7. **禁止污染 `ycr-core` 与契约模块**：`ycr-core` 与 `*-client` 不得引入 Spring / Servlet / ORM 依赖。

## 6. 工作区验证命令

```bash
scripts/ycr-workspace-verify.sh all
# 已有平台 + Framework、Platform + Framework、Platform + Cloud。将路径替换为实际候选目录。
YCR_CANDIDATE_REPO="$PWD/.local/candidates/1.0.0-rc1" scripts/ycr-workspace-verify.sh release
```
