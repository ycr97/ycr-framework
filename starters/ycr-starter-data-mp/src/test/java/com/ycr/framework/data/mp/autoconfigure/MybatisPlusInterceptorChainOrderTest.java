package com.ycr.framework.data.mp.autoconfigure;

import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import com.baomidou.mybatisplus.extension.plugins.handler.MultiDataPermissionHandler;
import com.baomidou.mybatisplus.extension.plugins.inner.DataPermissionInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.InnerInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.PaginationInnerInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.TenantLineInnerInterceptor;
import com.ycr.framework.data.permission.autoconfigure.DataPermissionAutoConfiguration;
import com.ycr.framework.data.permission.rule.DataPermissionRule;
import com.ycr.framework.data.permission.rule.Predicate;
import com.ycr.framework.data.permission.scope.DataScope;
import com.ycr.framework.tenant.autoconfigure.TenantAutoConfiguration;
import com.ycr.framework.tenant.autoconfigure.TenantProperties;
import com.ycr.framework.tenant.handler.YcrTenantLineHandler;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 最终生效 MyBatis-Plus 拦截器链序验证（V1.1.1 §6.3 / P3.3 §7.6）：
 * 覆盖全部启停组合、用户自定义链、错误顺序、重复/同类不同配置冲突及第三方插件相对顺序保留。
 */
class MybatisPlusInterceptorChainOrderTest {

    private ApplicationContextRunner baseRunner() {
        return new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(
                        MybatisPlusAutoConfiguration.class,
                        TenantAutoConfiguration.class,
                        DataPermissionAutoConfiguration.class));
    }

    private DataPermissionRule orderRule() {
        return new DataPermissionRule() {
            @Override public String table() { return "orders"; }
            @Override public Predicate predicate(DataScope scope) { return Predicate.deny(); }
        };
    }

    @Test
    @DisplayName("默认自动装配全量及按需开关组合均严格遵守 Tenant -> DataPermission -> Pagination")
    void defaultAutoConfigCombinationsShouldFollowStrictSecurityOrder() {
        // 仅 Pagination
        baseRunner().run(ctx -> assertThat(ctx.getBean(MybatisPlusInterceptor.class).getInterceptors())
                .extracting(Object::getClass)
                .containsExactly(PaginationInnerInterceptor.class));

        // 仅 Tenant（关闭分页）
        baseRunner()
                .withPropertyValues("ycr.tenant.enabled=true", "ycr.data.mp.pagination-enabled=false")
                .run(ctx -> assertThat(ctx.getBean(MybatisPlusInterceptor.class).getInterceptors())
                        .extracting(Object::getClass)
                        .containsExactly(TenantLineInnerInterceptor.class));

        // 仅 DataPermission（关闭分页）
        baseRunner()
                .withBean(DataPermissionRule.class, this::orderRule)
                .withPropertyValues(
                        "ycr.data.permission.enabled=true",
                        "ycr.data.permission.governed-tables=orders",
                        "ycr.data.mp.pagination-enabled=false")
                .run(ctx -> assertThat(ctx.getBean(MybatisPlusInterceptor.class).getInterceptors())
                        .extracting(Object::getClass)
                        .containsExactly(DataPermissionInterceptor.class));

        // Tenant + DataPermission（无分页）
        baseRunner()
                .withBean(DataPermissionRule.class, this::orderRule)
                .withPropertyValues(
                        "ycr.tenant.enabled=true",
                        "ycr.data.permission.enabled=true",
                        "ycr.data.permission.governed-tables=orders",
                        "ycr.data.mp.pagination-enabled=false")
                .run(ctx -> assertThat(ctx.getBean(MybatisPlusInterceptor.class).getInterceptors())
                        .extracting(Object::getClass)
                        .containsExactly(TenantLineInnerInterceptor.class, DataPermissionInterceptor.class));

        // DataPermission + Pagination
        baseRunner()
                .withBean(DataPermissionRule.class, this::orderRule)
                .withPropertyValues(
                        "ycr.data.permission.enabled=true",
                        "ycr.data.permission.governed-tables=orders")
                .run(ctx -> assertThat(ctx.getBean(MybatisPlusInterceptor.class).getInterceptors())
                        .extracting(Object::getClass)
                        .containsExactly(DataPermissionInterceptor.class, PaginationInnerInterceptor.class));

        // 三者同时启用
        baseRunner()
                .withBean(DataPermissionRule.class, this::orderRule)
                .withPropertyValues(
                        "ycr.tenant.enabled=true",
                        "ycr.data.permission.enabled=true",
                        "ycr.data.permission.governed-tables=orders")
                .run(ctx -> assertThat(ctx.getBean(MybatisPlusInterceptor.class).getInterceptors())
                        .extracting(Object::getClass)
                        .containsExactly(
                                TenantLineInnerInterceptor.class,
                                DataPermissionInterceptor.class,
                                PaginationInnerInterceptor.class));
    }

    @Test
    @DisplayName("用户自定义正确顺序链且注入同一框架安全实例时不应误报重复并保留第三方插件相对顺序")
    void customValidChainWithSameBeanInstanceAndUnknownPluginsShouldSucceed() {
        baseRunner()
                .withBean(DataPermissionRule.class, this::orderRule)
                .withPropertyValues(
                        "ycr.tenant.enabled=true",
                        "ycr.data.permission.enabled=true",
                        "ycr.data.permission.governed-tables=orders")
                .withUserConfiguration(ValidCustomChainConfig.class)
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    List<InnerInterceptor> chain = ctx.getBean(MybatisPlusInterceptor.class).getInterceptors();
                    assertThat(chain)
                            .extracting(Object::getClass)
                            .containsExactly(
                                    CustomPluginA.class,
                                    TenantLineInnerInterceptor.class,
                                    DataPermissionInterceptor.class,
                                    PaginationInnerInterceptor.class,
                                    CustomPluginB.class);
                });
    }

    @Test
    @DisplayName("用户自定义链仅含DataPermission与第三方插件时合并Tenant必须插在DataPermission之前")
    void mergingTenantIntoCustomDataPermissionChainShouldPlaceTenantFirst() {
        baseRunner()
                .withBean(DataPermissionRule.class, this::orderRule)
                .withPropertyValues(
                        "ycr.tenant.enabled=true",
                        "ycr.data.permission.enabled=true",
                        "ycr.data.permission.governed-tables=orders")
                .withUserConfiguration(CustomDataPermissionOnlyChainConfig.class)
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    List<InnerInterceptor> chain = ctx.getBean(MybatisPlusInterceptor.class).getInterceptors();
                    assertThat(chain)
                            .extracting(Object::getClass)
                            .containsExactly(
                                    CustomPluginA.class,
                                    TenantLineInnerInterceptor.class,
                                    DataPermissionInterceptor.class,
                                    CustomPluginB.class);
                });
    }

    @Test
    @DisplayName("用户自定义链序冲突（Pagination先于Tenant、DataPermission先于Tenant、Pagination先于DataPermission）均必须启动失败")
    void wrongOrderCustomChainsMustFailFastWithDiagnostics() {
        // 1. Pagination -> Tenant
        baseRunner()
                .withBean("wrongOrderMp", MybatisPlusInterceptor.class, () -> {
                    MybatisPlusInterceptor mp = new MybatisPlusInterceptor();
                    mp.addInnerInterceptor(new PaginationInnerInterceptor());
                    mp.addInnerInterceptor(new TenantLineInnerInterceptor(new YcrTenantLineHandler(new TenantProperties())));
                    return mp;
                })
                .run(ctx -> {
                    assertThat(ctx).hasFailed();
                    assertThat(ctx.getStartupFailure())
                            .hasRootCauseInstanceOf(IllegalStateException.class)
                            .hasStackTraceContaining("wrongOrderMp")
                            .hasStackTraceContaining("TenantLineInnerInterceptor")
                            .hasStackTraceContaining("PaginationInnerInterceptor");
                });

        // 2. DataPermission -> Tenant
        baseRunner()
                .withBean("dpBeforeTenantMp", MybatisPlusInterceptor.class, () -> {
                    MybatisPlusInterceptor mp = new MybatisPlusInterceptor();
                    mp.addInnerInterceptor(new DataPermissionInterceptor((MultiDataPermissionHandler) (table, where, msId) -> null));
                    mp.addInnerInterceptor(new TenantLineInnerInterceptor(new YcrTenantLineHandler(new TenantProperties())));
                    return mp;
                })
                .run(ctx -> {
                    assertThat(ctx).hasFailed();
                    assertThat(ctx.getStartupFailure())
                            .hasRootCauseInstanceOf(IllegalStateException.class)
                            .hasStackTraceContaining("dpBeforeTenantMp")
                            .hasStackTraceContaining("DataPermissionInterceptor");
                });

        // 3. Pagination -> DataPermission
        baseRunner()
                .withBean("pageBeforeDpMp", MybatisPlusInterceptor.class, () -> {
                    MybatisPlusInterceptor mp = new MybatisPlusInterceptor();
                    mp.addInnerInterceptor(new PaginationInnerInterceptor());
                    mp.addInnerInterceptor(new DataPermissionInterceptor((MultiDataPermissionHandler) (table, where, msId) -> null));
                    return mp;
                })
                .run(ctx -> {
                    assertThat(ctx).hasFailed();
                    assertThat(ctx.getStartupFailure())
                            .hasRootCauseInstanceOf(IllegalStateException.class)
                            .hasStackTraceContaining("pageBeforeDpMp")
                            .hasStackTraceContaining("DataPermissionInterceptor");
                });
    }

    @Test
    @DisplayName("重复注册或同类不同配置的安全插件严禁静默丢弃必须启动失败")
    void duplicateOrDifferentlyConfiguredSecurityInterceptorsMustFailFast() {
        // 1. 自定义链内直接 new 两个 TenantLineInnerInterceptor
        baseRunner()
                .withBean("dupTenantMp", MybatisPlusInterceptor.class, () -> {
                    MybatisPlusInterceptor mp = new MybatisPlusInterceptor();
                    mp.addInnerInterceptor(new TenantLineInnerInterceptor(new YcrTenantLineHandler(new TenantProperties())));
                    mp.addInnerInterceptor(new TenantLineInnerInterceptor(new YcrTenantLineHandler(new TenantProperties())));
                    return mp;
                })
                .run(ctx -> {
                    assertThat(ctx).hasFailed();
                    assertThat(ctx.getStartupFailure())
                            .hasRootCauseInstanceOf(IllegalStateException.class)
                            .hasStackTraceContaining("dupTenantMp")
                            .hasStackTraceContaining("TenantLineInnerInterceptor");
                });

        // 2. 同类不同配置：用户自定义链手动 new TenantLineInnerInterceptor，同时开启 ycr.tenant.enabled=true（两个独立实例）
        baseRunner()
                .withPropertyValues("ycr.tenant.enabled=true")
                .withBean("conflictingTenantMp", MybatisPlusInterceptor.class, () -> {
                    TenantProperties customProps = new TenantProperties();
                    customProps.setTenantIdColumn("org_tenant_id");
                    MybatisPlusInterceptor mp = new MybatisPlusInterceptor();
                    mp.addInnerInterceptor(new TenantLineInnerInterceptor(new YcrTenantLineHandler(customProps)));
                    return mp;
                })
                .run(ctx -> {
                    assertThat(ctx).hasFailed();
                    assertThat(ctx.getStartupFailure())
                            .hasRootCauseInstanceOf(IllegalStateException.class)
                            .hasStackTraceContaining("conflictingTenantMp")
                            .hasStackTraceContaining("TenantLineInnerInterceptor");
                });

        // 3. 同类不同配置：用户自定义链手动 new DataPermissionInterceptor，同时开启 ycr.data.permission.enabled=true
        baseRunner()
                .withBean(DataPermissionRule.class, this::orderRule)
                .withPropertyValues(
                        "ycr.data.permission.enabled=true",
                        "ycr.data.permission.governed-tables=orders")
                .withBean("conflictingDpMp", MybatisPlusInterceptor.class, () -> {
                    MybatisPlusInterceptor mp = new MybatisPlusInterceptor();
                    mp.addInnerInterceptor(new DataPermissionInterceptor((MultiDataPermissionHandler) (table, where, msId) -> null));
                    return mp;
                })
                .run(ctx -> {
                    assertThat(ctx).hasFailed();
                    assertThat(ctx.getStartupFailure())
                            .hasRootCauseInstanceOf(IllegalStateException.class)
                            .hasStackTraceContaining("conflictingDpMp")
                            .hasStackTraceContaining("DataPermissionInterceptor");
                });
    }

    @Configuration(proxyBeanMethods = false)
    static class ValidCustomChainConfig {
        @Bean
        MybatisPlusInterceptor customMybatisPlusInterceptor(InnerInterceptor tenantLineInnerInterceptor) {
            MybatisPlusInterceptor mp = new MybatisPlusInterceptor();
            mp.addInnerInterceptor(new CustomPluginA());
            mp.addInnerInterceptor(tenantLineInnerInterceptor);
            mp.addInnerInterceptor(new PaginationInnerInterceptor());
            mp.addInnerInterceptor(new CustomPluginB());
            return mp;
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class CustomDataPermissionOnlyChainConfig {
        @Bean
        MybatisPlusInterceptor customMybatisPlusInterceptor(InnerInterceptor dataPermissionInnerInterceptor) {
            MybatisPlusInterceptor mp = new MybatisPlusInterceptor();
            mp.addInnerInterceptor(new CustomPluginA());
            mp.addInnerInterceptor(dataPermissionInnerInterceptor);
            mp.addInnerInterceptor(new CustomPluginB());
            return mp;
        }
    }

    static class CustomPluginA implements InnerInterceptor {
    }

    static class CustomPluginB implements InnerInterceptor {
    }
}
