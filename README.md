# YCR Framework

YCR Framework 是面向 **Java 21 + Spring Boot 4.1.2 + Jackson 3 + Coding Agent 协作** 设计的精干企业级后端底座（Apache License 2.0）。

> 当前状态：`ycr-framework` 与 `ycr-cloud` 均处于 **`1.0.0-rc1` 发布候选准备阶段**。原 Spring Boot 3.3（`0.9.0-RC5`）及历史实验模块归档于分支 `archive/boot-3.3`。

全仓收敛为 **12 个高内聚业务模块 + 2 个解耦 BOM**，包含独立的 `ycr-starter-security`，不包含 `ycr-starter-rpc`。跨服务内部身份协议与内部 HTTP RPC 已迁至独立仓库 `ycr-cloud`；参考后台 `ycr-admin` 消费 `ycr-platform-bom` + `ycr-framework-bom`。

## 仓库结构

```text
ycr-framework/
├── AGENT_CONTRACT.md          # 面向 Coding Agent 的精炼契约速查（≤200 行）
├── build/
│   ├── ycr-platform-bom/      # 可选导入：对齐 Boot 4.1.2 / Jackson 3.1.8 / MP 3.5.18 / Redisson 4.8.0 / Sa-Token 1.46.0
│   └── ycr-framework-bom/     # 必选导入：仅管理 io.github.ycr97:* 12 个自有业务模块（不反向导入 Platform/Cloud）
├── ycr-core/                  # 纯 Java 21 内核（零 Spring / 零 Servlet）：R<T>、异常、枚举、分页模型、树工具、校验注解
└── starters/
    ├── ycr-starter-context/       # 本地用户/租户/授权操作上下文 + TraceId/MDC + 异步传播 + 启动诊断
    ├── ycr-starter-json/          # Jackson 3（tools.jackson.*）增强 + @JsonMask 脱敏
    ├── ycr-starter-web/           # GlobalExceptionHandler + ServletUtils（业务接口显式返回 R<T>）
    ├── ycr-starter-security/      # 独立通用授权与路由保护（零 Sa-Token/Redis/Data-MP 依赖）：@Require* + PermissionChecker SPI
    ├── ycr-starter-auth-satoken/  # Sa-Token 本地认证适配（传递依赖 ycr-starter-security，memory/redis 会话存储）
    ├── ycr-starter-data-mp/       # BaseDO、自动填充、MpPageHelper、多租户与结构化数据权限（fail-closed）；业务用 MP 原生
    ├── ycr-starter-encrypt/       # 版本化 AES-GCM Envelope + KeyProvider SPI + MyBatis EncryptTypeHandler（默认关闭）
    ├── ycr-starter-redis/         # RedisUtils、RedisLockUtils、@RateLimiter、@Idempotent（缺 RedissonClient 默认跳过）
    ├── ycr-starter-log/           # 统一 @Log 操作审计 + 脱敏管线 + 按事务最终状态记录 + 可选 Micrometer 指标
    ├── ycr-starter-storage/       # FileStorageService（Local 路径穿越防护 / S3 兼容，默认关闭）
    └── ycr-starter-api-doc/       # SpringDoc 3.x OpenAPI + ycr.api-doc.enabled=false 彻底关闭并返回 404
```

> 微服务接入请使用独立仓库 `ycr-cloud`：按顺序导入 `ycr-platform-bom` + `ycr-cloud-bom`（传递导入 `ycr-framework-bom`），按需引入 `ycr-starter-cloud-context`（`AppContext` 仅含 `appId`）与 `ycr-starter-cloud-rpc`。

## 快速接入

在应用 POM 中将 `ycr-framework.version` 设为 `1.0.0-rc1`。已有第三方版本平台的项目可只导入 Framework BOM，并验证实际依赖组合。

```xml
<dependencyManagement>
    <dependencies>
        <!-- 可选：统一对齐 Spring Boot 4.1.2 与第三方生态版本 -->
        <dependency>
            <groupId>io.github.ycr97</groupId>
            <artifactId>ycr-platform-bom</artifactId>
            <version>${ycr-framework.version}</version>
            <type>pom</type>
            <scope>import</scope>
        </dependency>
        <!-- 必选：仅对齐 YCR Framework 自有 12 个模块版本 -->
        <dependency>
            <groupId>io.github.ycr97</groupId>
            <artifactId>ycr-framework-bom</artifactId>
            <version>${ycr-framework.version}</version>
            <type>pom</type>
            <scope>import</scope>
        </dependency>
    </dependencies>
</dependencyManagement>
```

按需引入 Starter：

```xml
<dependency>
    <groupId>io.github.ycr97</groupId>
    <artifactId>ycr-starter-web</artifactId>
</dependency>
<dependency>
    <groupId>io.github.ycr97</groupId>
    <artifactId>ycr-starter-data-mp</artifactId>
</dependency>
```

在 Admin 中，Controller 调用 Service，Service 使用 MP 原生 Mapper 并返回 DTO。以下示例还需要 `ycr-starter-security` 和已接入的身份解析器。

```java
@RestController
@RequestMapping("/api/orders")
public class OrderController {
    private final OrderService orderService;

    public OrderController(OrderService orderService) {
        this.orderService = orderService;
    }

    @GetMapping("/{id}")
    @RequirePermission("order:read")
    public R<OrderDTO> get(@PathVariable Long id) {
        return R.ok(orderService.getOrder(id));
    }
}
```

## P5 能力收敛与使用边界

- **已退出能力**：全局响应包装、全局 XSS、通用 CORS、通用 i18n、查询 DSL（`Query`）、自研 ID 生成器、`BaseMapperX`、`WrapperHelper`、`@MethodLog`。
- **推荐替代**：接口显式返回 `R<T>`（协议回调保持原始响应）；CORS/i18n 使用 Spring Boot 原生机制；ORM 查询与主键策略直接使用 MyBatis-Plus 原生能力与 `MpPageHelper`；操作审计统一使用 `@Log`。
- **完整契约**：两级装配规则、配置键、Redis/Log/可选组件边界及 7 条红线见 [AGENT_CONTRACT.md](AGENT_CONTRACT.md)。

## 本地与工作区验证

要求 Java 21、Maven 3.9+（集成/联调测试需 Docker、Python 3、openssl；实际结果以运行输出为准）：

```bash
# 单仓基础构建与静态契约检查（在 ycr-framework 目录）
mvn -B -ntp clean verify
scripts/check-module-boundaries.sh
scripts/check-version-consistency.sh
scripts/check-module-maturity.sh

# 工作区三仓全量验证（在上级工作区根目录）
scripts/ycr-workspace-verify.sh all

# 已有平台 + Framework、Platform + Framework、Platform + Cloud。将路径替换为实际候选目录。
YCR_CANDIDATE_REPO="$PWD/.local/candidates/1.0.0-rc1" scripts/ycr-workspace-verify.sh release
```
