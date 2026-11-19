# Boot 4.1 M0 实施评审

- 日期 2026-11-19
- 分支 `compat/boot-4.1-m0`
- 起点 `2741aef99ad64448ecc931425152cfcbda8f4945`

M0 兼容性门禁按批准的范围通过。本地冻结 `0.10.0-boot41-RC1`，对应 Git Tag `v0.10.0-boot41-RC1`。

## 范围与实现

- Java 21 是本兼容分支和消费应用的编译、运行基线。限量 reactor 生成 Core、JSON、Validation、Context、Web、Data Core、Data MP、Security、Auth Sa-Token、Cache、Log、Trace、Storage 及其 Maven 父 POM 和 BOM。Boot 3 分支的模块源码和未提交的 RC5 发布准备保留在原 worktree。
- Web 和日志使用 Jackson 3。Boot 自动装配和 `JsonUtils` 使用同一个 YCR Jackson 模块，保留大整数、枚举和日期规则。MVC 与 AspectJ 改用 Boot 4 Starter。MyBatis-Plus 使用 Boot 4 Starter。
- Sa-Token 1.46 的 Redis 序列化白名单通过 SDK SPI 精确登记 `UserContext`。独立应用的测试配置演示用路径选择两个认证域，并复用 YCR 方法鉴权。正式应用需要为真实端点实现同样的路径绑定和权限约束。
- 独立应用使用 Flyway 管理 MySQL schema。支付通知传递原始请求体给 SDK，响应体跳过 `R<T>` 包装。Vue 3、TypeScript、Element Plus 已作为后续应用技术选型。

## 收尾代码评审

| 发现 | 处理 |
| --- | --- |
| `JsonUtils` 缓存旧 Spring 上下文的 Mapper，应用上下文替换后仍沿用旧大整数配置 | 通过当前上下文获取 Mapper，保留显式设置和无 Spring 时的默认 Mapper。复现测试修复前失败，修复后通过 |
| Boot 4.1.2 管理的 Jackson 3.1.7 受 CVE-2026-110879 影响 | 在 YCR 依赖管理中优先导入 Jackson 3.1.8 BOM，核对实际解析和打包产物。Boot 保持 4.1.2。 [FasterXML 公告](https://github.com/FasterXML/jackson-databind/security/advisories/GHSA-m8xf-2cr7-77ph) |
| 独立消费应用带入受影响的 Guava、Okio 和 Bouncy Castle | 在消费应用中统一到 Guava 33.7.2-jre、Okio 3.4.0、Bouncy Castle 1.85。复验 WxJava 的 Apache HttpClient 与 OkHttp 路径。 [Guava 发布说明](https://github.com/google/guava/releases/tag/v33.7.2) · [Okio 公告](https://github.com/advisories/GHSA-w33c-445m-f8w7) · [Bouncy Castle 发布说明](https://www.bouncycastle.org/resources/new-release-bouncy-castle-java-1-85/) |
| 冻结检查只比较 Tag 指向的提交。消费应用的构建版本和实际解析版本可以漂移 | 检查五个 YCR 版本入口、Boot 插件、实际解析的 Boot 和 Jackson，并拒绝用已标记版本从脏工作树构建。加入版本错配和脏工作树的拒绝验证 |
| 旧 Boot SPI 仍用于设置认证默认值。独立应用测试服务器绑定地址未显式限制 | 迁移到 Boot 4 SPI，回归 Bearer Header 默认行为。测试应用和容器保持回环地址访问 |

复核范围覆盖限量 reactor、传递依赖、外部消费应用和发布 POM。最终依赖树的 193 个公开 Maven 版本经 OSV 批量查询，返回零条匹配。Jackson 公告另由上游记录核对。

## 测试证据

| 检查 | 结果 |
| --- | --- |
| 版本一致性、模块边界、成熟度、测试命名、自动配置契约、`git diff --check` | 通过 |
| JDK 21 reactor `clean install` | 17 个 Maven 项目成功。250 个测试，0 失败、0 错误、0 跳过。包括 Sa-Token 的 2 个真实 Redis 测试 |
| 独立消费应用 `clean verify` | 9 个测试，0 失败、0 错误、0 跳过。通过 Web JSON、输入校验和日志脱敏，MySQL 8.4 迁移、分页、审计填充和事务回滚，以及双认证域、权限和注销。关闭已连接的 RedissonClient 后，原 token 请求被拒绝 |
| S3 与微信 | LocalStack S3 的签名客户端上传、查询、下载、删除通过。WxJava 通过本机 HTTP 服务换取 OpenID。微信支付 SDK 验证 JSAPI 请求和应答，签名及加密通知通过，篡改通知返回 HTTP 400 |
| 依赖与可执行包 | 独立应用的 `dependencyConvergence`、运行时依赖边界通过。Boot JAR 启动后 `/actuator/health` 返回 `UP` |
| 非 SNAPSHOT 消费 | 候选 `0.10.0-boot41-RC1` 从本机文件 Maven 仓供独立应用解析和打包。消费者使用全新的 Maven 缓存。30 个 YCR POM 和 JAR 的来源均记录为文件仓。此项执行打包，集成回归见上一行 |

复现命令见 [Boot 4.1 M0 验证](ci.md)。本地证据文件为 `reactor.log`、`consumer.log`、`runtime-dependencies.txt`、`convergence.log`、`autoconfiguration.log`、`jar-health.json`。文件仓验证另有 `staged-consumer.log`、`staged-consumer-origin.txt`、`staged-jar-libraries.txt`。

## 版本冻结建议

| 组件 | 实测版本 |
| --- | --- |
| Java / Maven | Temurin 21.0.11 / 3.9.14 |
| Spring Boot / Spring Framework / Jackson | 4.1.2 / 7.0.10 / 3.1.8 |
| MyBatis-Plus / Flyway / MySQL Connector/J | 3.5.18 / 12.4.0 / 9.7.0 |
| MySQL / Redis | 8.4.13 / 7.4.12 |
| Sa-Token / Redisson / Spring Data Redis | 1.46.0 / 4.8.0 / 4.1.2 |
| AWS SDK / WxJava MiniApp / WeChat Pay Java | 2.42.24 / 4.8.0 / 0.2.17 |

上表为本地冻结组合。微信 SDK 引入的 `error_prone_annotations` 在消费应用统一为 2.41.0。微信 SDK 的传递依赖修复由消费应用管理。

本地开发从干净的 RC1 Tag 构建。正式发布仓、namespace 和远程消费证据留待发布评审。真实 COS 测试已从本轮 M0 门禁移除。切换线上 Boot 3 系统时使用独立的认证域，让旧会话自然失效或重新登录。回退到原 Boot 3 制品时应用恢复原 BOM、Boot 插件和认证域配置。

发布前核对许可。Boot、MyBatis-Plus、WxJava 和微信支付 SDK 的发布 POM 声明 Apache-2.0。Connector/J 9.7.0 的 POM 声明 GPL v2 with Universal FOSS Exception。正式分发前核对完整传递依赖的许可证和 YCR 公开发布授权。管理端模板尚未选定。

## 待验证

- **真实 COS — NOT_RUN（负责人决定跳过）。** LocalStack 已验证 S3 HTTP 契约。腾讯云 COS 的地域签名、上传、读取、匿名访问拒绝和删除仍未验证。若有签名或校验和兼容差异，先验证定制 `S3Client`。需要 COS 原生 SDK 时实现应用侧 `FileStorageService`。
- **真实微信商户 — NOT_RUN。** 本阶段通过模拟 SDK 契约，真实接口留给授权后的微信集成验收。
- **远程 CI — NOT_RUN。** 当前证据来自本地 CI 等效命令。
- **Maven Central 发布和正式仓库消费 — NOT_RUN。** 当前证据来自临时文件 Maven 仓。
- **未迁移模块与 Boot 3 会话数据直接迁移 — NOT_RUN。** Boot 4 兼容分支仅为 M0 制品范围提供证据。
