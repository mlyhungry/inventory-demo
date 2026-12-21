package demo.inventory.operation;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mm.fruits.agent.core.*;
import demo.inventory.memory.InventoryResultSessionService;
import demo.inventory.query.StockQueryDataSource;
import demo.inventory.query.StockSchema;
import demo.inventory.query.StockSnapshotQueryService;
import demo.inventory.security.WarehouseScopeService;
import org.flywaydb.core.Flyway;
import org.h2.jdbcx.JdbcDataSource;
import org.h2.api.Trigger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

import java.time.Duration;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class RestockOperationServiceTest {
    private JdbcTemplate jdbc;
    private InventoryResultSessionService sessions;
    private RestockOperationService operations;
    private String sid;
    private InventoryResultSessionService.QueryReply m2;

    @BeforeEach
    void setUp() {
        var database = new JdbcDataSource();
        database.setURL("jdbc:h2:mem:operation-" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        database.setUser("sa");
        Flyway.configure().dataSource(database).load().migrate();
        jdbc = new JdbcTemplate(database);
        var named = new NamedParameterJdbcTemplate(database);
        var manager = new DataSourceTransactionManager(database);
        var mapper = new ObjectMapper().findAndRegisterModules();
        var scopes = new WarehouseScopeService(jdbc, "inventory-demo");
        var registry = new AgentSchemaRegistry();
        registry.register(StockSchema.definition());
        Map<String, AgentScopedReferenceStore.Payload> cache = new HashMap<>();
        var store = new AgentScopedReferenceStore("inventory:agent:result-ref", new AgentScopedReferenceStore.Port() {
            public boolean putIfAbsent(String key, AgentScopedReferenceStore.Payload payload, Duration ttl) {
                return cache.putIfAbsent(key, payload) == null;
            }
            public AgentScopedReferenceStore.Payload get(String key) { return cache.get(key); }
        });
        var engine = new AgentQueryEngine(registry, new StockQueryDataSource(named, "inventory-demo"),
                store, new AgentReferenceSemantics().register("stock", "stockId", "stock-row"));
        sessions = new InventoryResultSessionService(jdbc, scopes,
                new StockSnapshotQueryService(engine, named, manager, "inventory-demo"), engine,
                mapper, manager, "inventory-demo");
        operations = new RestockOperationService(jdbc, named, sessions, scopes, mapper, manager, "inventory-demo", true);
        jdbc.update("""
                INSERT INTO inv_grant(project_id,user_id,warehouse_code,role_name,active,auth_version)
                VALUES('inventory-demo','42','A','stock_planner',TRUE,1)
                """);
        stock(101, 5, 2, 5, 12);
        stock(102, 4, 4, 2, 8);
        stock(103, 9, 1, 10, 15);
        sid = sessions.createSession("42");
        var m1 = sessions.query("42", sid, "m1", null, null, null);
        m2 = sessions.query("42", sid, "m2", 3, m1.resultVersion(), m1.referenceToken());
    }

    @Test
    void previewThenConfirmOnlyOnceAndReceiptSurvivesDeletedSession() {
        var preview = preview("m3");
        assertEquals("PREPARED", preview.status());
        assertEquals(2, preview.preview().size());
        assertEquals(17, preview.preview().stream().mapToInt(RestockOperationService.Line::qty).sum());
        assertEquals(preview.operationId(), preview("m3").operationId());
        assertEquals(preview.expiresAt(), preview("m3").expiresAt());
        assertThrows(AgentQueryException.class,
                () -> operations.preview("42", sid, "m3", m2.resultVersion(), "other-token"));
        var first = operations.confirm("42", preview.operationId());
        assertEquals("SUCCEEDED", first.status());
        assertEquals(17, first.receipt().totalQty());
        assertEquals(first.receipt(), operations.confirm("42", preview.operationId()).receipt());
        assertEquals(first.receipt(), operations.get("42", preview.operationId()).receipt());
        assertEquals("SUCCEEDED", operations.cancel("42", preview.operationId()).status());
        assertEquals(1L, count("inv_todo"));
        assertEquals(2L, count("inv_todo_line"));
        sessions.deleteSession("42", sid);
        assertEquals(first.receipt(), operations.get("42", preview.operationId()).receipt());
        assertEquals(1L, count("inv_todo"));
    }

    @Test
    void cancellationAndStockChangeNeverCreateTodo() {
        var first = preview("m3");
        assertEquals("CANCELLED", operations.cancel("42", first.operationId()).status());
        assertEquals("CANCELLED", operations.confirm("42", first.operationId()).status());
        var second = preview("m4");
        jdbc.update("UPDATE inv_stock SET on_hand = 6, version = 2 WHERE stock_id = 101");
        assertEquals("INVALIDATED", operations.confirm("42", second.operationId()).status());
        assertEquals(0L, count("inv_todo"));
    }

    @Test
    void revokedGrantAndOtherOwnerCannotUseOperation() {
        var first = preview("m3");
        assertThrows(AgentQueryException.class, () -> operations.get("43", first.operationId()));
        jdbc.update("UPDATE inv_grant SET active = FALSE,auth_version = 2 WHERE user_id = '42'");
        assertThrows(RuntimeException.class, () -> operations.confirm("42", first.operationId()));
        assertEquals(0L, count("inv_todo"));
    }

    @Test
    void lineInsertFailureRollsBackHeaderAndSuccess() {
        var first = preview("m3");
        jdbc.execute("DROP TABLE inv_todo_line");
        assertThrows(RuntimeException.class, () -> operations.confirm("42", first.operationId()));
        assertEquals(0L, count("inv_todo"));
        assertEquals("PREPARED", operations.get("42", first.operationId()).status());
    }

    @Test
    void secondLineFailureRollsBackFirstLineHeaderAndReceipt() {
        var pending = preview("m3");
        FailSecondLine.calls.set(0);
        jdbc.execute("CREATE TRIGGER fail_second_line BEFORE INSERT ON inv_todo_line FOR EACH ROW CALL '"
                + FailSecondLine.class.getName() + "'");
        assertThrows(RuntimeException.class, () -> operations.confirm("42", pending.operationId()));
        assertEquals(2, FailSecondLine.calls.get());
        assertEquals(0L, count("inv_todo"));
        assertEquals(0L, count("inv_todo_line"));
        assertEquals("PREPARED", operations.get("42", pending.operationId()).status());
        jdbc.execute("DROP TRIGGER fail_second_line");
        assertEquals("SUCCEEDED", operations.confirm("42", pending.operationId()).status());
        assertEquals(1L, count("inv_todo"));
        assertEquals(2L, count("inv_todo_line"));
    }

    @Test
    void receiptUpdateFailureRollsBackAllInsertedRows() {
        var pending = preview("m3");
        FailOperationUpdate.calls.set(0);
        jdbc.execute("CREATE TRIGGER fail_operation_update BEFORE UPDATE ON inv_operation FOR EACH ROW CALL '"
                + FailOperationUpdate.class.getName() + "'");
        assertThrows(RuntimeException.class, () -> operations.confirm("42", pending.operationId()));
        assertEquals(1, FailOperationUpdate.calls.get());
        assertEquals(0L, count("inv_todo"));
        assertEquals(0L, count("inv_todo_line"));
        assertEquals("PREPARED", operations.get("42", pending.operationId()).status());
        jdbc.execute("DROP TRIGGER fail_operation_update");
        var confirmed = operations.confirm("42", pending.operationId());
        assertEquals("SUCCEEDED", confirmed.status());
        assertEquals(17, confirmed.receipt().totalQty());
        assertEquals(confirmed.receipt(), operations.get("42", pending.operationId()).receipt());
    }

    public static final class FailSecondLine implements Trigger {
        static final AtomicInteger calls = new AtomicInteger();
        public void fire(Connection connection, Object[] oldRow, Object[] newRow) throws SQLException {
            if (calls.incrementAndGet() == 2) throw new SQLException("synthetic second-line failure");
        }
    }

    public static final class FailOperationUpdate implements Trigger {
        static final AtomicInteger calls = new AtomicInteger();
        public void fire(Connection connection, Object[] oldRow, Object[] newRow) throws SQLException {
            calls.incrementAndGet();
            throw new SQLException("synthetic receipt-update failure");
        }
    }

    @Test
    void deletingSessionCancelsPendingPreviewButKeepsOperation() {
        var pending = preview("m3");
        sessions.deleteSession("42", sid);
        assertEquals("CANCELLED", operations.get("42", pending.operationId()).status());
        assertEquals("CANCELLED", operations.confirm("42", pending.operationId()).status());
        assertEquals(0L, count("inv_todo"));
    }

    @Test
    void viewerCannotPrepareAndExpiredPreviewCannotExecute() {
        jdbc.update("UPDATE inv_grant SET role_name = 'stock_viewer',auth_version = 2 WHERE user_id = '42'");
        assertThrows(AgentQueryException.class, () -> preview("m3"));
        jdbc.update("UPDATE inv_grant SET role_name = 'stock_planner',auth_version = 3 WHERE user_id = '42'");
        var refreshed = sessions.query("42", sid, "m4", 3, null, null);
        var pending = operations.preview("42", sid, "m5", refreshed.resultVersion(), refreshed.referenceToken());
        jdbc.update("UPDATE inv_operation SET expire_time = DATEADD('SECOND', -1, CURRENT_TIMESTAMP) WHERE operation_id = ?",
                pending.operationId());
        assertEquals("EXPIRED", operations.confirm("42", pending.operationId()).status());
        assertEquals(0L, count("inv_todo"));
    }

    @Test
    void restoredGrantCannotReviveOldPreview() {
        var pending = preview("m3");
        jdbc.update("UPDATE inv_grant SET active = FALSE,auth_version = 2 WHERE user_id = '42'");
        assertThrows(RuntimeException.class, () -> operations.confirm("42", pending.operationId()));
        jdbc.update("UPDATE inv_grant SET active = TRUE,auth_version = 3 WHERE user_id = '42'");
        assertEquals("INVALIDATED", operations.confirm("42", pending.operationId()).status());
        assertEquals(0L, count("inv_todo"));
    }

    @Test
    void previewAcceptsTwentyCompleteRowsAndRejectsTwentyOneWithoutTruncation() {
        for (long id = 200; id < 217; id++) stock(id, 2, 1, 5, 10);
        var twenty = sessions.query("42", sid, "twenty-query", null, null, null);
        assertEquals(20, twenty.rows().size());
        var preview = operations.preview("42", sid, "twenty-preview",
                twenty.resultVersion(), twenty.referenceToken());
        assertEquals(20, preview.preview().size());
        stock(217, 2, 1, 5, 10);
        var twentyOne = sessions.query("42", sid, "twenty-one-query", null, null, null);
        assertEquals(21, twentyOne.rows().size());
        assertThrows(AgentQueryException.class, () -> operations.preview("42", sid, "twenty-one-preview",
                twentyOne.resultVersion(), twentyOne.referenceToken()));
        assertEquals(1L, count("inv_operation"));
        assertEquals(0L, count("inv_todo"));
    }

    private RestockOperationService.View preview(String key) {
        return operations.preview("42", sid, key, m2.resultVersion(), m2.referenceToken());
    }

    private long count(String table) { return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Long.class); }

    private void stock(long id, int onHand, int reserved, int safety, int target) {
        jdbc.update("""
                INSERT INTO inv_stock(stock_id,project_id,warehouse_code,sku,on_hand,reserved,safety_qty,target_qty,enabled,version)
                VALUES(?,'inventory-demo','A',?,?,?,?,?,TRUE,1)
                """, id, "P" + id, onHand, reserved, safety, target);
    }
}
