package com.ycr.framework.data.mp.autoconfigure;

import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.DataPermissionInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.InnerInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.PaginationInnerInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.TenantLineInnerInterceptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.BeanPostProcessor;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Collectors;

/**
 * 合并独立 {@link InnerInterceptor} Bean 并校验最终生效的 {@link MybatisPlusInterceptor} 链序（V1.1.1 §6.3）。
 *
 * <p>核心安全契约：</p>
 * <ul>
 *     <li>对最终生效链强制校验硬顺序：{@code TenantLineInnerInterceptor → DataPermissionInterceptor → PaginationInnerInterceptor}；</li>
 *     <li>区分同一已注册实例（引用相等）与第二个独立安全实例：同类型不同实例的重复安全插件严禁静默丢弃，必须快速失败；</li>
 *     <li>用户自定义链已存在顺序冲突或重复安全插件时启动快速失败，并给出可定位的插件名称、实际链序与原因；</li>
 *     <li>合并框架候选插件时保留未知第三方插件之间的原始相对顺序。</li>
 * </ul>
 *
 * @author ycr
 */
final class InnerInterceptorMergeBeanPostProcessor implements BeanPostProcessor {

    private final ObjectProvider<InnerInterceptor> innerInterceptors;

    InnerInterceptorMergeBeanPostProcessor(ObjectProvider<InnerInterceptor> innerInterceptors) {
        this.innerInterceptors = innerInterceptors;
    }

    @Override
    public Object postProcessAfterInitialization(Object bean, String beanName) {
        if (!(bean instanceof MybatisPlusInterceptor interceptor)) {
            return bean;
        }
        List<InnerInterceptor> effective = new ArrayList<>(interceptor.getInterceptors());
        // 先校验用户自定义 MybatisPlusInterceptor 中已注册的插件自身是否存在重复或顺序冲突
        validateFinalChain(beanName, effective);

        boolean changed = false;
        List<InnerInterceptor> candidates = innerInterceptors.orderedStream()
                .sorted(Comparator.comparingInt(InnerInterceptorMergeBeanPostProcessor::priority))
                .toList();

        for (InnerInterceptor candidate : candidates) {
            if (containsSameInstance(effective, candidate)) {
                continue;
            }
            if (candidate instanceof TenantLineInnerInterceptor) {
                if (hasAny(effective, TenantLineInnerInterceptor.class)) {
                    throw conflictException(beanName, effective,
                            "检测到重复或冲突的租户安全拦截器（TenantLineInnerInterceptor）："
                                    + "MybatisPlusInterceptor 中已存在独立实例，同时 Spring 容器又发现了另一个独立实例 "
                                    + describe(candidate) + "，禁止静默丢弃");
                }
                effective.add(tenantInsertionIndex(effective), candidate);
                changed = true;
            } else if (candidate instanceof DataPermissionInterceptor) {
                if (hasAny(effective, DataPermissionInterceptor.class)) {
                    throw conflictException(beanName, effective,
                            "检测到重复或冲突的数据权限安全拦截器（DataPermissionInterceptor）："
                                    + "MybatisPlusInterceptor 中已存在独立实例，同时 Spring 容器又发现了另一个独立实例 "
                                    + describe(candidate) + "，禁止静默丢弃");
                }
                effective.add(dataPermissionInsertionIndex(effective), candidate);
                changed = true;
            } else if (candidate instanceof PaginationInnerInterceptor) {
                if (hasAny(effective, PaginationInnerInterceptor.class)) {
                    continue;
                }
                effective.add(candidate);
                changed = true;
            } else {
                effective.add(candidate);
                changed = true;
            }
        }

        if (changed) {
            interceptor.setInterceptors(effective);
        }
        validateFinalChain(beanName, interceptor.getInterceptors());
        return bean;
    }

    static void validateFinalChain(String beanName, List<InnerInterceptor> chain) {
        int tenantCount = 0;
        int dataPermCount = 0;
        int tenantIdx = -1;
        int dataPermIdx = -1;
        int firstPaginationIdx = -1;

        for (int i = 0; i < chain.size(); i++) {
            InnerInterceptor item = chain.get(i);
            if (item instanceof TenantLineInnerInterceptor) {
                tenantCount++;
                if (tenantIdx < 0) {
                    tenantIdx = i;
                }
            }
            if (item instanceof DataPermissionInterceptor) {
                dataPermCount++;
                if (dataPermIdx < 0) {
                    dataPermIdx = i;
                }
            }
            if (item instanceof PaginationInnerInterceptor && firstPaginationIdx < 0) {
                firstPaginationIdx = i;
            }
        }

        if (tenantCount > 1) {
            throw conflictException(beanName, chain,
                    "检测到重复注册的 TenantLineInnerInterceptor（共 " + tenantCount + " 个），禁止多租户安全插件重复装配");
        }
        if (dataPermCount > 1) {
            throw conflictException(beanName, chain,
                    "检测到重复注册的 DataPermissionInterceptor（共 " + dataPermCount + " 个），禁止数据权限安全插件重复装配");
        }
        if (tenantIdx >= 0 && dataPermIdx >= 0 && tenantIdx > dataPermIdx) {
            throw conflictException(beanName, chain,
                    "安全拦截器链序冲突：TenantLineInnerInterceptor(index=" + tenantIdx
                            + ") 必须位于 DataPermissionInterceptor(index=" + dataPermIdx + ") 之前");
        }
        if (tenantIdx >= 0 && firstPaginationIdx >= 0 && tenantIdx > firstPaginationIdx) {
            throw conflictException(beanName, chain,
                    "安全拦截器链序冲突：TenantLineInnerInterceptor(index=" + tenantIdx
                            + ") 必须位于 PaginationInnerInterceptor(index=" + firstPaginationIdx + ") 之前");
        }
        if (dataPermIdx >= 0 && firstPaginationIdx >= 0 && dataPermIdx > firstPaginationIdx) {
            throw conflictException(beanName, chain,
                    "安全拦截器链序冲突：DataPermissionInterceptor(index=" + dataPermIdx
                            + ") 必须位于 PaginationInnerInterceptor(index=" + firstPaginationIdx + ") 之前");
        }
    }

    private static int tenantInsertionIndex(List<InnerInterceptor> interceptors) {
        for (int i = 0; i < interceptors.size(); i++) {
            InnerInterceptor item = interceptors.get(i);
            if (item instanceof DataPermissionInterceptor || item instanceof PaginationInnerInterceptor) {
                return i;
            }
        }
        return interceptors.size();
    }

    private static int dataPermissionInsertionIndex(List<InnerInterceptor> interceptors) {
        for (int i = 0; i < interceptors.size(); i++) {
            if (interceptors.get(i) instanceof PaginationInnerInterceptor) {
                return i;
            }
        }
        return interceptors.size();
    }

    private static boolean containsSameInstance(List<InnerInterceptor> list, InnerInterceptor candidate) {
        for (InnerInterceptor existing : list) {
            if (existing == candidate) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasAny(List<InnerInterceptor> list, Class<? extends InnerInterceptor> type) {
        for (InnerInterceptor existing : list) {
            if (type.isInstance(existing)) {
                return true;
            }
        }
        return false;
    }

    private static IllegalStateException conflictException(String beanName,
                                                           List<InnerInterceptor> chain,
                                                           String reason) {
        String chainDesc = chain.stream()
                .map(InnerInterceptorMergeBeanPostProcessor::describe)
                .collect(Collectors.joining(" -> ", "[", "]"));
        return new IllegalStateException(
                "MybatisPlusInterceptor '" + beanName + "' 校验失败: " + reason + "；实际链序=" + chainDesc);
    }

    private static String describe(InnerInterceptor interceptor) {
        return interceptor.getClass().getSimpleName() + "@" + Integer.toHexString(System.identityHashCode(interceptor));
    }

    static int priority(InnerInterceptor interceptor) {
        if (interceptor instanceof TenantLineInnerInterceptor) {
            return 100;
        }
        if (interceptor instanceof DataPermissionInterceptor) {
            return 200;
        }
        if (interceptor instanceof PaginationInnerInterceptor) {
            return 400;
        }
        return 300;
    }
}
