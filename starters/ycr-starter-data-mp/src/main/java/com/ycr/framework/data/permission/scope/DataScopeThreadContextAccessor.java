package com.ycr.framework.data.permission.scope;

import com.ycr.framework.context.propagation.ThreadContextAccessor;

/** 将按调用帧管理的数据权限范围纳入统一线程上下文传播。 */
public class DataScopeThreadContextAccessor implements ThreadContextAccessor {

    @Override
    public Object capture() {
        return DataScopeContext.capture();
    }

    @Override
    public void restore(Object captured) {
        DataScopeContext.restore(captured);
    }
}
