# 写接口的限流、幂等与审计

[装配开关与切面顺序](../AGENT_CONTRACT.md) · [操作授权](security.md) · [真实 Redis 验证](ci.md)

## 先确认切面生效

`ycr-starter-redis` 的缓存、限流、幂等分别受 `ycr.cache.enabled`、`ycr.ratelimiter.enabled`、`ycr.idempotent.enabled` 控制。未配置时，有 `RedissonClient` 才自动装配。依赖防重的服务应显式设置 `ycr.idempotent.enabled=true`，让缺少客户端的问题在启动时暴露。限流同理。

把 `@Idempotent` 放在通过 Spring 代理调用、负责一笔写事务的 Service 方法上。默认同一代理上先限流，再授权和确定数据范围，随后占用幂等键，最后进入事务。分散到不同 Bean 时要按实际调用顺序判断。

## 同一笔请求如何识别

[键解析器](../starters/ycr-starter-redis/src/main/java/com/ycr/framework/idempotent/aop/IdempotentKeyResolver.java) 按应用、租户、主体、操作和键来源隔离。共享 Redis 时设置不同的 `spring.application.name` 或独立前缀。主体取自可信上下文。操作默认使用方法签名，可用注解的 `name` 指定稳定名称。

| 优先级 | 键来源 | 约束 |
|---|---|---|
| 1 | 注解 `key` 的 SpEL | 返回非空标量。表达式求值失败或结果无效时直接拒绝。 |
| 2 | `Idempotency-Key` 请求头 | 客户端在同一笔业务重试时复用，发起新操作时更换。最长 128 字符，禁止控制字符。 |
| 3 | 参数指纹 | HTTP 请求还纳入方法和 URI。适合标量、枚举、时间和简单单层 record。文件、流、集合和复杂 DTO 应显式提供键。匿名请求无可区分参数时会被拒绝。 |

例如用户甲在租户 A 创建订单，携带键 K 重试时应触发重复请求异常。用户乙或租户 B 使用 K 应独立执行。即使请求体变化，显式键相同也不能据此认定是新操作。

## 幂等键何时释放

[幂等切面](../starters/ycr-starter-redis/src/main/java/com/ycr/framework/idempotent/aop/IdempotentAspect.java) 用带过期时间的原子占位拒绝重复调用，不缓存首次响应。默认窗口为 1 秒。根据最长执行时间和重试间隔设置正数超时，窗口过后仍须由业务唯一约束兜底。

- 已绑定事务同步时，在事务完成后判断。回滚时仅释放本次占用的键，提交、状态未知或无法确认回滚时保留至过期。
- 没有外层事务且未绑定同步回调时，普通业务异常会尝试条件释放。事务异常或内层事务规则明确不回滚时保留至过期。无事务时已写入的部分数据不会自动撤销。
- 自行创建事务管理器时接入框架提供的 `TransactionExecutionListener` Bean。回归要覆盖静默回滚、提交后回调异常和旧请求晚于新请求释放，见 [Redis 集成测试](../starters/ycr-starter-redis/src/test/java/com/ycr/framework/idempotent/integration/IdempotentRedisIntegrationTest.java)。

## 限流 IP 与审计证据

按 IP 限流时，只有直接对端命中 `ycr.ratelimiter.trusted-proxies` 才读取 `X-Forwarded-For`。入口代理应清洗外部传入的转发头。动态限流键的过期时间取 60 秒与两倍限流周期中的较大值。

`ycr-starter-log` 的 [LogAspect](../starters/ycr-starter-log/src/main/java/com/ycr/framework/log/aop/LogAspect.java) 使用容器提供的 `remoteAddr`，不复用限流的代理解析结果。默认同步写 SLF4J，可选采集项默认只开 IP。开启参数或请求头采集前，补齐 `ycr.log.sensitive-keys` 并用真实字段名检查输出。

绑定事务时按完成状态记录结果。`LogHandler` 失败不会回滚业务。需要业务变更和审计记录同时提交时，在业务事务中显式写入审计表。
