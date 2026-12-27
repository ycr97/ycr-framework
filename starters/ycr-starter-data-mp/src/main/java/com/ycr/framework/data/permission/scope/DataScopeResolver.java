package com.ycr.framework.data.permission.scope;

import com.ycr.framework.context.model.AuthorizedOperationContext;

/**
 * 可信数据范围解析 SPI：由平台/应用的可信权限策略基础设施（Spring Bean）实现，
 * 负责按当前主体、租户与已授权操作计算有效数据范围。
 *
 * <p>职责边界（B2-2 契约）：</p>
 * <ul>
 *     <li>唯一明确 {@code @RequirePermission} 帧调用 {@link #resolve(AuthorizedOperationContext)}
 *         （默认兼容委托无参 {@link #resolve()}）；</li>
 *     <li>歧义授权帧（{@code @RequireAnyPermission} 或多权限码叠加）仅通过
 *         {@link #resolveAmbiguous(AuthorizedOperationContext, String)} 获取可信有效范围，默认 fail-closed 返回 {@code null}；</li>
 *     <li>无 {@code @Require*} 的合法后台/定时任务仅通过 {@link #resolveTaskScope(String)} 获取可信有效范围，
 *         默认 fail-closed 返回 {@code null}；</li>
 *     <li>普通业务代码通过 {@link DataScopeContext#runWithScope} 压入的显式范围仅作为附加收窄条件（AND），
 *         绝不能替代本可信解析 SPI 或凭空建立授权。</li>
 * </ul>
 *
 * @author ycr
 */
@FunctionalInterface
public interface DataScopeResolver {

    /**
     * 兼容入口：按当前线程主体解析数据范围（仅在合法唯一授权帧内生效）。
     */
    DataScope resolve();

    /**
     * 按活动调用帧中的唯一已授权操作解析当前操作对应的有效数据范围。
     */
    default DataScope resolve(AuthorizedOperationContext operation) {
        return resolve();
    }

    /**
     * 歧义授权帧（如 {@code @RequireAnyPermission} 或多权限码叠加）的可信数据范围解析扩展点。
     *
     * <p>默认 fail-closed 返回 {@code null}（拒绝受治理访问）。覆写方必须基于当前主体及
     * {@link AuthorizedOperationContext#grantedPermissions()} 中实际通过鉴权的权限集合计算范围，
     * 返回 {@code null} 或空范围时框架将直接中止访问，绝不回退到普通显式范围。</p>
     *
     * @param operation    当前歧义授权帧（含经 {@code PermissionChecker} 验证通过的 {@code grantedPermissions}）
     * @param authorityKey 当前调用帧通过 {@link DataScopeContext#runWithOperationBasis} 声明且经框架校验已授权的权限码；未声明时为 {@code null}
     * @return 该帧对应的可信有效 {@link DataScope}；返回 {@code null} 或空范围将触发 fail-closed 拒绝
     */
    default DataScope resolveAmbiguous(AuthorizedOperationContext operation, String authorityKey) {
        return null;
    }

    /**
     * 无 {@code @Require*} 授权帧的合法后台/定时任务入口可信数据范围解析扩展点。
     *
     * <p>默认 fail-closed 返回 {@code null}（拒绝无授权依据的任务访问受治理表）。
     * 仅当任务通过 {@link DataScopeContext#runWithTaskAuthority} 声明任务授权标识且被本方法明确授权后，
     * 才返回对应可信有效 {@link DataScope}。</p>
     *
     * @param taskAuthorityKey 合法任务授权标识（非空）
     * @return 该任务对应的可信有效 {@link DataScope}；返回 {@code null} 或空范围将触发 fail-closed 拒绝
     */
    default DataScope resolveTaskScope(String taskAuthorityKey) {
        return null;
    }
}
