# YCR Framework Agent Contract

> 面向 Coding Agent 与团队开发者的精炼契约速查（Java 21 · Spring Boot 4.1.2 · Jackson 3 · `io.github.ycr97`）。
> 原则：**零私有魔术 DSL，核心安全红线由底座硬化兜底；常规业务优先编写直白显式的标准 Spring / MyBatis-Plus 代码。**

---

## 1. 坐标与 BOM

| 坐标 | 用途 |
| --- | --- |
| `io.github.ycr97:ycr-framework-bom` | **必选 import**：仅管理 YCR 自有模块版本（P2 过渡期含独立 `ycr-starter-security` 共 13 业务模块，P3 移出 RPC 后收口为 12 模块），不劫持外部第三方版本 |
| `io.github.ycr97:ycr-platform-bom` | **可选 import**：一键对齐 Spring Boot 4.1.2、Jackson 3.1.8、MyBatis-Plus 3.5.18、Redisson 4.8.0、Sa-Token 1.46.0、AWS SDK 2.42.24、SpringDoc 3.1.1 |

## 2. 模块一览（P2：独立 Security）

| 模块 | 职责与核心类 |
| --- | --- |
| `ycr-core` | 纯 Java 内核（零 Spring/Servlet）：`R<T>`、`BizException`/`SysException`/`ErrorCode`、`BaseEnum`、`PageQuery`/`PageResult`/`@Query`、`TreeUtils`/`BaseTreeDTO`、`AddGroup`/`UpdateGroup`/`DeleteGroup`、`@Mobile`/`@EnumValue`/`@ForbiddenContent` |
| `ycr-starter-context` | `UserContextHolder`/`TenantContextHolder`/`AppContextHolder`/`AuthorizedOperationContextHolder`、`YcrAspectOrder`、`ContextFilter`（公开 `DEFAULT_ORDER`）、`TraceFilter`/`TraceUtils`、`ContextTaskDecorator`、`SpringContextHolder`、`ContextHeaderSigner`、`YcrStartupDiagnostics` |
| `ycr-starter-json` | Jackson 3（`tools.jackson.*`）大整数转字符串、`BaseEnum` 序列化、日期格式、`JsonUtils`、`@JsonMask` 脱敏 |
| `ycr-starter-web` | `GlobalExceptionHandler`、`UnifiedResponseBodyAdvice`、CORS、XSS Filter、`I18nUtils`/`HeaderLocaleResolver`、`ServletUtils` |
| `ycr-starter-data-mp` | `BaseDO`、`BaseMapperX`、`AutoFillMetaObjectHandler`、`MpPageHelper`、`QueryWrapperHelper`、`YcrTenantLineHandler`、结构化数据权限（`DataScopeResolver`/`DataPermissionRule`/`Predicate`/`@DataPermissionIgnore`）、`IdGenerator`（雪花 ID） |
| `ycr-starter-encrypt` | 版本化 AES-GCM Envelope（`AesEncryptHandler`）、`KeyProvider` SPI（默认 `StaticKeyProvider`）、MyBatis `EncryptTypeHandler` |
| `ycr-starter-redis` | `RedisUtils`、`RedisLockUtils`、`@RateLimiter`（支持 `trusted-proxies` 与键 TTL）、`@Idempotent`（支持 SpEL / `Idempotency-Key` / 参数摘要） |
| `ycr-starter-security` | 独立通用授权与统一入口保护（零 Sa-Token/Redis/Data-MP 依赖）：`@RequireLogin`/`@RequireRole`/`@RequireAnyRole`/`@RequirePermission`/`@RequireAnyPermission`、唯一 `AuthorizeAspect`（类+方法全叠加 + 操作依据压栈）、`PermissionChecker` SPI、`ContextPermissionChecker`、`SecurityUtils`、`SecurityAuthenticationInterceptor`、`ycr.security.permit-paths` |
| `ycr-starter-auth-satoken` | Sa-Token 本地认证适配（传递依赖 `ycr-starter-security`）：`SaTokenSessionManager`、`SaTokenUserContextResolver`、`SaTokenExceptionHandler`、Redis 会话存储及本地 `TOKEN` 会话有效性校验（`SecuritySessionValidator`） |
| `ycr-starter-log` | 统一 `@Log` 审计切面、`LogHandler` SPI、`LogJsonSupport` 脱敏、`IpRegionResolver` SPI、可选 Micrometer 错误计数 |
| `ycr-starter-rpc` | Spring Boot 4 原生 `RestClient`/`@HttpExchange` 工厂（`YcrRpcClientFactory`，P3 迁往 `ycr-cloud`） |
| `ycr-starter-storage` | `FileStorageService`（Local 路径穿越防护 / S3 兼容实现） |
| `ycr-starter-api-doc` | SpringDoc 3.x OpenAPI 自动配置 + `ycr.api-doc.enabled=false` 彻底阻断文档与 Swagger UI（返回 404） |

## 3. 两级装配策略与统一 AOP 顺序

| 级别 | 规则 | 能力清单 |
| --- | --- | --- |
| **Level 1（注解/调用触发）** | 引入依赖即默认就绪（可显式 `enabled=false` 关闭） | `@RateLimiter`、`@Idempotent`、`@Require*`（`ycr.security.enabled`）、`@Log`、`@JsonMask`、`GlobalExceptionHandler`、`TraceFilter`、`AutoFill` |
| **Level 2（全局隐式副作用）** | **默认关闭**，必须显式配置 `enabled: true` | `ycr.security.route-protection-enabled`、`ycr.web.response.enabled`、`ycr.web.cors.enabled`、`ycr.protect.xss.enabled`、`ycr.tenant.enabled`、`ycr.data.permission.enabled`、`ycr.id.enabled`、`ycr.encrypt.enabled`、`ycr.auth.satoken.enabled`、`ycr.storage.enabled`、`ycr.rpc.context-pass-enabled` |

统一 AOP 顺序常量（`YcrAspectOrder`）：`LogAspect(100)` → `RateLimiterAspect(200)` → `AuthorizeAspect(300)` → `DataPermissionAspect(400)` → `IdempotentAspect(500)` → Spring Transaction(`LOWEST_PRECEDENCE`)。

启动就绪后控制台会输出一行 `[YCR] securityMode=... | opt-in enabled=[...] | opt-in disabled=[...]` 诊断日志。

## 4. 关键配置键速查

```yaml
ycr:
  security:
    enabled: true                        # Level 1：@Require* 授权切面默认就绪
    route-protection-enabled: false      # Level 2：全局 MVC 路由认证拦截器，显式开启
    permit-paths:                        # 公开路径（已从 ycr.auth.satoken.permit-paths 迁入，旧键触发启动失败）
      - /error
  context:
    security-mode: token-verify          # token-verify（单体/边界）| gateway-trust（内部微服务）| mixed
    header-sign:
      enabled: true
      secret: ${YCR_CONTEXT_SIGN_SECRET} # 启用签名时必填（>=32 字节）
      audience: ${spring.application.name}
  web:
    response.enabled: false              # 全局 R<T> 自动包装
    cors.enabled: false
  protect.xss.enabled: false
  tenant:
    enabled: false
    ignore-tables: []
  data.permission:
    enabled: false
    governed-tables: []                  # 开启时必填且与 DataPermissionRule 严格一致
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
    store-type: memory                   # memory | redis（redis 模式缺失 Redisson fail-fast）
    auth-domain: default
  rpc:
    context-pass-enabled: false
    internal-clients: []                 # 严格白名单，绝不向外部服务透传身份头
    token-pass-enabled: false
  storage:
    enabled: false
    type: local                          # local | s3
  api-doc:
    enabled: true                        # 生产环境设为 false 彻底关闭端点并 404
```

### P2 安全配置迁移说明（必读）

1. **认证适配与全局入口保护已分离**：仅配置 `ycr.auth.satoken.enabled=true` **不再自动开启全局路由登录保护**。需要整站默认鉴权的应用必须同时显式开启：
   ```yaml
   ycr:
     security:
       enabled: true
       route-protection-enabled: true
       permit-paths:
         - /error
     auth:
       satoken:
         enabled: true
   ```
2. **公开路径与端点策略迁移**：旧键 `ycr.auth.satoken.permit-paths` 与 `ycr.auth.satoken.endpoint-policy` 已下线并触发启动失败（且绝不与新键合并）；请统一迁至 `ycr.security.permit-paths` 与 `ycr.security.route-protection-enabled`。
3. **远程/混合权限模式已退役**：旧键 `ycr.security.permission.mode`（含 `CONTEXT`/`REMOTE`/`MIXED`）及 `ycr.security.permission.sensitive-permissions` 已从 `ycr-starter-security` 正式主线退役并触发启动快速失败，防止旧远程策略静默退化为本地权限判断。如需远程权限校验，请移除旧键并显式注册自定义 `PermissionChecker` SPI Bean。

## 5. Coding Agent 不可触碰的 7 条红线

1. **Jackson 3 包路径**：本底座基于 Spring Boot 4.1 + Jackson 3，序列化/反序列化请使用 `tools.jackson.databind.*`，仅注解使用 `com.fasterxml.jackson.annotation.*`。
2. **数据权限超管放行**：超管或定时任务跳过行级过滤必须使用 `@DataPermissionIgnore`，**严禁**在 `DataPermissionRule` 中让所有规则返回 `Predicate.skip()`（受治理表全 Skip 会触发 fail-closed 兜底 `1=0`）。
3. **防 SQL 注入**：数据权限规则优先使用 `Predicate.in(col, values)` / `Predicate.eq(col, val)`；`new Predicate.Raw(...)` 仅作逃生口，严禁拼接请求入参。
4. **匿名/未登录 DataScope**：实现 `DataScopeResolver` 时，未登录须返回“维度存在但集合为空”（触发 `Deny`），不得返回缺键（否则可能被误判为维度不适用）。
5. **不伪造上下文**：禁止在业务 Controller 直接信任 `X-User-Id` / `X-Tenant-Id` 裸头，统一从 `UserContextHolder` / `TenantContextHolder` 读取。
6. **微服务出站白名单**：调用外部第三方 API 严禁加入 `ycr.rpc.internal-clients`；内部服务调用统一通过 `YcrRpcClientFactory` 创建 `RestClient` 或 `@HttpExchange` 代理。
7. **禁止在 `ycr-core` 或客户端契约模块引入 Spring / Servlet / ORM 依赖**：`*-client` 与纯领域模块只依赖 `ycr-core`。
