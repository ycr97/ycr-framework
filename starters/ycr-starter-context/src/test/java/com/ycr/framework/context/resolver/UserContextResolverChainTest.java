package com.ycr.framework.context.resolver;

import com.ycr.framework.context.enums.UserContextSource;
import com.ycr.framework.context.exception.ContextAuthException;
import com.ycr.framework.context.model.UserContext;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * UserContextResolverChain 默认单来源策略测试。
 *
 * @author ycr
 */
class UserContextResolverChainTest {

    @Test
    @DisplayName("应按Order顺序调用支持的解析器并返回首个已验证身份")
    void shouldResolveByOrderAndSkipUnsupportedResolvers() {
        AtomicInteger secondInvocations = new AtomicInteger();
        UserContextResolver unsupported = new UserContextResolver() {
            @Override
            public boolean supports(UserContextResolveRequest request) {
                return false;
            }

            @Override
            public UserContext resolve(UserContextResolveRequest request) {
                throw new AssertionError("unsupported resolver must not be invoked");
            }

            @Override
            public int getOrder() {
                return 1;
            }
        };
        UserContextResolver first = new UserContextResolver() {
            @Override
            public boolean supports(UserContextResolveRequest request) {
                return true;
            }

            @Override
            public UserContext resolve(UserContextResolveRequest request) {
                UserContext user = new UserContext();
                user.setUserId(1001L);
                user.setSource(UserContextSource.TOKEN.name());
                return user;
            }

            @Override
            public int getOrder() {
                return 10;
            }
        };
        UserContextResolver second = new UserContextResolver() {
            @Override
            public boolean supports(UserContextResolveRequest request) {
                return true;
            }

            @Override
            public UserContext resolve(UserContextResolveRequest request) {
                secondInvocations.incrementAndGet();
                return null;
            }

            @Override
            public int getOrder() {
                return 20;
            }
        };

        UserContextResolverChain chain = new UserContextResolverChain(List.of(second, first, unsupported));
        UserContext resolved = chain.resolve(new UserContextResolveRequest(new MockHttpServletRequest(), "trace"));

        assertEquals(1001L, resolved.getUserId());
        assertEquals(0, secondInvocations.get());
    }

    @Test
    @DisplayName("解析器显式抛出认证异常时必须立即中止并向上抛出")
    void shouldPropagateAuthExceptionWithoutFallback() {
        AtomicInteger fallbackInvocations = new AtomicInteger();
        UserContextResolver failing = new UserContextResolver() {
            @Override
            public boolean supports(UserContextResolveRequest request) {
                return true;
            }

            @Override
            public UserContext resolve(UserContextResolveRequest request) {
                throw new ContextAuthException("invalid token");
            }

            @Override
            public int getOrder() {
                return 1;
            }
        };
        UserContextResolver fallback = new UserContextResolver() {
            @Override
            public boolean supports(UserContextResolveRequest request) {
                return true;
            }

            @Override
            public UserContext resolve(UserContextResolveRequest request) {
                fallbackInvocations.incrementAndGet();
                return new UserContext();
            }

            @Override
            public int getOrder() {
                return 2;
            }
        };

        UserContextResolverChain chain = new UserContextResolverChain(List.of(failing, fallback));
        assertThrows(ContextAuthException.class,
                () -> chain.resolve(new UserContextResolveRequest(new MockHttpServletRequest(), "trace")));
        assertEquals(0, fallbackInvocations.get());
    }

    @Test
    @DisplayName("无任何解析器返回身份时应返回null")
    void shouldReturnNullWhenNoResolverProvidesIdentity() {
        UserContextResolverChain chain = new UserContextResolverChain(List.of());
        assertNull(chain.resolve(new UserContextResolveRequest(new MockHttpServletRequest(), "trace")));
    }
}
