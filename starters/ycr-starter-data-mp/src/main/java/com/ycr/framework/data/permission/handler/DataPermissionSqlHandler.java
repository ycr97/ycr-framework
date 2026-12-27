package com.ycr.framework.data.permission.handler;

import com.baomidou.mybatisplus.extension.plugins.handler.MultiDataPermissionHandler;
import com.ycr.framework.data.permission.scope.CommandTypeResolver;
import com.ycr.framework.data.permission.scope.DataScope;
import com.ycr.framework.data.permission.scope.DataScopeContext;
import com.ycr.framework.data.permission.scope.DataScopeResolver;
import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.expression.operators.conditional.OrExpression;
import net.sf.jsqlparser.expression.operators.relational.ParenthesedExpressionList;
import net.sf.jsqlparser.schema.Table;
import org.apache.ibatis.mapping.SqlCommandType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

import java.util.List;

/**
 * 数据权限 SQL 适配器：桥接按调用帧管理的数据范围体系与 MyBatis-Plus 数据权限拦截器。
 *
 * <p>执行顺序（B3 契约）：先复用 {@link DataPermissionHandler#isGovernedTable(String)} 判定当前表是否受治理，
 * 非受治理表直接短路返回 {@code null}（不触发 {@link DataScopeResolver}、不受歧义操作或解析器异常影响，
 * 且不影响租户拦截器对非受治理表的租户隔离）；仅受治理表才继续解析活动调用帧范围与规则条件。</p>
 *
 * @author ycr
 */
public class DataPermissionSqlHandler implements MultiDataPermissionHandler {

    private static final Logger log = LoggerFactory.getLogger(DataPermissionSqlHandler.class);

    private final DataPermissionHandler handler;
    private final DataScopeResolver resolver;
    private final CommandTypeResolver commandTypeResolver;
    private final boolean logApplied;

    public DataPermissionSqlHandler(DataPermissionHandler handler, DataScopeResolver resolver,
                                    CommandTypeResolver commandTypeResolver, boolean logApplied) {
        this.handler = handler;
        this.resolver = resolver;
        this.commandTypeResolver = commandTypeResolver;
        this.logApplied = logApplied;
    }

    @Override
    public Expression getSqlSegment(Table table, Expression where, String mappedStatementId) {
        // B3：非受治理表必须在解析 DataScope 之前短路返回 null，避免误拒公共表或触发额外/递归解析
        if (table == null || !handler.isGovernedTable(table.getName())) {
            return null;
        }
        List<DataScope> activeScopes = DataScopeContext.resolveActiveScopes(resolver);
        SqlCommandType cmd = commandTypeResolver.resolve(mappedStatementId);
        String alias = table.getAlias() == null ? null : table.getAlias().getName();
        Expression expression = handler.buildExpression(table.getName(), alias, activeScopes, cmd, mappedStatementId);
        if (expression instanceof OrExpression) {
            expression = new ParenthesedExpressionList<>(expression);
        }
        if (expression != null && logApplied && log.isDebugEnabled()) {
            log.debug("[data-permission] table={} alias={} cmd={} msId={} condition={} traceId={}",
                    table.getName(), alias, cmd, mappedStatementId, expression, MDC.get("traceId"));
        }
        return expression;
    }
}
