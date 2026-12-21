# YCR Framework

YCR Framework 是面向 **Java 21 + Spring Boot 4.1 + Coding Agent 协作** 设计的精干企业级后端底座（Apache License 2.0）。

融合企业实战治理经验（微服务零信任调用鉴权、全链路 Trace、ORM 多租户/行级数据权限/字段加密）与现代 Starter 最佳实践（解耦 BOM、按需隔离重依赖、真实容器集成验证），全仓收敛为 **12 个高内聚模块 + 2 个解耦 BOM**。

> 原 Spring Boot 3.3（`0.9.0-RC5`）及历史实验模块已完整归档于分支 `archive/boot-3.3`。

## 仓库结构

```text
ycr-framework/
├── AGENT_CONTRACT.md          # 面向 Coding Agent 的精炼契约速查（≤200 行）
├── build/
│   ├── ycr-platform-bom/      # 可选导入：推荐技术栈齐套版本（Boot 4.1 / MP 3.5.18 / Redisson 4.8 / Sa-Token 1.46）
│   └── ycr-framework-bom/     # 仅管理 io.github.ycr97:* 自有模块坐标
├── ycr-core/                  # 纯 Java 内核（零 Spring / 零 Servlet）
└── starters/
    ├── ycr-starter-context/       # TTL 上下文 + TraceId/MDC（兼容 APM）+ 异步传播 + 启动诊断
    ├── ycr-starter-json/          # Jackson 3 增强 + @JsonMask 脱敏
    ├── ycr-starter-web/           # 全局异常 + 可选响应包装 + CORS + XSS + i18n + ServletUtils
    ├── ycr-starter-data-mp/       # ORM 治理套件：MP 增强 + 多租户 + 结构化数据权限（fail-closed）+ 雪花 ID
    ├── ycr-starter-encrypt/       # AES-GCM 版本化字段加密 + KeyProvider SPI + MyBatis TypeHandler
    ├── ycr-starter-redis/         # Redisson 工具 + 分布式锁 + 原子限流 + 原子幂等
    ├── ycr-starter-auth-satoken/  # Sa-Token 会话 + @Require* 鉴权切面 + SecurityUtils
    ├── ycr-starter-log/           # 统一 @Log 审计 + 脱敏管线 + 可选 Micrometer 指标
    ├── ycr-starter-rpc/           # Spring Boot 4 原生 RestClient / @HttpExchange 零信任签名透传与错误解码
    ├── ycr-starter-storage/       # Local / S3 文件存储
    └── ycr-starter-api-doc/       # SpringDoc 3.x OpenAPI 与生产级彻底关闭总开关
```

## 快速接入

```xml
<dependencyManagement>
    <dependencies>
        <!-- 必选：仅对齐 YCR 自有模块版本 -->
        <dependency>
            <groupId>io.github.ycr97</groupId>
            <artifactId>ycr-framework-bom</artifactId>
            <version>${ycr-framework.version}</version>
            <type>pom</type>
            <scope>import</scope>
        </dependency>
        <!-- 可选：如需由 YCR 统一对齐 Spring Boot 4.1 及第三方生态版本 -->
        <dependency>
            <groupId>io.github.ycr97</groupId>
            <artifactId>ycr-platform-bom</artifactId>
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

完整配置键、两级装配规则与安全红线见 [AGENT_CONTRACT.md](AGENT_CONTRACT.md)。

## 本地构建与验证

要求 Java 21、Maven 3.9+：

```bash
mvn -B -ntp clean verify
scripts/check-module-boundaries.sh
scripts/check-version-consistency.sh
```
