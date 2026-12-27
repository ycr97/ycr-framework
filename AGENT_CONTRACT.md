# YCR Framework Agent Contract

> 面向 Coding Agent 与团队开发者的精炼契约速查（Java 21 · Spring Boot 4.1.2 · Jackson 3 · `io.github.ycr97`）。
> 原则：**零私有魔术 DSL，核心安全红线由底座硬化兜底；常规业务优先编写直白显式的标准 Spring / MyBatis-Plus 代码。**

---

## 1. 坐标与 BOM

| 坐标 | 用途 |
| --- | --- |
| `io.github.ycr97:ycr-framework-bom` | **必选 import**：仅管理 YCR 自有 12 个业务模块版本（不含 RPC、不反向导入 Cloud），不劫持外部第三方版本 |
| `io.github.ycr97:ycr-platform-bom` | **可选 import**：一键对齐 Spring Boot 4.1.2、Jackson 3.1.8、MyBatis-Plus 3.5.18、Redisson 4.8.0、Sa-Token 1.46.0、AWS SDK 2.42.24、SpringDoc 3.1.1 |

## 2. 模块一览（12 个业务模块）

| 模块 | 职责与核心类 |
| --- | --- |
| `ycr-core` | 纯 Java 21 内核（零 Spring/Servlet）：`R<T>`、`BizException`/`SysException`/`ErrorCode`、`BaseEnum`、`PageQuery`/`PageResult`/`@Query`、`TreeUtils`/`BaseTreeDTO`、`AddGroup`/`UpdateGroup`/`DeleteGroup`、`@Mobile`/`@EnumValue`/`@ForbiddenContent` |
| `ycr-starter-context` | 本地上下文与链路追踪：`UserContext`/`TenantContext`/`AuthorizedOperationContext` 及对应 Holder、`YcrAspectOrder`、`ContextFilter`（公开 `DEFAULT_ORDER`、Filter 阶段 401 及身份恢复阶段依赖故障 `ContextResolutionErrorHandler` 扩展）、`ServletContextBinder`（仅消费已验证身份）、`UserContextResolver`/`UserContextResolverChain`/`ContextCredentialSkipPolicy`、`TraceFilter`/`TraceUtils`、`ContextTaskDecorator`/`ThreadContextAccessor`、`SpringContextHolder`、`YcrStartupDiagnostics` |
| `ycr-starter-json` | Jackson 3（`tools.jackson.*`）大整数转字符串、`BaseEnum` 序列化、日期格式、`JsonUtils`、`@JsonMask` 脱敏 |
| `ycr-starter-web` | `GlobalExceptionHandler`、`UnifiedResponseBodyAdvice`、CORS、XSS Filter、`I18nUtils`/`HeaderLocaleResolver`、`ServletUtils` |
| `ycr-starter-security` | 独立通用授权与统一入口保护（零 Sa-Token/Redis/Data-MP 依赖）：`@RequireLogin`/`@RequireRole`/`@RequireAnyRole`/`@RequirePermission`/`@RequireAnyPermission`、唯一 `AuthorizeAspect`（类+方法全叠加 + 栈式操作依据）、`PermissionChecker` SPI、`ContextPermissionChecker`、`SecurityUtils`、`SecurityAuthenticationInterceptor`、`ycr.security.permit-paths` |
| `ycr-starter-auth-satoken` | Sa-Token 本地认证适配（传递依赖 `ycr-starter-security`）：`SaTokenSessionManager`、严格三态 `SaTokenUserContextResolver`、`SaTokenExceptionHandler`、Redis 会话存储及本地 `TOKEN` 会话有效性校验（`SecuritySessionValidator`） |
| `ycr-starter-data-mp` | `BaseDO`、`BaseMapperX`、`AutoFillMetaObjectHandler`、`MpPageHelper`、`QueryWrapperHelper`、`YcrTenantLineHandler`、无跨帧共享缓存且严格区分可信授权依据（`DataScopeResolver.resolve`/`resolveAmbiguous`/`resolveTaskScope`）与普通附加收窄（`DataScopeContext.runWithScope`）的结构化 `And`/`Or`/`ALLOW_ALL` 数据权限（多资源域未声明域 fail-closed、跨资源域显式映射、非受治理表解析前短路、受治理表 fail-closed）、最终拦截器链序校验（`Tenant → DataPermission → Pagination`）、`IdGenerator` |
| `ycr-starter-encrypt` | 版本化 AES-GCM Envelope（`AesEncryptHandler`）、`KeyProvider` SPI（默认 `StaticKeyProvider`）、MyBatis `EncryptTypeHandler` |
| `ycr-starter-redis` | `RedisUtils`、`RedisLockUtils`、`@RateLimiter`（支持 `trusted-proxies` 与键 TTL）、`@Idempotent`（支持 SpEL / `Idempotency-Key` / 参数摘要） |
| `ycr-starter-log` | 统一 `@Log` 审计切面、`LogHandler` SPI、`LogJsonSupport` 脱敏、`IpRegionResolver` SPI、可选 Micrometer 错误计数 |
| `ycr-starter-storage` | `FileStorageService`（Local 路径穿越防护 / S3 兼容实现） |
| `ycr-starter-api-doc` | SpringDoc 3.x OpenAPI 自动配置 + `ycr.api-doc.enabled=false` 彻底阻断文档与 Swagger UI（返回 404） |

> 跨服务内部身份协议（`gateway-trust`/`mixed`、签名头、防重放、`AppContext`）与内部 HTTP RPC 客户端已退出 `ycr-framework` 主线，由 `ycr-cloud` 独立仓库通过扩展点提供。

## 3. 两级装配策略与统一 AOP 顺序

| 级别 | 规则 | 能力清单 |
| --- | --- | --- |
| **Level 1（注解/调用触发）** | 引入依赖即默认就绪（可显式 `enabled=false` 关闭） | `@RateLimiter`、`@Idempotent`、`@Require*`（`ycr.security.enabled`）、`@Log`、`@JsonMask`、`GlobalExceptionHandler`、`TraceFilter`、`AutoFill` |
| **Level 2（全局隐式副作用）** | **默认关闭**，必须显式配置 `enabled: true` | `ycr.security.route-protection-enabled`、`ycr.web.response.enabled`、`ycr.web.cors.enabled`、`ycr.protect.xss.enabled`、`ycr.tenant.enabled`、`ycr.data.permission.enabled`、`ycr.id.enabled`、`ycr.encrypt.enabled`、`ycr.auth.satoken.enabled`、`ycr.storage.enabled` |

统一 AOP 顺序常量（`YcrAspectOrder`）：`LogAspect(100)` → `RateLimiterAspect(200)` → `AuthorizeAspect(300)` → `DataPermissionAspect(400)` → `IdempotentAspect(500)` → Spring Transaction(`LOWEST_PRECEDENCE`)。

## 4. 关键配置键速查

```yaml
ycr:
  security:
    enabled: true                        # Level 1：@Require* 授权切面默认就绪
    route-protection-enabled: false      # Level 2：全局 MVC 路由认证拦截器，显式开启
    permit-paths:                        # 公开路径（不自动豁免无效 Token）
      - /error
  web:
    response.enabled: false              # 全局 R<T> 自动包装
    cors.enabled: false
  protect.xss.enabled: false
  tenant:
    enabled: false
    ignore-tables: []
  data.permission:
    enabled: false
    governed-tables: []                  # 开启时必填且与 DataPermissionRule 严格一致，无匹配命令/Mapper 均 fail-closed
  id:
    enabled: false
    worker-id: 0                         # 开启时必填 (0~31)
    datacenter-id: 0                     # 开启时必填 (0~31)
  encrypt:
    enabled: false
    current-key-id: default
    keys: {}                             # 或注册自定义 KeyProvider Bean
  ratelimiter:
    enabled: true
    trusted-proxies: []                  # 仅信任网关 IP 时才读 X-Forwarded-For
  idempotent:
    enabled: true
    idempotency-header: Idempotency-Key
  auth.satoken:
    enabled: false
    session-store: memory                # memory | redis（redis 模式缺失 Redisson fail-fast）
    auth-domain: default
  storage:
    enabled: false
    type: local                          # local | s3
  api-doc:
    enabled: true                        # 生产环境设为 false 彻底关闭端点并 404
```

### P2 / P3 安全配置迁移说明（必读）

1. **认证适配与全局入口保护已分离**：仅配置 `ycr.auth.satoken.enabled=true` 不再自动开启全局路由登录保护，需显式开启 `ycr.security.route-protection-enabled=true` 并将公开路径迁至 `ycr.security.permit-paths`（旧键 `ycr.auth.satoken.permit-paths` 与 `endpoint-policy` 触发启动失败）。
2. **远程/混合权限模式已退役**：旧键 `ycr.security.permission.mode` 与 `sensitive-permissions` 已触发启动失败，禁止静默降级为本地权限检查。
3. **云端上下文信任配置已退出 Framework**：旧键 `ycr.context.security-mode`（含 `gateway-trust`/`mixed`/`token-verify`）、`ycr.context.trust-headers` 与 `ycr.context.header-sign.*` 均触发启动快速失败；本地应用请直接移除旧键，微服务内部信任模式迁往 `ycr-cloud`。
4. **身份解析三态与重新登录例外**：携带格式错误、过期、已撤销或版本失效凭据时（包含普通公开路径），Filter 层直接返回 401；仅业务应用通过 `ContextCredentialSkipPolicy` 精确声明的重新登录入口（如 `POST /api/admin/auth/login`）可跳过残留旧 Token，仍须完整校验本次登录凭据。

## 5. Coding Agent 不可触碰的 7 条红线

1. **Jackson 3 包路径**：本底座基于 Spring Boot 4.1 + Jackson 3，序列化/反序列化请使用 `tools.jackson.databind.*`，仅注解使用 `com.fasterxml.jackson.annotation.*`。
2. **数据权限行范围放行**。角色级全量范围必须返回 `Predicate.allowAll()`（仅放开当前层行范围，保留租户、原 WHERE 与外层约束）。禁止用 `Predicate.skip()`、`Raw("1=1")` 或内层 `@DataPermissionIgnore` 替代 `ALL`。受治理表无匹配命令/Mapper、全 `SKIP` 或歧义操作缺少可信依据时拒绝访问。同帧嵌套 `runWithOperationBasis` 只能复用相同权限码，额外收窄使用 `runWithScope`。
3. **防 SQL 注入**：数据权限规则优先使用 `Predicate.in(col, values)` / `Predicate.eq(col, val)` / `Predicate.and(...)` / `Predicate.or(...)`；`new Predicate.Raw(...)` 仅作逃生口，严禁拼接请求入参。
4. **匿名/未登录 DataScope**：实现 `DataScopeResolver` 时，未登录或无有效角色须返回空范围或 `Predicate.deny()`，不得伪造放行。
5. **不伪造上下文**：禁止在业务 Controller 直接信任 `X-User-Id` / `X-Tenant-Id` / `X-Tenant-Code` 裸头，统一从 `UserContextHolder` / `TenantContextHolder` 读取。
6. **MyBatis-Plus 拦截器链序**：自定义 `MybatisPlusInterceptor` 必须满足 `TenantLineInnerInterceptor → DataPermissionInterceptor → PaginationInnerInterceptor`，禁止重复注册安全插件。
7. **禁止在 `ycr-core` 或客户端契约模块引入 Spring / Servlet / ORM 依赖**：`*-client` 与纯领域模块只依赖 `ycr-core`。
