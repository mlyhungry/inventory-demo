package demo.inventory.query;

import com.mm.fruits.agent.core.*;
import demo.inventory.security.WarehouseScopeService;
import org.flywaydb.core.Flyway;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.security.access.AccessDeniedException;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class StockQueryDataSourceTest {
    private JdbcTemplate jdbc;
    private WarehouseScopeService scopes;
    private AgentQueryEngine queries;

    @BeforeEach
    void setUp() {
        var database = new JdbcDataSource();
        database.setURL("jdbc:h2:mem:inventory-" + java.util.UUID.randomUUID()
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        database.setUser("sa");
        Flyway.configure().dataSource(database).load().migrate();
        jdbc = new JdbcTemplate(database);
        scopes = new WarehouseScopeService(jdbc, "inventory-demo");
        var registry = new AgentSchemaRegistry();
        registry.register(StockSchema.definition());
        queries = new AgentQueryEngine(registry,
                new StockQueryDataSource(new NamedParameterJdbcTemplate(database), "inventory-demo"));
        grant("42", "A", "stock_planner");
        grant("43", "A", "stock_viewer");
        grant("44", "B", "stock_planner");
        stock(101, "A", "P01", 5, 2, 5, 12, true);
        stock(102, "A", "P02", 4, 4, 2, 8, true);
        stock(103, "A", "P03", 9, 1, 10, 15, true);
        stock(104, "A", "P04", 6, 1, 5, 10, true);
        stock(105, "A", "P05", 1, 0, 3, 9, false);
        stock(106, "B", "P01", 2, 1, 5, 20, true);
    }

    @Test
    void m1MatchesIndependentSqlAndRestrictsWarehouse() {
        var owner = scopes.current("42", "m1", "session-a").principal();
        AgentQueryResult result = queries.query(owner, spec(null));
        assertEquals(List.of(101L, 102L, 103L), result.rows().stream().map(row -> row.get("stockId")).toList());
        assertEquals(List.of(3, 0, 8), result.rows().stream().map(row -> row.get("available")).toList());
        assertEquals(List.of(9, 8, 7), result.rows().stream().map(row -> row.get("suggested")).toList());
        assertEquals(3, result.totalRows());
        var independent = jdbc.queryForList("""
                SELECT stock_id FROM inv_stock WHERE project_id = 'inventory-demo' AND warehouse_code = 'A'
                AND enabled = TRUE AND on_hand - reserved < safety_qty ORDER BY stock_id
                """, Long.class);
        assertEquals(independent, result.rows().stream().map(row -> (Long) row.get("stockId")).toList());
        assertEquals(List.of(106L), queries.query(scopes.current("44", "m1", "session-b").principal(), spec(null))
                .rows().stream().map(row -> row.get("stockId")).toList());
        assertEquals(3, queries.query(scopes.current("43", "m1", "session-c").principal(), spec(null)).totalRows());
        assertThrows(AccessDeniedException.class, () -> scopes.current("45", "m1", "session-d"));
    }

    @Test
    void scriptedProviderUsesCoreEngineAndOnlyReceivesSummary() {
        var owner = scopes.current("42", "m1", "session-a").principal();
        AgentModelProvider model = request -> {
            if (request.toolResults().isEmpty()) {
                assertEquals(List.of("query_stock"), request.tools().stream().map(AgentToolDefinition::name).toList());
                return new AgentModelResponse("r1", "", List.of(new AgentToolCall("call-1", "query_stock", Map.of())), null);
            }
            assertNull(request.toolResults().getFirst().result());
            assertEquals(Map.of("count", 3L), request.toolResults().getFirst().modelOutput());
            return new AgentModelResponse("r2", "查询完成", List.of(), null);
        };
        var run = new AgentEngine().run("查询低库存", owner, model, List.of(new StockQueryTool(queries)));
        assertEquals(2, run.modelTurns());
        assertEquals(1, run.toolCalls());
        AgentQueryResult result = (AgentQueryResult) run.toolResults().getFirst().result();
        assertEquals(3, result.totalRows());
        assertThrows(AgentQueryException.class, () -> new StockQueryTool(queries)
                .execute(Map.of("warehouse", "B"), owner));
    }

    private AgentQuerySpec spec(Integer max) {
        var filters = new java.util.ArrayList<AgentQuerySpec.Filter>();
        filters.add(new AgentQuerySpec.Filter("low", "eq", true));
        if (max != null) filters.add(new AgentQuerySpec.Filter("available", "lte", max));
        return new AgentQuerySpec("stock", filters, List.of("stockId", "available", "suggested"),
                List.of(), List.of(new AgentQuerySpec.Sort("stockId", "asc")), 1, 100);
    }

    private void grant(String user, String warehouse, String role) {
        jdbc.update("""
                INSERT INTO inv_grant(project_id,user_id,warehouse_code,role_name,active,auth_version)
                VALUES('inventory-demo',?,?,?,TRUE,1)
                """, user, warehouse, role);
    }

    private void stock(long id, String warehouse, String sku, int onHand, int reserved,
                       int safety, int target, boolean enabled) {
        jdbc.update("""
                INSERT INTO inv_stock(stock_id,project_id,warehouse_code,sku,on_hand,reserved,safety_qty,target_qty,enabled,version)
                VALUES(?,'inventory-demo',?,?,?,?,?,?,?,1)
                """, id, warehouse, sku, onHand, reserved, safety, target, enabled);
    }
}
