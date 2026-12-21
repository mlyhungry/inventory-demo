package demo.inventory.operation;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mm.fruits.agent.core.*;
import demo.inventory.memory.InventoryResultSessionService;
import demo.inventory.query.StockQueryDataSource;
import demo.inventory.query.StockSchema;
import demo.inventory.query.StockSnapshotQueryService;
import demo.inventory.security.WarehouseScopeService;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.*;

/** 两个服务实例共用隔离 MySQL，以并发屏障验证唯一键和锁。 */
@EnabledIfEnvironmentVariable(named = "INV_IT_JDBC_URL", matches = ".+")
class RestockOperationMySqlIT {
    @Test
    void concurrentPreviewConfirmAndCancelConverge() throws Exception {
        var dataSource = new DriverManagerDataSource(System.getenv("INV_IT_JDBC_URL"),
                System.getenv("INV_IT_DB_USER"), System.getenv("INV_IT_DB_PASSWORD"));
        Flyway.configure().dataSource(dataSource).load().migrate();
        var jdbc = new JdbcTemplate(dataSource);
        String project = "op-it-" + UUID.randomUUID();
        long base = (UUID.randomUUID().getMostSignificantBits() & 0x3fffffffffffffffL) / 10 * 10;
        try {
            jdbc.update("""
                    INSERT INTO inv_grant(project_id,user_id,warehouse_code,role_name,active,auth_version)
                    VALUES(?,'42','A','stock_planner',TRUE,1)
                    """, project);
            stock(jdbc, project, base + 1, 5, 2, 5, 12);
            stock(jdbc, project, base + 2, 4, 4, 2, 8);
            var named = new NamedParameterJdbcTemplate(dataSource);
            var manager = new DataSourceTransactionManager(dataSource);
            var mapper = new ObjectMapper().findAndRegisterModules();
            var scopes = new WarehouseScopeService(jdbc, project);
            var registry = new AgentSchemaRegistry();
            registry.register(StockSchema.definition());
            Map<String, AgentScopedReferenceStore.Payload> cache = new HashMap<>();
            var store = new AgentScopedReferenceStore("inventory:agent:result-ref", new AgentScopedReferenceStore.Port() {
                public boolean putIfAbsent(String key, AgentScopedReferenceStore.Payload payload, Duration ttl) {
                    return cache.putIfAbsent(key, payload) == null;
                }
                public AgentScopedReferenceStore.Payload get(String key) { return cache.get(key); }
            });
            var engine = new AgentQueryEngine(registry, new StockQueryDataSource(named, project),
                    store, new AgentReferenceSemantics().register("stock", "stockId", "stock-row"));
            var sessions = new InventoryResultSessionService(jdbc, scopes,
                    new StockSnapshotQueryService(engine, named, manager, project), engine,
                    mapper, manager, project);
            var left = new RestockOperationService(jdbc, named, sessions, scopes, mapper, manager, project, true);
            var right = new RestockOperationService(jdbc, named, sessions, scopes, mapper, manager, project, true);
            String sid = sessions.createSession("42");
            var query = sessions.query("42", sid, "q1", null, null, null);
            for (int round = 0; round < 10; round++) {
                String key = "p" + round;
                var previews = race(20, i -> () -> (i % 2 == 0 ? left : right)
                        .preview("42", sid, key, query.resultVersion(), query.referenceToken()));
                String operation = previews.getFirst().operationId();
                assertTrue(previews.stream().allMatch(view -> operation.equals(view.operationId())));
                var confirms = race(20, i -> () -> (i % 2 == 0 ? left : right).confirm("42", operation));
                var receipt = confirms.getFirst().receipt();
                assertTrue(confirms.stream().allMatch(view -> "SUCCEEDED".equals(view.status())
                        && receipt.equals(view.receipt())));
                assertEquals(round + 1L, count(jdbc, "inv_todo", project));
                assertEquals((round + 1L) * 2, jdbc.queryForObject("""
                        SELECT COUNT(*) FROM inv_todo_line l JOIN inv_todo t ON t.todo_id = l.todo_id
                        WHERE t.project_id = ?
                        """, Long.class, project));
            }
            var pending = left.preview("42", sid, "cancel-race", query.resultVersion(), query.referenceToken());
            var competing = race(20, i -> () -> i % 2 == 0
                    ? left.confirm("42", pending.operationId()) : right.cancel("42", pending.operationId()));
            String status = competing.getFirst().status();
            assertTrue("SUCCEEDED".equals(status) || "CANCELLED".equals(status));
            assertTrue(competing.stream().allMatch(view -> status.equals(view.status())));
            assertEquals("SUCCEEDED".equals(status) ? 11L : 10L, count(jdbc, "inv_todo", project));
        } finally {
            jdbc.update("DELETE FROM inv_todo_line WHERE todo_id IN (SELECT todo_id FROM inv_todo WHERE project_id = ?)", project);
            jdbc.update("DELETE FROM inv_todo WHERE project_id = ?", project);
            jdbc.update("DELETE FROM inv_operation WHERE project_id = ?", project);
            jdbc.update("DELETE FROM inv_message WHERE project_id = ?", project);
            jdbc.update("DELETE FROM inv_session WHERE project_id = ?", project);
            jdbc.update("DELETE FROM inv_stock WHERE project_id = ?", project);
            jdbc.update("DELETE FROM inv_grant WHERE project_id = ?", project);
        }
    }

    private <T> List<T> race(int size, java.util.function.IntFunction<Callable<T>> task) throws Exception {
        try (var executor = Executors.newFixedThreadPool(size)) {
            var gate = new CountDownLatch(1);
            List<Future<T>> futures = new ArrayList<>();
            for (int i = 0; i < size; i++) {
                Callable<T> call = task.apply(i);
                futures.add(executor.submit(() -> { gate.await(); return call.call(); }));
            }
            gate.countDown();
            List<T> results = new ArrayList<>();
            for (Future<T> future : futures) results.add(future.get());
            return results;
        }
    }

    private long count(JdbcTemplate jdbc, String table, String project) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table + " WHERE project_id = ?", Long.class, project);
    }

    private void stock(JdbcTemplate jdbc, String project, long id, int onHand, int reserved, int safety, int target) {
        jdbc.update("""
                INSERT INTO inv_stock(stock_id,project_id,warehouse_code,sku,on_hand,reserved,safety_qty,target_qty,enabled,version)
                VALUES(?,?,'A',?,?,?,?,?,TRUE,1)
                """, id, project, "P" + id, onHand, reserved, safety, target);
    }
}
