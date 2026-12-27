package com.ycr.framework.data.permission.handler;

import com.ycr.framework.data.permission.exception.DataPermissionException;
import com.ycr.framework.data.permission.rule.DataPermissionRule;
import com.ycr.framework.data.permission.rule.Op;
import com.ycr.framework.data.permission.rule.Predicate;
import com.ycr.framework.data.permission.scope.DataScope;
import net.sf.jsqlparser.JSQLParserException;
import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.expression.operators.conditional.AndExpression;
import net.sf.jsqlparser.expression.operators.conditional.OrExpression;
import net.sf.jsqlparser.expression.operators.relational.ParenthesedExpressionList;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import org.apache.ibatis.mapping.SqlCommandType;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 数据权限规则注册表 + 结构化谓词合并引擎（V1.1.1 §6.1 / §6.2）。
 *
 * <ul>
 *     <li>非受治理表返回 {@code null}（不追加行权限，保留租户与原业务 WHERE）；</li>
 *     <li>受治理表严格 fail-closed：未知命令、当前命令无匹配规则、当前 Mapper 无匹配规则、
 *         空有效范围、某活动帧内规则全 {@code SKIP} 均返回拒绝条件 {@code 1 = 0}；</li>
 *     <li>支持结构化 {@link Predicate.And}、{@link Predicate.Or} 与 {@link Predicate.Control#ALLOW_ALL}，
 *         保留显式 OR 分组与 AND/OR 优先级；</li>
 *     <li>多活动调用帧按外层到内层逐层取交集（AND），内层 {@code ALLOW_ALL} 绝不解除外层限制、租户条件或原业务 WHERE。</li>
 * </ul>
 *
 * @author ycr
 */
public class DataPermissionHandler {

    private static final Pattern SAFE_COLUMN_PATTERN =
            Pattern.compile("^[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_]*)?$");

    private final List<DataPermissionRule> rules = new ArrayList<>();
    private final Set<String> governedTables;

    public DataPermissionHandler() {
        this(List.of());
    }

    public DataPermissionHandler(Collection<String> governedTables) {
        this.governedTables = governedTables == null
                ? new HashSet<>()
                : governedTables.stream()
                .map(this::normalize)
                .filter(name -> !name.isEmpty())
                .collect(Collectors.toCollection(HashSet::new));
    }

    public void addRule(DataPermissionRule rule) {
        rules.add(rule);
    }

    /**
     * 判断指定表是否属于数据权限受治理表（与规则求值复用同一套表名规范化逻辑）。
     */
    public boolean isGovernedTable(String table) {
        String bare = strip(table);
        if (bare.isEmpty()) {
            return false;
        }
        return isGoverned(bare);
    }

    /**
     * 兼容单帧入口：构建某表在给定 scope/命令/方法下的合并条件。
     */
    public Expression buildExpression(String table, DataScope scope, SqlCommandType cmd, String mappedStatementId) {
        List<DataScope> scopes = scope == null ? List.of() : List.of(scope);
        return buildExpression(table, null, scopes, cmd, mappedStatementId);
    }

    /**
     * 多调用帧入口：对同表所有活动调用帧逐层求值并按 AND 组合。
     *
     * @return 需追加的条件表达式；{@code null} 仅表示非受治理表或所有活动帧均显式 {@code ALLOW_ALL}
     */
    public Expression buildExpression(String table,
                                      String tableAlias,
                                      List<DataScope> activeScopes,
                                      SqlCommandType cmd,
                                      String mappedStatementId) {
        String bare = strip(table);
        boolean governed = isGoverned(bare);
        if (!governed) {
            return null;
        }
        if (cmd == null || cmd == SqlCommandType.UNKNOWN) {
            return deny();
        }
        List<DataPermissionRule> matchingRules = new ArrayList<>();
        for (DataPermissionRule rule : rules) {
            if (!strip(rule.table()).equalsIgnoreCase(bare)) {
                continue;
            }
            if (!rule.commands().contains(cmd) || !rule.appliesTo(mappedStatementId)) {
                continue;
            }
            matchingRules.add(rule);
        }
        // 受治理表在当前命令或当前 Mapper 上无匹配规则 → fail-closed（不再放行）
        if (matchingRules.isEmpty()) {
            return deny();
        }
        if (activeScopes == null || activeScopes.isEmpty()) {
            return deny();
        }

        String sanitizedAlias = sanitizeAlias(tableAlias);
        boolean singleDomainSystem = isSingleResourceDomainSystem();
        List<Expression> frameExpressions = new ArrayList<>();
        for (DataScope frameScope : activeScopes) {
            EvalResult frameResult = evaluateFrame(matchingRules, frameScope, sanitizedAlias, singleDomainSystem);
            if (frameResult instanceof EvalResult.Deny || frameResult instanceof EvalResult.Skip) {
                // 任意活动帧拒绝或全 SKIP → 整次受治理访问 fail-closed（不得静默忽略外层约束或缺失映射）
                return deny();
            }
            if (frameResult instanceof EvalResult.Expr expr) {
                frameExpressions.add(expr.expression());
            }
            // EvalResult.AllowAll：仅放开当前层行范围，保留其余活动帧、租户条件与原业务 WHERE
        }

        if (frameExpressions.isEmpty()) {
            // 仅当全部活动帧均明确返回 ALLOW_ALL 时才不追加行权限条件
            return null;
        }
        return combineAnd(frameExpressions);
    }

    private EvalResult evaluateFrame(List<DataPermissionRule> matchingRules,
                                     DataScope scope,
                                     String tableAlias,
                                     boolean singleDomainSystem) {
        DataScope effectiveScope = scope == null ? DataScope.empty() : scope;
        if (effectiveScope.isEmpty()) {
            // 空范围（或 Resolver 返回 null 归并为空范围）无条件 fail-closed，避免被任何规则误放行
            return EvalResult.DENY;
        }
        if (!effectiveScope.hasResourceDomain() && !singleDomainSystem) {
            // B2-1：多资源域治理体系下，未声明（或空白规范化为空）资源域的范围（含 ALL 与同名 ownerIds/deptIds）
            // 禁止隐式通配任意受治理表，一律 fail-closed 拒绝。
            return EvalResult.DENY;
        }
        List<Predicate> rulePredicates = new ArrayList<>(matchingRules.size());
        for (DataPermissionRule rule : matchingRules) {
            // 同域或已确认单域兼容直接求值；显式声明不同资源域必须经由 mapForeignDomainPredicate 显式映射（默认 deny）
            Predicate predicate = effectiveScope.appliesToDomain(rule.resourceDomain(), singleDomainSystem)
                    ? rule.predicate(effectiveScope)
                    : rule.mapForeignDomainPredicate(effectiveScope);
            if (predicate == null) {
                return EvalResult.DENY;
            }
            rulePredicates.add(predicate);
        }
        return evaluate(new Predicate.And(rulePredicates), tableAlias);
    }

    /**
     * 基于当前实时注册的全部治理规则与受治理表判断整个治理体系是否严格属于单一资源域。
     *
     * <p>多张受治理表显式声明相同 {@code resourceDomain()} 视为单域兼容；
     * 存在两个及以上不同标准化资源域时视为多资源域体系，实时计算避免后续动态 addRule 命中过期判定。</p>
     */
    private boolean isSingleResourceDomainSystem() {
        Set<String> distinctDomains = new HashSet<>();
        Set<String> coveredTables = new HashSet<>();
        for (DataPermissionRule rule : rules) {
            String normalizedTable = normalize(rule.table());
            if (!normalizedTable.isEmpty()) {
                coveredTables.add(normalizedTable);
            }
            String normalizedDomain = DataScope.normalizeDomain(rule.resourceDomain());
            if (normalizedDomain != null) {
                distinctDomains.add(normalizedDomain);
            } else if (!normalizedTable.isEmpty()) {
                distinctDomains.add(normalizedTable);
            }
        }
        for (String governedTable : governedTables) {
            if (!coveredTables.contains(governedTable)) {
                distinctDomains.add(governedTable);
            }
        }
        return distinctDomains.size() == 1;
    }

    private EvalResult evaluate(Predicate predicate, String tableAlias) {
        if (predicate == null) {
            return EvalResult.DENY;
        }
        return switch (predicate) {
            case Predicate.Control control -> switch (control) {
                case ALLOW_ALL -> EvalResult.ALLOW_ALL;
                case DENY -> EvalResult.DENY;
                case SKIP -> EvalResult.SKIP;
            };
            case Predicate.Column column -> evaluateColumn(column, tableAlias);
            case Predicate.Raw raw -> evaluateRaw(raw);
            case Predicate.And and -> evaluateAnd(and.predicates(), tableAlias);
            case Predicate.Or or -> evaluateOr(or.predicates(), tableAlias);
        };
    }

    private EvalResult evaluateAnd(List<Predicate> children, String tableAlias) {
        if (children == null || children.isEmpty()) {
            return EvalResult.SKIP;
        }
        List<Expression> exprs = new ArrayList<>();
        boolean sawAllowAll = false;
        for (Predicate child : children) {
            EvalResult result = evaluate(child, tableAlias);
            if (result instanceof EvalResult.Deny) {
                return EvalResult.DENY;
            }
            if (result instanceof EvalResult.AllowAll) {
                sawAllowAll = true;
                continue;
            }
            if (result instanceof EvalResult.Skip) {
                continue;
            }
            if (result instanceof EvalResult.Expr expr) {
                exprs.add(expr.expression());
            }
        }
        if (!exprs.isEmpty()) {
            return new EvalResult.Expr(combineAnd(exprs));
        }
        return sawAllowAll ? EvalResult.ALLOW_ALL : EvalResult.SKIP;
    }

    private EvalResult evaluateOr(List<Predicate> children, String tableAlias) {
        if (children == null || children.isEmpty()) {
            return EvalResult.SKIP;
        }
        List<Expression> exprs = new ArrayList<>();
        boolean sawAllowAll = false;
        boolean sawDeny = false;
        for (Predicate child : children) {
            EvalResult result = evaluate(child, tableAlias);
            if (result instanceof EvalResult.AllowAll) {
                sawAllowAll = true;
                continue;
            }
            if (result instanceof EvalResult.Deny) {
                sawDeny = true;
                continue;
            }
            if (result instanceof EvalResult.Skip) {
                continue;
            }
            if (result instanceof EvalResult.Expr expr) {
                exprs.add(expr.expression());
            }
        }
        if (sawAllowAll) {
            return EvalResult.ALLOW_ALL;
        }
        if (!exprs.isEmpty()) {
            return new EvalResult.Expr(combineOr(exprs));
        }
        return sawDeny ? EvalResult.DENY : EvalResult.SKIP;
    }

    private EvalResult evaluateColumn(Predicate.Column column, String tableAlias) {
        String colName = column.column().trim();
        if (!SAFE_COLUMN_PATTERN.matcher(colName).matches()) {
            throw new DataPermissionException("非法数据权限列名: " + colName);
        }
        Collection<?> values = column.values();
        if (values == null || values.isEmpty()) {
            return EvalResult.DENY;
        }
        for (Object value : values) {
            if (value == null) {
                return EvalResult.DENY;
            }
        }
        String qualifiedCol = (tableAlias != null && !colName.contains("."))
                ? tableAlias + "." + colName
                : colName;
        String sql = switch (column.op()) {
            case IN -> qualifiedCol + " IN (" + literals(values) + ")";
            case NOT_IN -> qualifiedCol + " NOT IN (" + literals(values) + ")";
            case EQ -> qualifiedCol + " = " + literal(values.iterator().next());
            case NE -> qualifiedCol + " <> " + literal(values.iterator().next());
        };
        return new EvalResult.Expr(parse(sql));
    }

    private EvalResult evaluateRaw(Predicate.Raw raw) {
        if (raw.sql() == null || raw.sql().isBlank()) {
            throw new DataPermissionException("数据权限 Raw 条件不能为空");
        }
        Expression parsed = parse(raw.sql());
        if (parsed instanceof OrExpression) {
            parsed = new ParenthesedExpressionList<>(parsed);
        }
        return new EvalResult.Expr(parsed);
    }

    private Expression combineAnd(List<Expression> exprs) {
        Expression combined = null;
        for (Expression expr : exprs) {
            Expression safe = wrapOrIfNeeded(expr);
            combined = combined == null ? safe : new AndExpression(combined, safe);
        }
        return combined;
    }

    private Expression combineOr(List<Expression> exprs) {
        if (exprs.size() == 1) {
            return exprs.get(0);
        }
        Expression combined = null;
        for (Expression expr : exprs) {
            combined = combined == null ? expr : new OrExpression(combined, expr);
        }
        return new ParenthesedExpressionList<>(combined);
    }

    private Expression wrapOrIfNeeded(Expression expression) {
        return expression instanceof OrExpression ? new ParenthesedExpressionList<>(expression) : expression;
    }

    private boolean isGoverned(String bareTableName) {
        if (governedTables.isEmpty()) {
            return rules.stream().anyMatch(rule -> strip(rule.table()).equalsIgnoreCase(bareTableName));
        }
        return governedTables.contains(normalize(bareTableName));
    }

    private String sanitizeAlias(String tableAlias) {
        if (tableAlias == null) {
            return null;
        }
        String trimmed = strip(tableAlias).trim();
        if (trimmed.isEmpty() || !SAFE_COLUMN_PATTERN.matcher(trimmed).matches()) {
            return null;
        }
        return trimmed;
    }

    private String literals(Collection<?> values) {
        return values.stream().map(this::literal).collect(Collectors.joining(", "));
    }

    /** 数值/布尔原样；其余按字符串单引号转义（防注入）。 */
    private String literal(Object value) {
        if (value instanceof Number || value instanceof Boolean) {
            return value.toString();
        }
        return "'" + String.valueOf(value).replace("'", "''") + "'";
    }

    private Expression deny() {
        return parse("1 = 0");
    }

    private Expression parse(String sql) {
        try {
            return CCJSqlParserUtil.parseCondExpression(sql);
        } catch (JSQLParserException e) {
            throw new DataPermissionException("数据权限条件解析失败: " + sql, e);
        }
    }

    private String strip(String name) {
        return name == null ? "" : name.replace("`", "").replace("\"", "");
    }

    private String normalize(String name) {
        return strip(name).toLowerCase(Locale.ROOT).trim();
    }

    private sealed interface EvalResult {
        AllowAll ALLOW_ALL = new AllowAll();
        Deny DENY = new Deny();
        Skip SKIP = new Skip();

        final class AllowAll implements EvalResult {
        }

        final class Deny implements EvalResult {
        }

        final class Skip implements EvalResult {
        }

        record Expr(Expression expression) implements EvalResult {
        }
    }
}
