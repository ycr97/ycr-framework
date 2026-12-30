# 可选组件上线检查

[模块与依赖](../README.md) · [配置速查](../AGENT_CONTRACT.md) · [身份与路由](security.md)

| 引入的 Starter | 默认行为 | 部署前决定 |
|---|---|---|
| `ycr-starter-api-doc` | 文档默认开启 | 哪些环境允许暴露接口描述 |
| `ycr-starter-json` | Jackson 3 序列化增强 | 对外字段类型与脱敏策略 |
| `ycr-starter-encrypt` | 默认关闭 | 哪些字段加密、历史数据用哪把密钥读取 |
| `ycr-starter-storage` | 默认关闭 | 文件存储位置、访问授权与容量限制 |

## 关闭接口文档

生产环境显式设置 `ycr.api-doc.enabled=false`。框架同时关闭 SpringDoc 的 API 描述及 Swagger UI。[关闭态过滤器](../starters/ycr-starter-api-doc/src/main/java/com/ycr/framework/apidoc/filter/ApiDocDisabledFilter.java) 对下列默认路径返回 404。

- `/doc.html`、`/swagger-ui.html` 和 `/swagger-ui/` 下的资源
- `/v3/api-docs`、`/v3/api-docs.yaml` 和 `/v3/api-docs/` 下的分组文档

在应用直连地址和外部网关分别验证。自定义映射、静态副本和代理缓存需要单独检查。只验证首页打不开，无法证明接口描述已关闭。

## 区分展示脱敏与持久化加密

`@JsonMask` 作用于 Jackson 序列化。检查实际 HTTP 响应中的脱敏字段、大整数、日期和枚举，另行检查日志、导出与数据库中的值。不要依赖展示脱敏保护存储数据。

启用 `ycr.encrypt.enabled=true` 前，按 [加密装配](../starters/ycr-starter-encrypt/src/main/java/com/ycr/framework/encrypt/autoconfigure/EncryptAutoConfiguration.java) 选择静态密钥、定制 `KeyProvider` 或替换 `EncryptHandler`。静态密钥按 UTF-8 计为 16、24 或 32 字节。`aes-key` 与 `keys` 互斥。下例演示轮换后的配置，密钥由部署环境提供。

```yaml
ycr:
  encrypt:
    enabled: true
    current-key-id: v2
    keys:
      v1: ${YCR_KEY_V1}
      v2: ${YCR_KEY_V2}
```

在需要加解密的字段和查询结果映射中显式配置 [EncryptTypeHandler](../starters/ycr-starter-encrypt/src/main/java/com/ycr/framework/encrypt/typehandler/EncryptTypeHandler.java)。切换写密钥不会改写存量密文。用旧样本验证读、用新样本验证写和回读。存在旧版 CBC 数据时显式指定 `ycr.encrypt.legacy-key-id`。在存量数据与所需备份均可恢复前保留旧密钥。

## 选择文件存储

启用 `ycr.storage.enabled=true`，按 [存储装配](../starters/ycr-starter-storage/src/main/java/com/ycr/framework/storage/autoconfigure/StorageAutoConfiguration.java) 选择后端。

- `type: local` 时显式配置 `ycr.storage.local.path`，使用受控的持久化目录。多实例部署要确认其他实例能读取已上传的文件。
- `type: s3` 时显式依赖 `software.amazon.awssdk:s3`，配置 `ycr.storage.s3` 下的 `bucket` 和对应 `region`。默认客户端要求 `access-key` 和 `secret-key`，兼容服务按需设置 `endpoint`。也可提供自定义 `S3Client`。

`ycr.storage.max-file-size` 默认 100 MB，当前仅传给 [S3 实现](../starters/ycr-starter-storage/src/main/java/com/ycr/framework/storage/service/S3FileStorageService.java)。[本地实现](../starters/ycr-starter-storage/src/main/java/com/ycr/framework/storage/service/LocalFileStorageService.java) 直接复制输入流，应用需在上传入口限制大小，并覆盖绕过 HTTP 的直接调用。

用实际存储验证上传、读取、删除和超限失败。下载接口需按当前用户与租户校验文件归属，避免把私有目录映射为公开静态资源。
