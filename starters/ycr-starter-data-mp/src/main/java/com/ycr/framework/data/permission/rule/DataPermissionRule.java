package com.ycr.framework.data.permission.rule;

import com.ycr.framework.data.permission.scope.DataScope;
import org.apache.ibatis.mapping.SqlCommandType;

import java.util.EnumSet;
import java.util.Set;

/**
 * 数据权限规则 SPI：消费已解析的 {@link DataScope} 产出 {@link Predicate}。
 *
 * @author ycr
 */
public interface DataPermissionRule {

    /** 作用表（裸名，匹配不区分大小写）。 */
    String table();

    /** 按同资源域 scope 决定本次谓词（Column/Raw/And/Or/AllowAll/Skip/Deny）。 */
    Predicate predicate(DataScope scope);

    /**
     * 本规则所属资源域标识，默认取表名。
     *
     * <p>当活动调用帧中的 {@link DataScope} 显式声明了不同的 {@code resourceDomain} 时，
     * 框架不会将其直接传给 {@link #predicate(DataScope)}，而是调用 {@link #mapForeignDomainPredicate(DataScope)}。</p>
     */
    default String resourceDomain() {
        return table();
    }

    /**
     * 跨资源域范围映射扩展点：仅当业务明确定义跨资源域关系时覆写，默认 fail-closed 返回 {@link Predicate#deny()}。
     */
    default Predicate mapForeignDomainPredicate(DataScope foreignScope) {
        return Predicate.deny();
    }

    /** 作用语句，默认 SELECT/UPDATE/DELETE 三种。 */
    default Set<SqlCommandType> commands() {
        return EnumSet.of(SqlCommandType.SELECT, SqlCommandType.UPDATE, SqlCommandType.DELETE);
    }

    /** 细粒度按 mapper 方法生效/取反，默认全生效。 */
    default boolean appliesTo(String mappedStatementId) {
        return true;
    }
}
