package com.ycr.framework.data.permission.scope;

import com.ycr.framework.context.holder.AuthorizedOperationContextHolder;
import com.ycr.framework.context.model.AuthorizedOperationContext;
import com.ycr.framework.context.propagation.CoreThreadContextAccessor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class DataScopeThreadContextAccessorTest {

    private final CoreThreadContextAccessor coreAccessor = new CoreThreadContextAccessor();
    private final DataScopeThreadContextAccessor accessor = new DataScopeThreadContextAccessor();

    @AfterEach
    void tearDown() {
        DataScopeContext.clear();
        AuthorizedOperationContextHolder.clear();
    }

    @Test
    @DisplayName("应捕获、恢复并清理按调用帧管理的数据范围与显式附加收窄栈")
    void shouldCaptureRestoreAndClearDataScopeFrames() {
        DataScope trusted = DataScope.builder().dimension("ownerIds", List.of(1001L)).build();
        DataScope narrowing = DataScope.builder().dimension("dept", List.of(10L)).build();
        AuthorizedOperationContextHolder.push(AuthorizedOperationContext.unique("customer:read"));
        DataScopeContext.push(narrowing);

        Object capturedCore = coreAccessor.capture();
        Object capturedScope = accessor.capture();
        DataScopeContext.clear();
        AuthorizedOperationContextHolder.clear();
        assertThat(DataScopeContext.hasExplicitFrames()).isFalse();

        coreAccessor.restore(capturedCore);
        accessor.restore(capturedScope);
        assertThat(DataScopeContext.hasExplicitFrames()).isTrue();
        assertThat(DataScopeContext.resolveActiveScopes(() -> trusted)).containsExactly(trusted, narrowing);

        accessor.restore(null);
        coreAccessor.restore(null);
        assertThat(DataScopeContext.hasExplicitFrames()).isFalse();
        assertThat(DataScopeContext.capture()).isNull();
    }
}
