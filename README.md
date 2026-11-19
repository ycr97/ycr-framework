# YCR Framework

本兼容分支使用 Java 21 和 Spring Boot 4.1，仅构建 M0 所需的 Stable Starter。下面的原框架文档索引也包含未迁移模块。M0 的制品清单、完整验证命令与证据见 [Boot 4.1 M0 验证](docs/ci.md) 和 [M0 评审记录](docs/boot41-m0-review.md)。

模块按 `stable` / `experimental` 管理兼容边界。DDD、Business、SDK、CRUD 当前为实验性扩展，
不进入默认生产底座依赖，详见 [模块成熟度与兼容边界](docs/module-maturity.md)。

## Repository Structure

仓库采用一级架构分区，分区内模块平铺；物理目录不改变 Maven 坐标：

| 目录 | 职责 |
| --- | --- |
| `build/` | Parent、第三方依赖版本和 YCR BOM |
| `foundation/` | 最基础的共享能力 |
| `platform/` | Context、Web、Data、Security 运行时骨架 |
| `extensions/` | 按需引入的稳定基础设施能力 |
| `incubator/` | API 和设计仍可能调整的实验模块 |

完整边界和依赖方向见 [仓库结构与模块边界](docs/architecture/repository-structure.md)。

## 快速接入

业务服务按需引入 starter：

```xml
<dependency>
    <groupId>com.ycr.framework</groupId>
    <artifactId>ycr-starter-web</artifactId>
    <version>${ycr-framework.version}</version>
</dependency>

<dependency>
    <groupId>com.ycr.framework</groupId>
    <artifactId>ycr-starter-data-mp</artifactId>
    <version>${ycr-framework.version}</version>
</dependency>
```

建议通过 BOM 统一版本：

```xml
<dependencyManagement>
    <dependencies>
        <dependency>
            <groupId>com.ycr.framework</groupId>
            <artifactId>ycr-framework-bom</artifactId>
            <version>${ycr-framework.version}</version>
            <type>pom</type>
            <scope>import</scope>
        </dependency>
    </dependencies>
</dependencyManagement>
```

## 使用文档

**基础**
- [Boot 4.1 M0 验证](docs/ci.md)
- [仓库结构与模块边界](docs/architecture/repository-structure.md)
- [0.9.0-RC5 至 1.0 GA 路线与遗留项](docs/roadmap-0.9.0-RC5-to-1.0.md)
- [0.9.0-RC4 发布说明](docs/release-notes-0.9.0-RC4.md)
- [模块成熟度与兼容边界](docs/module-maturity.md)
- [Starter 生产级装配基线](docs/starter-production-baseline.md)
- [核心基础（响应 / 异常 / 枚举 / 工具）](docs/core.md)
- [通用纯类库（树工具 / 校验分组 / 通用 DTO）](docs/common.md)
- [JSON（Jackson 扩展）](docs/json.md)
- [校验约束扩展](docs/validation.md)
- [Web 统一响应与异常处理](docs/web-response.md)
- [Web CORS 跨域配置](docs/web-cors.md)
- [接口文档（Knife4j / SpringDoc）](docs/api-doc.md)

**数据**
- [MyBatis-Plus 数据访问增强](docs/data-mp.md)
- [通用 CRUD 自动端点](docs/crud.md)
- [数据权限（行级过滤）](docs/data-permission.md)
- [多租户](docs/tenant.md)
- [分布式 ID 生成](docs/id-generate.md)

**缓存与防护**
- [缓存与分布式锁](docs/cache.md)
- [声明式缓存（JetCache 注解）](docs/cache-jetcache.md)
- [限流](docs/ratelimiter.md)
- [幂等](docs/idempotent.md)

**身份与安全**
- [请求上下文透传](docs/context.md)
- [认证（Sa-Token 集成）](docs/auth.md)
- [认证（OAuth2 Resource Server：JWT / Opaque Token）](docs/auth-oauth2-resource-server.md)
- [OAuth2 Resource Server P1 安全审查](docs/security-audit-oauth2-p1.md)
- [安全（注解鉴权 + 端点放行）](docs/security.md)
- [数据防护（脱敏 + XSS）](docs/protect.md)
- [字段加密 MyBatis TypeHandler](docs/encrypt-typehandler.md)

**可观测**
- [可观测性标准](docs/observability.md)
- [操作日志](docs/log.md)
- [链路追踪（TraceId）](docs/trace.md)

**业务增强**
- [字段翻译](docs/translate.md)
- [Excel 导出](docs/excel.md)
- [图形验证码](docs/captcha.md)
- [国际化（i18n）](docs/i18n.md)
- [业务接入点（拦截器链）](docs/business.md)

**微服务与集成**
- [Feign 增强](docs/feign.md)
- [SDK 发布](docs/sdk.md)
- [消息（邮件）](docs/messaging.md)
- [统一消息（MQ / RocketMQ）](docs/mq.md)
- [文件存储](docs/storage.md)

**DDD**
- [DDD 核心](docs/ddd-core.md)
- [DDD 聚合持久化（变更检测）](docs/ddd-aggregate.md)
- [DDD 扩展点](docs/ddd-extension.md)
- [DDD 状态机](docs/ddd-statemachine.md)

> 可运行的完整用法可参考 `ycr-scaffold-ddd`、`ycr-scaffold-mvc` 两套脚手架示例。

## 验证

本仓库使用 Maven reactor 验证全部 starter：

```bash
mvn test
```

## Maven 配置

仓库内置项目级 [settings.xml](settings.xml)，并通过 [.mvn/maven.config](.mvn/maven.config) 自动启用：

```text
--settings=settings.xml
```

当前 settings 只配置 Java 17 编译属性和源码/Javadoc 下载属性，不包含 Maven 私服、mirror 或凭据。后续需要接入私服时，在该文件中补充 `servers`、`mirrors` 和对应 profile。
