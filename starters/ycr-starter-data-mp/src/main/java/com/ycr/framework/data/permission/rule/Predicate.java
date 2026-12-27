package com.ycr.framework.data.permission.rule;

import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Objects;

/**
 * 数据权限结构化谓词：规则按已解析的 scope 决定本次产出哪种条件。
 *
 * <ul>
 *     <li>{@link Column}：结构化列条件（框架安全转义与标识符校验）；</li>
 *     <li>{@link Raw}：受控 SQL 逃生口（严禁拼接用户输入）；</li>
 *     <li>{@link And} / {@link Or}：结构化逻辑组合，显式保留分组与优先级；</li>
 *     <li>{@link Control#ALLOW_ALL}：仅放开当前层行权限，绝不取消租户、原业务 WHERE 或外层限制；</li>
 *     <li>{@link Control#DENY}：当前交集拒绝（{@code 1 = 0}）；</li>
 *     <li>{@link Control#SKIP}：不参与当前组合，全 SKIP 在受治理表上触发 fail-closed 拒绝。</li>
 * </ul>
 *
 * @author ycr
 */
public sealed interface Predicate {

    record Column(String column, Op op, Collection<?> values) implements Predicate {
        public Column {
            Objects.requireNonNull(column, "column must not be null");
            Objects.requireNonNull(op, "op must not be null");
            values = values == null ? List.of() : List.copyOf(values);
        }
    }

    record Raw(String sql) implements Predicate {
    }

    record And(List<Predicate> predicates) implements Predicate {
        public And {
            predicates = predicates == null ? List.of() : List.copyOf(predicates);
        }
    }

    record Or(List<Predicate> predicates) implements Predicate {
        public Or {
            predicates = predicates == null ? List.of() : List.copyOf(predicates);
        }
    }

    enum Control implements Predicate {
        SKIP,
        DENY,
        ALLOW_ALL
    }

    static Predicate skip() {
        return Control.SKIP;
    }

    static Predicate deny() {
        return Control.DENY;
    }

    static Predicate allowAll() {
        return Control.ALLOW_ALL;
    }

    static Predicate in(String column, Collection<?> values) {
        return new Column(column, Op.IN, values);
    }

    static Predicate notIn(String column, Collection<?> values) {
        return new Column(column, Op.NOT_IN, values);
    }

    static Predicate eq(String column, Object value) {
        return value == null ? Control.DENY : new Column(column, Op.EQ, List.of(value));
    }

    static Predicate ne(String column, Object value) {
        return value == null ? Control.DENY : new Column(column, Op.NE, List.of(value));
    }

    static Predicate and(Predicate... predicates) {
        return new And(predicates == null ? List.of() : Arrays.asList(predicates));
    }

    static Predicate and(Collection<? extends Predicate> predicates) {
        return new And(predicates == null ? List.of() : List.copyOf(predicates));
    }

    static Predicate or(Predicate... predicates) {
        return new Or(predicates == null ? List.of() : Arrays.asList(predicates));
    }

    static Predicate or(Collection<? extends Predicate> predicates) {
        return new Or(predicates == null ? List.of() : List.copyOf(predicates));
    }
}
