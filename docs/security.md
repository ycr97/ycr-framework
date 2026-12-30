# 从登录凭据到业务授权

[接入入口](../README.md) · [装配开关](../AGENT_CONTRACT.md) · [行级权限](data-permission.md)

一个请求要分别回答三个问题：谁在调用、能否进入该路由、能否执行业务操作。排查 401 或 403 时按这个顺序检查。

## 接入本地认证

引入 `ycr-starter-auth-satoken` 会传递引入 `ycr-starter-security`。已有认证体系的应用可单独使用后者，提供自己的 `UserContextResolver`。框架不创建用户表或登录接口。

以下示例假设应用实现了 `POST /api/login`，使用内存会话做单实例联调。生产环境按实际部署选择会话存储。

```yaml
ycr:
  auth:
    satoken:
      enabled: true
      session-store: memory
  security:
    enabled: true
    route-protection-enabled: true
    permit-paths:
      - /error
      - /api/login
```

需要跨实例共享会话时，改用 `session-store: redis`，提供 `RedissonClient` 并设置 `ycr.auth.satoken.auth-domain`。同一认证域内的实例使用相同域名，互不信任的应用使用不同域名。应用负责登录、注销及授权变更后的会话失效。

## 沿请求链排查

1. **凭据解析**。[解析链](../starters/ycr-starter-context/src/main/java/com/ycr/framework/context/resolver/UserContextResolverChain.java) 按顺序跳过不支持当前请求的解析器。没有凭据时返回 `null`，继续查找；解析成功时采用第一个非空身份；凭据无效时抛出 `ContextAuthException`，停止解析。不要用匿名身份吞掉错误。
2. **路由保护**。[MVC 配置](../starters/ycr-starter-security/src/main/java/com/ycr/framework/security/autoconfigure/SecurityWebAutoConfiguration.java) 在显式开启后保护 `/**`，排除 `permit-paths`。排除仅影响 MVC 拦截器。携带失效凭据访问普通公开路径，仍会在前面的 Filter 收到 401。
3. **业务授权**。在经 Spring 代理调用的 Service 入口标注 `@RequirePermission("order:read")` 等操作权限。默认检查当前身份的权限集合；自定义判定使用 [PermissionChecker](../starters/ycr-starter-security/src/main/java/com/ycr/framework/security/checker/PermissionChecker.java)。未授权的已登录用户应收到 403。类内直接调用不会经过另一层代理。

[Sa-Token 解析器](../starters/ycr-starter-auth-satoken/src/main/java/com/ycr/framework/auth/resolver/SaTokenUserContextResolver.java) 使用 Sa-Token 配置的请求头名和前缀。检查客户端与服务端配置是否一致，尤其是反向代理是否重复追加了凭据头。不要直接把请求头中的用户、角色或租户值写入可信上下文。

## 重新登录例外

优先让客户端在重新登录时移除旧凭据。确需接受残留 Token 时，应用实现 [ContextCredentialSkipPolicy](../starters/ycr-starter-context/src/main/java/com/ycr/framework/context/resolver/ContextCredentialSkipPolicy.java)，按 HTTP 方法和精确登录路径匹配。登录处理器仍须验证本次凭据。不可把整个公开路径列表或认证目录作为跳过条件。

验收时分别测试无凭据访问受保护路由、公开路径携带过期凭据、精确登录入口重新认证、重复凭据头、登录后缺少操作权限。参考 [Sa-Token 集成测试](../starters/ycr-starter-auth-satoken/src/test/java/com/ycr/framework/auth/integration/SaTokenAuthWebIntegrationTest.java) 与 [路由测试](../starters/ycr-starter-security/src/test/java/com/ycr/framework/security/web/SecurityWebIntegrationTest.java)。
