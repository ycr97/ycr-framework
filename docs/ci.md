# Boot 4.1 M0 验证

M0 reactor 构建 Core、JSON、Validation、Context、Web、Data Core、Data MP、Security、Auth Sa-Token、Cache、Log、Trace、Storage 及其父 POM 和 BOM。兼容分支以 Java 21 编译。候选版本 `0.10.0-boot41-RC1` 对应本地 Git Tag `v0.10.0-boot41-RC1`，从干净的 Tag 构建。其它模块源码保留在仓库，后续独立评估兼容性。

## 本地验证

使用 JDK 21、Maven 和可运行 Docker Compose 的环境。运行命令前使 `JAVA_HOME` 指向 JDK 21。命令启动只绑定本机回环地址的 MySQL 8.4、Redis 7.4 和 LocalStack S3。每次验证使用独立 Compose 项目和临时数据库。

```bash
./scripts/check-version-consistency.sh
./scripts/check-module-boundaries.sh
./scripts/check-module-maturity.sh
./scripts/check-test-method-names.sh

m0_run_dir="$(mktemp -d)"
M0_EVIDENCE_DIR="$m0_run_dir/evidence" \
  ./scripts/check-external-consumer.sh "-Dmaven.repo.local=$m0_run_dir/m2"
```

脚本先将迁移后的框架装入指定 Maven 缓存，再将消费应用复制到独立目录构建。消费应用只导入 YCR BOM。测试验证真实 MySQL、Redis、S3 HTTP 以及模拟微信请求。脚本检查运行时依赖收敛和边界，再启动打包后的 JAR，确认 `/actuator/health` 为 `UP`。日志和运行时依赖树写入 `M0_EVIDENCE_DIR`。GitHub Actions 使用同一脚本，并归档证据。

## 真实 COS

通过安全环境变量注入 `M0_S3_ENDPOINT`、`M0_S3_REGION`、`M0_S3_BUCKET`、`M0_S3_ACCESS_KEY`、`M0_S3_SECRET_KEY`。使用预建的独立私有测试桶。根据桶的寻址规则配置 `M0_S3_PATH_STYLE`。测试会写入一个临时对象，验证认证上传、读取、匿名访问被拒绝和删除。缺省路径使用 LocalStack，只验证 S3 客户端与 Storage 接口。
