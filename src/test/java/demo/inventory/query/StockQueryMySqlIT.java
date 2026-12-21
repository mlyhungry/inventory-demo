package demo.inventory.query;

import com.mm.fruits.agent.core.*;
import demo.inventory.security.WarehouseScopeService;
import demo.inventory.memory.InventoryResultSessionService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

import java.util.List;
import java.util.UUID;
import java.util.Map;
import java.util.HashMap;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** 仅在显式指定隔离 MySQL 连接时执行。 */
@EnabledIfEnvironmentVariable(named = "INV_IT_JDBC_URL", matches = ".+")
class StockQueryMySqlIT {
    @Test
    void migrationsAndAuthorizedLowStockQueryRunOnMySql() {
        var dataSource = new DriverManagerDataSource(System.getenv("INV_IT_JDBC_URL"),
                System.getenv("INV_IT_DB_USER"), System.getenv("INV_IT_DB_PASSWORD"));
        Flyway.configure().dataSource(dataSource).load().migrate();
        var jdbc = new JdbcTemplate(dataSource);
        String project = "inv-it-" + UUID.randomUUID();
        long base = (UUID.randomUUID().getMostSignificantBits() & 0x3fffffffffffffffL) / 10 * 10;
        try {
            jdbc.update("""
                    INSERT INTO inv_grant(project_id,user_id,warehouse_code,role_name,active,auth_version)
                    VALUES(?, '42', 'A', 'stock_planner', TRUE, 1)
                    """, project);
            for (int i = 1; i <= 3; i++) {
                jdbc.update("""
                        INSERT INTO inv_stock(stock_id,project_id,warehouse_code,sku,on_hand,reserved,safety_qty,target_qty,enabled,version)
                        VALUES(?, ?, 'A', ?, ?, ?, ?, ?, TRUE, 1)
                        """, base + i, project, "P0" + i,
                        i == 1 ? 5 : i == 2 ? 4 : 9,
                        i == 1 ? 2 : i == 2 ? 4 : 1,
                        i == 1 ? 5 : i == 2 ? 2 : 10,
                        i == 1 ? 12 : i == 2 ? 8 : 15);
            }
            jdbc.update("""
                    INSERT INTO inv_stock(stock_id,project_id,warehouse_code,sku,on_hand,reserved,safety_qty,target_qty,enabled,version)
                    VALUES(?, ?, 'B', 'P01', 2, 1, 5, 20, TRUE, 1)
                    """, base + 4, project);
            var registry = new AgentSchemaRegistry();
            registry.register(StockSchema.definition());
            var engine = new AgentQueryEngine(registry,
                    new StockQueryDataSource(new NamedParameterJdbcTemplate(dataSource), project));
            var principal = new WarehouseScopeService(jdbc, project).current("42", "m1", "s1").principal();
            var spec = new AgentQuerySpec("stock", List.of(new AgentQuerySpec.Filter("low", "eq", true)),
                    List.of("stockId", "available", "suggested"), List.of(),
                    List.of(new AgentQuerySpec.Sort("stockId", "asc")), 1, 100);
            var result = engine.query(principal, spec);
            assertEquals(List.of(base + 1, base + 2, base + 3),
                    result.rows().stream().map(row -> row.get("stockId")).toList());
            assertEquals(3, result.totalRows());
            Map<String, AgentScopedReferenceStore.Payload> cache = new HashMap<>();
            var store = new AgentScopedReferenceStore("inventory:agent:result-ref", new AgentScopedReferenceStore.Port() {
                public boolean putIfAbsent(String key, AgentScopedReferenceStore.Payload payload, Duration ttl) {
                    return cache.putIfAbsent(key, payload) == null;
                }
                public AgentScopedReferenceStore.Payload get(String key) { return cache.get(key); }
            });
            var scopedEngine = new AgentQueryEngine(registry,
                    new StockQueryDataSource(new NamedParameterJdbcTemplate(dataSource), project), store,
                    new AgentReferenceSemantics().register("stock", "stockId", "stock-row"));
            var manager = new DataSourceTransactionManager(dataSource);
            var sessionService = new InventoryResultSessionService(jdbc, new WarehouseScopeService(jdbc, project),
                    new StockSnapshotQueryService(scopedEngine, new NamedParameterJdbcTemplate(dataSource), manager, project),
                    scopedEngine, new ObjectMapper().findAndRegisterModules(), manager, project);
            String session = sessionService.createSession("42");
            var m1 = sessionService.query("42", session, "m1", null, null, null);
            jdbc.update("""
                    INSERT INTO inv_stock(stock_id,project_id,warehouse_code,sku,on_hand,reserved,safety_qty,target_qty,enabled,version)
                    VALUES(?, ?, 'A', 'P05', 2, 1, 5, 10, TRUE, 1)
                    """, base + 5, project);
            var m2 = sessionService.query("42", session, "m2", 3, m1.resultVersion(), m1.referenceToken());
            assertEquals(List.of(base + 1, base + 2),
                    m2.rows().stream().map(row -> ((Number) row.get("stockId")).longValue()).toList());
            assertEquals(2, sessionService.history("42", session).size());
        } finally {
            jdbc.update("DELETE FROM inv_message WHERE project_id = ?", project);
            jdbc.update("DELETE FROM inv_session WHERE project_id = ?", project);
            jdbc.update("DELETE FROM inv_stock WHERE project_id = ?", project);
            jdbc.update("DELETE FROM inv_grant WHERE project_id = ?", project);
        }
    }
}
