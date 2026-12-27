package com.ycr.framework.data.permission.scope;

import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 数据范围：维度名 → 当前主体可见值集合，并可选绑定所属资源域（{@code resourceDomain}）。
 *
 * <p>维度缺键表示「不适用」（规则应返回 Skip）；维度存在但值为空表示「适用但无授权」（规则应返回 Deny → 1=0）。
 * 当多资源域调用共存时，应通过 {@link Builder#resourceDomain(String)} 声明本范围所属的资源域，
 * 防止不同资源域仅因 {@code ownerIds}/{@code deptIds} 维度同名而被机械复用。</p>
 *
 * @author ycr
 */
public final class DataScope {

    private final Map<String, Collection<?>> dimensions;
    private final String resourceDomain;

    private DataScope(Map<String, Collection<?>> dimensions, String resourceDomain) {
        this.dimensions = dimensions;
        this.resourceDomain = normalizeDomain(resourceDomain);
    }

    public static DataScope empty() {
        return new DataScope(Map.of(), null);
    }

    public static Builder builder() {
        return new Builder();
    }

    /** 当前范围是否不含任何维度。 */
    public boolean isEmpty() {
        return dimensions.isEmpty();
    }

    /** 维度是否适用（键是否存在）。 */
    public boolean has(String dimension) {
        return dimensions.containsKey(dimension);
    }

    /** 维度可见值；缺键返回空集合。 */
    public Collection<?> values(String dimension) {
        Collection<?> v = dimensions.get(dimension);
        return v == null ? List.of() : v;
    }

    /** 当前范围声明的资源域（未声明时返回 {@code null}）。 */
    public String resourceDomain() {
        return resourceDomain;
    }

    /** 是否声明了显式资源域。 */
    public boolean hasResourceDomain() {
        return resourceDomain != null;
    }

    /**
     * 判断本范围是否直接适用于目标资源域（默认严格模式：未声明资源域时返回 {@code false}）。
     *
     * <p>多资源域体系下未声明资源域的范围禁止隐式通配；单资源域旧 Resolver 兼容仅由
     * {@link #appliesToDomain(String, boolean)} 在已确认全局单资源域时显式开启。</p>
     */
    public boolean appliesToDomain(String targetDomain) {
        return appliesToDomain(targetDomain, false);
    }

    /**
     * 判断本范围是否直接适用于目标资源域。
     *
     * @param targetDomain                  目标规则的资源域标识
     * @param allowUndeclaredInSingleDomain 仅当已确认整个治理体系仅包含单一资源域时才为 {@code true}
     */
    public boolean appliesToDomain(String targetDomain, boolean allowUndeclaredInSingleDomain) {
        String normalizedTarget = normalizeDomain(targetDomain);
        if (normalizedTarget == null) {
            return false;
        }
        if (resourceDomain == null) {
            return allowUndeclaredInSingleDomain;
        }
        return resourceDomain.equals(normalizedTarget);
    }

    /** 标准化资源域标识（去除反引号/双引号、去首尾空白并转小写；空白或无效返回 {@code null}）。 */
    public static String normalizeDomain(String domain) {
        if (domain == null) {
            return null;
        }
        String cleaned = domain.replace("`", "").replace("\"", "").trim().toLowerCase(Locale.ROOT);
        return cleaned.isEmpty() ? null : cleaned;
    }

    public static final class Builder {

        private final Map<String, Collection<?>> dimensions = new HashMap<>();
        private String resourceDomain;

        public Builder dimension(String name, Collection<?> values) {
            dimensions.put(name, values == null ? List.of() : List.copyOf(values));
            return this;
        }

        /** 声明本数据范围所属的资源域标识（例如表名或业务资源域名）。 */
        public Builder resourceDomain(String resourceDomain) {
            this.resourceDomain = resourceDomain;
            return this;
        }

        public DataScope build() {
            return new DataScope(Map.copyOf(dimensions), resourceDomain);
        }
    }
}
