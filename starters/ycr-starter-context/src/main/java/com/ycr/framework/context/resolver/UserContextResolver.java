package com.ycr.framework.context.resolver;

import com.ycr.framework.context.model.UserContext;
import org.springframework.core.Ordered;

/**
 * 用户上下文解析器（遵循 V1.1.1 §3.3 身份解析三态契约）。
 *
 * <ul>
 *     <li>{@link #supports(UserContextResolveRequest)} 返回 {@code false} 表示本来源不参与当前请求解析；</li>
 *     <li>参与解析且请求确实未提供本来源凭据时，{@link #resolve(UserContextResolveRequest)} 返回 {@code null}；</li>
 *     <li>提供有效凭据时返回已验证的 {@link UserContext}；</li>
 *     <li>已提供凭据但格式错误、重复、过期、已撤销、版本失效或校验失败时，必须抛出明确的认证异常（如 {@code ContextAuthException}），不得静默降级为 {@code null}；</li>
 *     <li>会话存储或数据库等认证基础设施不可用时，必须保留并传播独立依赖异常，不得降级为匿名或普通 401 凭据无效。</li>
 * </ul>
 *
 * @author ycr
 */
public interface UserContextResolver extends Ordered {

    /**
     * 当前解析器是否参与该请求的身份解析；返回 {@code false} 时上游组合链不得继续调用 {@link #resolve}。
     */
    boolean supports(UserContextResolveRequest request);

    /**
     * 解析当前请求对应的用户上下文。
     *
     * <p>仅在确认未提供本来源凭据时返回 {@code null}；提供有效凭据返回已验证 {@link UserContext}；
     * 已提供但无效、重复、过期或撤销的凭据抛出明确认证异常；依赖基础设施异常按原样向上传播。</p>
     */
    UserContext resolve(UserContextResolveRequest request);

    @Override
    default int getOrder() {
        return Ordered.LOWEST_PRECEDENCE;
    }
}
