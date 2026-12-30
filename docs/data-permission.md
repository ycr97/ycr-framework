# MyBatis-Plus 租户隔离与行级权限

[接入入口](../README.md) · [操作授权](security.md) · [验证](ci.md)

以客户表为例。应用先确认租户和操作权限，再决定当前操作可以访问哪些行。框架提供拦截器和规则接口，具体角色、成员关系和归属校验由应用负责。

## 新增一张受管表

1. 在迁移中声明 `tenant_id`。业务编码按租户唯一，负责人和部门等引用要校验同租户。全局共享表逐张审核后加入 `ignore-tables`。
2. 为受管表实现 [DataPermissionRule](../starters/ycr-starter-data-mp/src/main/java/com/ycr/framework/data/permission/rule/DataPermissionRule.java) 并注册为 Bean。`table()` 返回实际表名，`predicate(scope)` 生成结构化过滤条件。
3. 提供 [DataScopeResolver](../starters/ycr-starter-data-mp/src/main/java/com/ycr/framework/data/permission/scope/DataScopeResolver.java)，从已验证的身份和本次授权操作获取有效范围。解析器若依赖同一会话工厂的 Mapper，可延迟注入该 Mapper，避免创建拦截器时提前初始化会话工厂。
4. 同步启用租户与数据权限。下例假设已有客户规则，且只有 `sys_tenant` 是全局表。按实际模型调整，两份清单用途不同。

```yaml
ycr:
  tenant:
    enabled: true
    ignore-tables: [sys_tenant]
  data:
    permission:
      enabled: true
      governed-tables: [biz_customer]
```

[租户处理器](../starters/ycr-starter-data-mp/src/main/java/com/ycr/framework/tenant/handler/YcrTenantLineHandler.java) 默认使用 `tenant_id`，需要租户条件时缺少上下文会拒绝执行。行权限只治理登记的表。开启时应校验空清单、缺少规则及规则与登记不一致等错误。表与规则同时漏登时，框架无法推断业务意图，应用仍需用实际数据库表清单做覆盖检查。

[最终拦截器链](../starters/ycr-starter-data-mp/src/main/java/com/ycr/framework/data/mp/autoconfigure/InnerInterceptorMergeBeanPostProcessor.java) 中已启用的组件按租户、数据权限、分页排序。自行声明 MyBatis-Plus 拦截器时不要重复注册安全插件。

## 用四条数据验证范围

假设当前成员为 7，部门为 20。下表使用租户内成员 ID 表达“本人”，跨部门负责客户也是有效场景。

| 本租户客户 | 负责人 | 部门 | 本人 SELF | 本部 DEPT |
|---|---:|---:|---|---|
| A | 7 | 20 | 可见 | 可见 |
| B | 7 | 30 | 可见 | 不可见 |
| C | 8 | 20 | 不可见 | 可见 |
| D | 8 | 30 | 不可见 | 不可见 |

- 同一操作的两个角色若采用并集策略，规则用 `Predicate.or` 合并负责人和部门条件，结果为 A、B、C。其他操作的 ALL 不参与。
- 外层 SELF 调用内层 DEPT 时，两个授权帧取交集，仅剩 A。内层 ALL 用 `Predicate.allowAll()`，仍保留外层、租户和业务 WHERE 条件。不得用忽略注解代替 ALL。
- 缺少可信依据时拒绝访问。明确无权时可返回 `Predicate.deny()`。多选授权存在歧义时通过 `resolveAmbiguous` 按已授权依据判定；同一帧不能改写已选依据。后台任务须由 `runWithTaskAuthority` 和 `resolveTaskScope` 配合授权。详见 [DataScopeContext](../starters/ycr-starter-data-mp/src/main/java/com/ycr/framework/data/permission/scope/DataScopeContext.java)。

## 写入不能只看旧行

| 操作 | 应用必须确认 |
|---|---|
| SELECT | 业务筛选、分页总数与详情使用同一可见范围。另一个租户的同编码客户始终不可见。 |
| INSERT | 行权限规则默认不覆盖新增。租户取自可信上下文，检查拟写入的负责人和部门均属于本租户，且结果落在所有活动授权帧允许的范围内。 |
| UPDATE | 以修改权限读取旧行，合并未提交的字段后校验新归属。检查实际更新行数，不能仅凭先前查询成功就返回成功。 |
| DELETE | 使用删除权限和实际影响行数判定结果。对外统一处理不存在和不可见的记录。 |

回归时用独立查询比对拒绝前后的数据，覆盖读宽写窄、异常退出及同请求切换。参考 [授权代理与数据库方言测试](../starters/ycr-starter-data-mp/src/test/java/com/ycr/framework/data/permission/integration/SecurityAopDataPermissionDialectIntegrationTest.java)。
