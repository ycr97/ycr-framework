package com.ycr.framework.context.resolver;

import com.ycr.framework.context.model.UserContext;
import org.springframework.core.annotation.AnnotationAwareOrderComparator;

import java.util.ArrayList;
import java.util.List;

/**
 * 用户上下文解析链（Framework 默认本地单来源策略，可由扩展模块如 ycr-cloud 整体替换 Bean 接管多来源组合）。
 *
 * @author ycr
 */
public class UserContextResolverChain {

    private final List<UserContextResolver> resolvers;

    public UserContextResolverChain(List<UserContextResolver> resolvers) {
        this.resolvers = new ArrayList<>(resolvers == null ? List.of() : resolvers);
        AnnotationAwareOrderComparator.sort(this.resolvers);
    }

    /**
     * 按顺序调用支持的解析器，返回首个已验证用户上下文；若解析器显式抛出认证或依赖异常则直接向上中止。
     */
    public UserContext resolve(UserContextResolveRequest request) {
        for (UserContextResolver resolver : resolvers) {
            if (!resolver.supports(request)) {
                continue;
            }
            UserContext userContext = resolver.resolve(request);
            if (userContext != null) {
                return userContext;
            }
        }
        return null;
    }

    protected List<UserContextResolver> getResolvers() {
        return List.copyOf(resolvers);
    }
}
