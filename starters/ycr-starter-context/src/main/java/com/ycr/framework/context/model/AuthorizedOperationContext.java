package com.ycr.framework.context.model;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * 授权成功后建立的轻量操作依据（P2 建立，P3 数据权限消费）。
 *
 * <p>仅当当前受保护入口由唯一明确的 {@code @RequirePermission} 授权通过时，
 * {@link #isUnique()} 返回 {@code true} 且 {@link #permissionCode()} 非空；
 * 当存在 {@code @RequireAnyPermission} 或多个不同权限码约束时，{@link #ambiguous()} 为 {@code true}
 * 且 {@link #permissionCode()} 为 {@code null}，下游不得随意选取首个权限码。
 * {@link #grantedPermissions()} 仅记录本次调用在 {@code AuthorizeAspect} 中实际通过
 * {@code PermissionChecker} 校验的已授权权限码集合，用于防止业务调用方引用未授权的候选权限码。</p>
 *
 * @param permissionCode     唯一明确的已授权权限码；歧义时为 {@code null}
 * @param ambiguous          是否无法唯一确定操作权限码
 * @param grantedPermissions 本调用帧中经 {@code PermissionChecker} 实证已授权的权限码集合（不可变）
 * @author ycr
 */
public record AuthorizedOperationContext(String permissionCode, boolean ambiguous, Set<String> grantedPermissions) {

    public AuthorizedOperationContext {
        grantedPermissions = normalizePermissions(grantedPermissions);
        if (!ambiguous && permissionCode != null && !permissionCode.isBlank()) {
            String trimmed = permissionCode.trim();
            permissionCode = trimmed;
            if (!grantedPermissions.contains(trimmed)) {
                Set<String> merged = new LinkedHashSet<>(grantedPermissions);
                merged.add(trimmed);
                grantedPermissions = Set.copyOf(merged);
            }
        }
    }

    public AuthorizedOperationContext(String permissionCode, boolean ambiguous) {
        this(permissionCode, ambiguous,
                (!ambiguous && permissionCode != null && !permissionCode.isBlank())
                        ? Set.of(permissionCode.trim())
                        : Set.of());
    }

    public static AuthorizedOperationContext unique(String permissionCode) {
        if (permissionCode == null || permissionCode.isBlank()) {
            return ofAmbiguous();
        }
        String trimmed = permissionCode.trim();
        return new AuthorizedOperationContext(trimmed, false, Set.of(trimmed));
    }

    public static AuthorizedOperationContext ofAmbiguous() {
        return new AuthorizedOperationContext(null, true, Set.of());
    }

    /**
     * 构造歧义授权操作上下文，并附带本次调用中经 {@code PermissionChecker} 校验通过的实际已授权权限集合。
     */
    public static AuthorizedOperationContext ofAmbiguous(Collection<String> grantedPermissions) {
        return new AuthorizedOperationContext(null, true, normalizePermissions(grantedPermissions));
    }

    public boolean isUnique() {
        return !ambiguous && permissionCode != null && !permissionCode.isBlank();
    }

    /** 判断指定权限码是否属于本调用帧已实际通过鉴权的权限集合。 */
    public boolean hasGrantedPermission(String candidateCode) {
        return candidateCode != null && !candidateCode.isBlank()
                && grantedPermissions.contains(candidateCode.trim());
    }

    private static Set<String> normalizePermissions(Collection<String> permissions) {
        if (permissions == null || permissions.isEmpty()) {
            return Set.of();
        }
        Set<String> normalized = new LinkedHashSet<>();
        for (String code : permissions) {
            if (code != null && !code.isBlank()) {
                normalized.add(code.trim());
            }
        }
        return normalized.isEmpty() ? Set.of() : Set.copyOf(normalized);
    }
}
