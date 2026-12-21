package demo.inventory.query;

import com.mm.fruits.agent.core.*;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 模型只能选择受控的低库存查询参数，不能提交 SQL、仓库或用户编号。 */
public final class StockQueryTool implements AgentTool {
    private final AgentQueryEngine queries;

    public StockQueryTool(AgentQueryEngine queries) { this.queries = queries; }

    @Override
    public AgentToolDefinition definition() {
        return new AgentToolDefinition("query_stock", "查询当前用户授权仓库的低库存",
                Map.of("type", "object", "properties", Map.of("maxAvailable", Map.of("type", List.of("integer", "null"))),
                        "required", List.of("maxAvailable"),
                        "additionalProperties", false), Set.of("stock_planner", "stock_viewer"), true);
    }

    @Override
    public AgentToolExecution execute(Map<String, Object> arguments, AgentPrincipal principal) {
        if (arguments == null || arguments.keySet().stream().anyMatch(key -> !"maxAvailable".equals(key))) {
            throw new AgentQueryException("库存查询参数无效");
        }
        Integer max = null;
        Object raw = arguments.get("maxAvailable");
        if (raw != null) {
            if (!(raw instanceof Number number) || number.longValue() < 0 || number.longValue() > Integer.MAX_VALUE
                    || number.doubleValue() != number.longValue()) throw new AgentQueryException("可用件数无效");
            max = number.intValue();
        }
        List<AgentQuerySpec.Filter> filters = new ArrayList<>();
        filters.add(new AgentQuerySpec.Filter("low", "eq", true));
        if (max != null) filters.add(new AgentQuerySpec.Filter("available", "lte", max));
        var spec = new AgentQuerySpec("stock", filters, List.of("stockId", "available", "suggested"),
                List.of(), List.of(new AgentQuerySpec.Sort("stockId", "asc")), 1, 100);
        AgentQueryResult result = queries.query(principal, spec);
        return new AgentToolExecution(Map.of("count", result.totalRows()), result);
    }
}
