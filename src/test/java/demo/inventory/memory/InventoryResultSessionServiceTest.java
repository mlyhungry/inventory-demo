package demo.inventory.memory;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mm.fruits.agent.core.*;
import demo.inventory.query.StockQueryDataSource;
import demo.inventory.query.StockSchema;
import demo.inventory.query.StockSnapshotQueryService;
import demo.inventory.security.WarehouseScopeService;
import org.flywaydb.core.Flyway;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class InventoryResultSessionServiceTest {
    private JdbcTemplate jdbc;
    private InventoryResultSessionService sessions;
    private AgentQueryEngine queryEngine;
    private NamedParameterJdbcTemplate named;
    private DataSourceTransactionManager manager;
    private WarehouseScopeService scopes;
    private ObjectMapper mapper;

    @BeforeEach
    void setUp() {
        var database = new JdbcDataSource();
        database.setURL("jdbc:h2:mem:session-" + UUID.randomUUID()
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        database.setUser("sa");
        Flyway.configure().dataSource(database).load().migrate();
        jdbc = new JdbcTemplate(database);
        named = new NamedParameterJdbcTemplate(database);
        manager = new DataSourceTransactionManager(database);
        var registry = new AgentSchemaRegistry();
        registry.register(StockSchema.definition());
        Map<String, AgentScopedReferenceStore.Payload> cache = new HashMap<>();
        var store = new AgentScopedReferenceStore("inventory:agent:result-ref", new AgentScopedReferenceStore.Port() {
            public boolean putIfAbsent(String key, AgentScopedReferenceStore.Payload payload, Duration ttl) {
                return cache.putIfAbsent(key, payload) == null;
            }
            public AgentScopedReferenceStore.Payload get(String key) { return cache.get(key); }
        });
        queryEngine = new AgentQueryEngine(registry, new StockQueryDataSource(named, "inventory-demo"),
                store, new AgentReferenceSemantics().register("stock", "stockId", "stock-row"));
        scopes = new WarehouseScopeService(jdbc, "inventory-demo");
        var snapshots = new StockSnapshotQueryService(queryEngine, named, manager, "inventory-demo");
        mapper = new ObjectMapper().findAndRegisterModules();
        sessions = new InventoryResultSessionService(jdbc, scopes, snapshots, queryEngine,
                mapper, manager, "inventory-demo");
        jdbc.update("""
                INSERT INTO inv_grant(project_id,user_id,warehouse_code,role_name,active,auth_version)
                VALUES('inventory-demo','42','A','stock_planner',TRUE,1)
                """);
        stock(101, 5, 2, 5, 12);
        stock(102, 4, 4, 2, 8);
        stock(103, 9, 1, 10, 15);
    }

    @Test
    void m2StaysWithinM1EvenWhenNewLowStockAppears() {
        String sid = sessions.createSession("42");
        var first = sessions.query("42", sid, "m1", null, null, null);
        assertEquals(List.of(101L, 102L, 103L), ids(first));
        assertTrue(first.complete());
        assertNotNull(first.referenceToken());
        stock(107, 2, 1, 5, 10);
        var second = sessions.query("42", sid, "m2", 3, first.resultVersion(), first.referenceToken());
        assertEquals(List.of(101L, 102L), ids(second));
        assertEquals(List.of(9, 8), second.snapshots().stream().map(StockSnapshotQueryService.Snapshot::suggested).toList());
        assertEquals(List.of(101L, 102L), sessions.currentSelection("42", sid, second.resultVersion()).ids());
        assertEquals(2, sessions.history("42", sid).size());
        assertEquals(second.resultVersion(), sessions.query("42", sid, "m2", 3,
                first.resultVersion(), first.referenceToken()).resultVersion());
        assertEquals(4L, jdbc.queryForObject("SELECT COUNT(*) FROM inv_message", Long.class));
        assertThrows(AgentQueryException.class,
                () -> sessions.query("42", sid, "m3", 3, second.resultVersion(), first.referenceToken()));
        sessions.cancelCurrent("42", sid);
        assertThrows(AgentQueryException.class,
                () -> sessions.currentSelection("42", sid, second.resultVersion()));
    }

    @Test
    void changedGrantVersionHidesHistoryAndInvalidatesSelection() {
        String sid = sessions.createSession("42");
        var first = sessions.query("42", sid, "m1", null, null, null);
        jdbc.update("UPDATE inv_grant SET auth_version = 2 WHERE project_id = 'inventory-demo' AND user_id = '42'");
        assertThrows(AgentQueryException.class,
                () -> sessions.currentSelection("42", sid, first.resultVersion()));
        assertTrue(sessions.history("42", sid).isEmpty());
        assertThrows(AgentQueryException.class,
                () -> sessions.query("42", sid, "m2", 3, first.resultVersion(), first.referenceToken()));
    }

    @Test
    void movedStockIsNotDisclosedThroughOldHistory() {
        String sid = sessions.createSession("42");
        sessions.query("42", sid, "m1", null, null, null);
        assertEquals(1, sessions.history("42", sid).size());
        jdbc.update("UPDATE inv_stock SET warehouse_code = 'B', version = version + 1 WHERE stock_id = 101");
        assertTrue(sessions.history("42", sid).isEmpty());
    }

    @Test
    void cancellationDuringQueryPreventsLateResultPublication() {
        InventoryResultSessionService[] holder = new InventoryResultSessionService[1];
        var cancelingQuery = new StockSnapshotQueryService(queryEngine, named, manager, "inventory-demo") {
            @Override
            public Bundle query(AgentPrincipal principal, String authorizationVersion,
                                Integer maxAvailable, List<Long> withinIds) {
                Bundle result = super.query(principal, authorizationVersion, maxAvailable, withinIds);
                holder[0].cancelCurrent(principal.subjectId(), principal.sessionId());
                return result;
            }
        };
        holder[0] = new InventoryResultSessionService(jdbc, scopes, cancelingQuery, queryEngine,
                mapper, manager, "inventory-demo");
        String sid = holder[0].createSession("42");
        assertThrows(AgentQueryException.class, () -> holder[0].query("42", sid, "m1", null, null, null));
        assertEquals(0L, jdbc.queryForObject("SELECT COUNT(*) FROM inv_message", Long.class));
        assertThrows(AgentQueryException.class, () -> holder[0].currentSelection("42", sid, 1));
    }

    @Test
    void incompletePageCannotBecomeSelectedOperationRows() {
        String sid = sessions.createSession("42");
        for (long id = 200; id < 298; id++) stock(id, 2, 1, 5, 10);
        var reply = sessions.query("42", sid, "m1", null, null, null);
        assertEquals(101, reply.totalRows());
        assertEquals(100, reply.rows().size());
        assertFalse(reply.complete());
        assertNull(reply.referenceToken());
        assertThrows(AgentQueryException.class,
                () -> sessions.currentSelection("42", sid, reply.resultVersion()));
    }

    @Test
    void grantChangeBeforePublicationRejectsFetchedRows() {
        var changingQuery = new StockSnapshotQueryService(queryEngine, named, manager, "inventory-demo") {
            @Override
            public Bundle query(AgentPrincipal principal, String authorizationVersion,
                                Integer maxAvailable, List<Long> withinIds) {
                Bundle result = super.query(principal, authorizationVersion, maxAvailable, withinIds);
                jdbc.update("UPDATE inv_grant SET auth_version = 2 WHERE project_id = 'inventory-demo' AND user_id = '42'");
                return result;
            }
        };
        var service = new InventoryResultSessionService(jdbc, scopes, changingQuery, queryEngine,
                mapper, manager, "inventory-demo");
        String sid = service.createSession("42");
        assertThrows(AgentQueryException.class, () -> service.query("42", sid, "m1", null, null, null));
        assertEquals(0L, jdbc.queryForObject("SELECT COUNT(*) FROM inv_message", Long.class));
    }

    private List<Long> ids(InventoryResultSessionService.QueryReply reply) {
        return reply.rows().stream().map(row -> ((Number) row.get("stockId")).longValue()).toList();
    }

    private void stock(long id, int onHand, int reserved, int safety, int target) {
        jdbc.update("""
                INSERT INTO inv_stock(stock_id,project_id,warehouse_code,sku,on_hand,reserved,safety_qty,target_qty,enabled,version)
                VALUES(?,'inventory-demo','A',?,?,?,?,?,TRUE,1)
                """, id, "P" + id, onHand, reserved, safety, target);
    }
}
