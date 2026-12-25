package com.ycr.framework.context.holder;

import com.ycr.framework.context.model.AuthorizedOperationContext;
import com.ycr.framework.context.propagation.CoreThreadContextAccessor;
import com.ycr.framework.context.servlet.ServletContextBinder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class AuthorizedOperationContextHolderTest {

    @AfterEach
    void tearDown() {
        AuthorizedOperationContextHolder.clear();
    }

    @Test
    @DisplayName("栈式操作依据应支持嵌套压栈恢复、歧义表示与Servlet清理")
    void stackShouldSupportNestingAmbiguityAndClear() {
        AuthorizedOperationContext outer = AuthorizedOperationContext.unique("order:export");
        AuthorizedOperationContext inner = AuthorizedOperationContext.unique("order:read");
        AuthorizedOperationContext ambiguous = AuthorizedOperationContext.ofAmbiguous();

        AuthorizedOperationContextHolder.push(outer);
        AuthorizedOperationContextHolder.push(inner);
        assertThat(AuthorizedOperationContextHolder.current()).isEqualTo(inner);
        assertThat(AuthorizedOperationContextHolder.stack()).containsExactly(outer, inner);

        AuthorizedOperationContextHolder.pop();
        assertThat(AuthorizedOperationContextHolder.current()).isEqualTo(outer);

        AuthorizedOperationContextHolder.push(ambiguous);
        assertThat(AuthorizedOperationContextHolder.current().ambiguous()).isTrue();
        assertThat(AuthorizedOperationContextHolder.current().isUnique()).isFalse();
        assertThat(AuthorizedOperationContextHolder.current().permissionCode()).isNull();

        new ServletContextBinder().clear();
        assertThat(AuthorizedOperationContextHolder.current()).isNull();
        assertThat(AuthorizedOperationContextHolder.stack()).isEmpty();
    }

    @Test
    @DisplayName("CoreThreadContextAccessor应捕获恢复并清理授权操作依据栈")
    void coreThreadContextAccessorShouldPropagateAndClearAuthorizedOperationStack() {
        CoreThreadContextAccessor accessor = new CoreThreadContextAccessor();
        AuthorizedOperationContext op = AuthorizedOperationContext.unique("customer:write");
        AuthorizedOperationContextHolder.push(op);

        Object snapshot = accessor.capture();
        AuthorizedOperationContextHolder.clear();
        assertThat(AuthorizedOperationContextHolder.stack()).isEmpty();

        accessor.restore(snapshot);
        assertThat(AuthorizedOperationContextHolder.stack()).isEqualTo(List.of(op));

        accessor.restore(null);
        assertThat(AuthorizedOperationContextHolder.stack()).isEmpty();
    }
}
