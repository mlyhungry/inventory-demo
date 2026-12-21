package demo.inventory.query;

import com.mm.fruits.agent.core.AgentEntityDefinition;
import com.mm.fruits.agent.core.AgentFieldDefinition;

import java.util.List;
import java.util.Set;

public final class StockSchema {
    private static final Set<String> ROLES = Set.of("stock_planner", "stock_viewer");
    private StockSchema() { }

    public static AgentEntityDefinition definition() {
        return new AgentEntityDefinition("stock", "当前用户可见仓库的低库存", List.of(
                new AgentFieldDefinition("stockId", "id", "库存行编号", Set.of("group", "in", "sort"), false, ROLES),
                new AgentFieldDefinition("available", "integer", "可用件数", Set.of("group", "lte"), false, ROLES),
                new AgentFieldDefinition("suggested", "integer", "建议补货件数", Set.of("group"), false, ROLES),
                new AgentFieldDefinition("low", "boolean", "低库存标记", Set.of("eq"), false, ROLES)),
                Set.of(), ROLES);
    }
}
