package com.ycr.framework.context.model;

/**
 * 授权成功后建立的轻量操作依据（P2 建立，P3 数据权限消费）。
 *
 * <p>仅当当前受保护入口由唯一明确的 {@code @RequirePermission} 授权通过时，
 * {@link #isUnique()} 返回 {@code true} 且 {@link #permissionCode()} 非空；
 * 当存在 {@code @RequireAnyPermission} 或多个不同权限码约束时，{@link #ambiguous()} 为 {@code true}
 * 且 {@link #permissionCode()} 为 {@code null}，下游不得随意选取首个权限码。</p>
 *
 * @param permissionCode 唯一明确的已授权权限码；歧义时为 {@code null}
 * @param ambiguous      是否无法唯一确定操作权限码
 * @author ycr
 */
public record AuthorizedOperationContext(String permissionCode, boolean ambiguous) {

    public static AuthorizedOperationContext unique(String permissionCode) {
        if (permissionCode == null || permissionCode.isBlank()) {
            return ofAmbiguous();
        }
        return new AuthorizedOperationContext(permissionCode.trim(), false);
    }

    public static AuthorizedOperationContext ofAmbiguous() {
        return new AuthorizedOperationContext(null, true);
    }

    public boolean isUnique() {
        return !ambiguous && permissionCode != null && !permissionCode.isBlank();
    }
}
