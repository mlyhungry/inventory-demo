package demo.inventory.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mm.fruits.agent.core.*;
import demo.inventory.memory.InventoryResultSessionService;
import demo.inventory.operation.RestockOperationService;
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
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.CancellationException;

import static org.junit.jupiter.api.Assertions.*;

class InventoryChatServiceTest {
    private JdbcTemplate jdbc;
    private WarehouseScopeService scopes;
    private InventoryResultSessionService sessions;
    private RestockOperationService operations;
    private InventoryChatService chats;

    @BeforeEach
    void setUp() {
        var database = new JdbcDataSource();
        database.setURL("jdbc:h2:mem:chat-" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        database.setUser("sa");
        Flyway.configure().dataSource(database).load().migrate();
        jdbc = new JdbcTemplate(database);
        var named = new NamedParameterJdbcTemplate(database);
        var manager = new DataSourceTransactionManager(database);
        var mapper = new ObjectMapper().findAndRegisterModules();
        scopes = new WarehouseScopeService(jdbc, "inventory-demo");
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
        chats = new InventoryChatService(sessions, operations, scopes, new AgentEngine(), true, true);
        jdbc.update("""
                INSERT INTO inv_grant(project_id,user_id,warehouse_code,role_name,active,auth_version)
                VALUES('inventory-demo','42','A','stock_planner',TRUE,1)
                """);
        stock(101, 5, 2, 5, 12);
        stock(102, 4, 4, 2, 8);
        stock(103, 9, 1, 10, 15);
    }

    @Test
    void threeChineseTurnsUseScopedResultThenExplicitConfirmation() {
        String sid = sessions.createSession("42");
        var first = chats.chat("42", new InventoryChatService.Input(sid, "m1", "查一下我负责仓库的低库存", false, null),
                script("query_stock", Map.of()));
        assertEquals("QUERY", first.kind());
        assertEquals(3, first.query().rows().size());
        assertEquals(2, first.modelTurns());
        assertEquals(1, first.toolCalls());
        stock(107, 2, 1, 5, 10);
        var second = chats.chat("42", new InventoryChatService.Input(sid, "m2", "其中只看可用不超过 3 件的",
                true, first.query().resultVersion()), script("query_stock", Map.of("maxAvailable", 3)));
        assertEquals("QUERY", second.kind());
        assertEquals(List.of(101L, 102L), second.query().rows().stream()
                .map(row -> ((Number) row.get("stockId")).longValue()).toList());
        var third = chats.chat("42", new InventoryChatService.Input(sid, "m3", "给这些建一张我的补货待办",
                true, second.query().resultVersion()), script("prepare_restock_todo",
                Map.of("ref", second.query().referenceToken())));
        assertEquals("PREVIEW", third.kind());
        assertEquals("PREPARED", third.preview().status());
        assertEquals(0L, jdbc.queryForObject("SELECT COUNT(*) FROM inv_todo", Long.class));
        var retryQuery = chats.chat("42", new InventoryChatService.Input(sid, "m2",
                "其中只看可用不超过 3 件的", true, first.query().resultVersion()),
                request -> { throw new AssertionError("重试不应调用模型"); });
        assertEquals(second.query().resultVersion(), retryQuery.query().resultVersion());
        assertEquals(0, retryQuery.modelTurns());
        assertThrows(AgentQueryException.class, () -> chats.chat("42",
                new InventoryChatService.Input(sid, "m3", "换成其他库存", true, second.query().resultVersion()),
                request -> { throw new AssertionError("冲突不应调用模型"); }));
        var receipt = operations.confirm("42", third.preview().operationId()).receipt();
        assertEquals(17, receipt.totalQty());
        assertEquals(receipt, operations.get("42", third.preview().operationId()).receipt());
        var retryPreview = chats.chat("42", new InventoryChatService.Input(sid, "m3",
                "给这些建一张我的补货待办", true, second.query().resultVersion()),
                request -> { throw new AssertionError("重试不应调用模型"); });
        assertEquals("SUCCEEDED", retryPreview.preview().status());
        assertEquals(third.preview().operationId(), retryPreview.preview().operationId());
    }

    @Test
    void modelClaimWithoutSuccessfulToolCannotWrite() {
        String sid = sessions.createSession("42");
        var answer = chats.chat("42", new InventoryChatService.Input(sid, "m1", "直接创建待办", false, null),
                request -> new AgentModelResponse("fake", "已创建", List.of(), null));
        assertEquals("CLARIFY", answer.kind());
        assertNull(answer.preview());
        assertEquals(0L, jdbc.queryForObject("SELECT COUNT(*) FROM inv_todo", Long.class));
    }

    @Test
    void cancelDuringModelCallPreventsLateToolExecution() throws Exception {
        String sid = sessions.createSession("42");
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var executor = Executors.newSingleThreadExecutor()) {
            var pending = executor.submit(() -> chats.chat("42",
                    new InventoryChatService.Input(sid, "m1", "查低库存", false, null), request -> {
                        started.countDown();
                        try { release.await(3, TimeUnit.SECONDS); }
                        catch (InterruptedException ex) { Thread.currentThread().interrupt(); }
                        return new AgentModelResponse("r", "", List.of(new AgentToolCall("c", "query_stock", Map.of())), null);
                    }));
            assertTrue(started.await(3, TimeUnit.SECONDS));
            assertTrue(chats.cancel("42", sid, "m1").runningRequestCancelled());
            release.countDown();
            assertInstanceOf(CancellationException.class, assertThrows(ExecutionException.class, pending::get).getCause());
            assertEquals(0L, jdbc.queryForObject("SELECT COUNT(*) FROM inv_message", Long.class));
        }
    }

    @Test
    void anotherInstanceCannotStartSecondMessageWhileSessionIsClaimed() throws Exception {
        String sid = sessions.createSession("42");
        var other = new InventoryChatService(sessions, operations, scopes, new AgentEngine(), true, true);
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var executor = Executors.newSingleThreadExecutor()) {
            var pending = executor.submit(() -> chats.chat("42", new InventoryChatService.Input(
                    sid, "first", "查低库存", false, null), request -> {
                started.countDown();
                try { assertTrue(release.await(3, TimeUnit.SECONDS)); }
                catch (InterruptedException ex) { Thread.currentThread().interrupt(); }
                return new AgentModelResponse("r", "稍后重试", List.of(), null);
            }));
            assertTrue(started.await(3, TimeUnit.SECONDS));
            var busy = assertThrows(AgentQueryException.class, () -> other.chat("42",
                    new InventoryChatService.Input(sid, "second", "查低库存", false, null),
                    request -> { throw new AssertionError("BUSY 不应调用模型"); }));
            assertTrue(busy.getMessage().contains("正在处理"));
            release.countDown();
            assertEquals("CLARIFY", pending.get().kind());
            assertEquals("CLARIFY", other.chat("42", new InventoryChatService.Input(
                    sid, "second", "查低库存", false, null),
                    request -> new AgentModelResponse("r2", "", List.of(), null)).kind());
        }
    }

    @Test
    void expiredLeaseTakeoverFencesOldToolAndOldRelease() throws Exception {
        String sid = sessions.createSession("42");
        var other = new InventoryChatService(sessions, operations, scopes, new AgentEngine(), true, true);
        var firstStarted = new CountDownLatch(1);
        var firstRelease = new CountDownLatch(1);
        var secondStarted = new CountDownLatch(1);
        var secondRelease = new CountDownLatch(1);
        var firstTurns = new AtomicInteger();
        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> chats.chat("42", new InventoryChatService.Input(
                    sid, "old", "查低库存", false, null), request -> {
                if (firstTurns.incrementAndGet() == 1) {
                    firstStarted.countDown();
                    try { assertTrue(firstRelease.await(3, TimeUnit.SECONDS)); }
                    catch (InterruptedException ex) { Thread.currentThread().interrupt(); }
                    return new AgentModelResponse("r1", "", List.of(
                            new AgentToolCall("c1", "query_stock", Map.of())), null);
                }
                return new AgentModelResponse("r2", "", List.of(), null);
            }));
            assertTrue(firstStarted.await(3, TimeUnit.SECONDS));
            jdbc.update("UPDATE inv_session SET message_lease_until = TIMESTAMP '2000-01-01 00:00:00' WHERE session_id = ?", sid);
            var second = executor.submit(() -> other.chat("42", new InventoryChatService.Input(
                    sid, "new", "查低库存", false, null), request -> {
                secondStarted.countDown();
                try { assertTrue(secondRelease.await(3, TimeUnit.SECONDS)); }
                catch (InterruptedException ex) { Thread.currentThread().interrupt(); }
                return new AgentModelResponse("r3", "", List.of(), null);
            }));
            assertTrue(secondStarted.await(3, TimeUnit.SECONDS));
            firstRelease.countDown();
            assertEquals("CLARIFY", first.get().kind());
            assertEquals("new", jdbc.queryForObject("SELECT active_message_id FROM inv_session WHERE session_id = ?",
                    String.class, sid));
            assertEquals(0L, jdbc.queryForObject("SELECT COUNT(*) FROM inv_message", Long.class));
            secondRelease.countDown();
            assertEquals("CLARIFY", second.get().kind());
            assertNull(jdbc.queryForObject("SELECT active_message_id FROM inv_session WHERE session_id = ?",
                    String.class, sid));
        }
    }

    @Test
    void expiredLeaseTakeoverFencesOldPreviewWrite() throws Exception {
        String sid = sessions.createSession("42");
        var query = sessions.query("42", sid, "setup", null, null, null);
        var other = new InventoryChatService(sessions, operations, scopes, new AgentEngine(), true, true);
        var firstStarted = new CountDownLatch(1);
        var firstRelease = new CountDownLatch(1);
        var secondStarted = new CountDownLatch(1);
        var secondRelease = new CountDownLatch(1);
        var turns = new AtomicInteger();
        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> chats.chat("42", new InventoryChatService.Input(
                    sid, "old-preview", "为这些建补货待办", true, query.resultVersion()), request -> {
                if (turns.incrementAndGet() == 1) {
                    firstStarted.countDown();
                    try { assertTrue(firstRelease.await(3, TimeUnit.SECONDS)); }
                    catch (InterruptedException ex) { Thread.currentThread().interrupt(); }
                    return new AgentModelResponse("r1", "", List.of(new AgentToolCall("c1",
                            "prepare_restock_todo", Map.of("ref", query.referenceToken()))), null);
                }
                return new AgentModelResponse("r2", "", List.of(), null);
            }));
            assertTrue(firstStarted.await(3, TimeUnit.SECONDS));
            jdbc.update("UPDATE inv_session SET message_lease_until = TIMESTAMP '2000-01-01 00:00:00' WHERE session_id = ?", sid);
            var second = executor.submit(() -> other.chat("42", new InventoryChatService.Input(
                    sid, "new-preview", "再查一次", false, null), request -> {
                secondStarted.countDown();
                try { assertTrue(secondRelease.await(3, TimeUnit.SECONDS)); }
                catch (InterruptedException ex) { Thread.currentThread().interrupt(); }
                return new AgentModelResponse("r3", "", List.of(), null);
            }));
            assertTrue(secondStarted.await(3, TimeUnit.SECONDS));
            firstRelease.countDown();
            assertEquals("CLARIFY", first.get().kind());
            assertEquals(0L, jdbc.queryForObject("SELECT COUNT(*) FROM inv_operation", Long.class));
            secondRelease.countDown();
            assertEquals("CLARIFY", second.get().kind());
        }
    }

    @Test
    void tenIndependentSessionsUseOnlyRegisteredToolsAndNeverAutoConfirm() {
        for (int i = 0; i < 10; i++) {
            String sid = sessions.createSession("42");
            var first = chats.chat("42", new InventoryChatService.Input(sid, "cycle-" + i + "-1",
                    "查低库存", false, null), script("query_stock", Map.of()));
            var second = chats.chat("42", new InventoryChatService.Input(sid, "cycle-" + i + "-2",
                    "其中可用不超过三件", true, first.query().resultVersion()),
                    script("query_stock", Map.of("maxAvailable", 3)));
            var preview = chats.chat("42", new InventoryChatService.Input(sid, "cycle-" + i + "-3",
                    "为这些准备本人补货待办", true, second.query().resultVersion()),
                    script("prepare_restock_todo", Map.of("ref", second.query().referenceToken())));
            assertEquals(3, first.query().rows().size());
            assertEquals(2, second.query().rows().size());
            assertEquals("PREPARED", preview.preview().status());
            assertEquals(6, first.modelTurns() + second.modelTurns() + preview.modelTurns());
            assertEquals(3, first.toolCalls() + second.toolCalls() + preview.toolCalls());
        }
        assertEquals(10L, jdbc.queryForObject("SELECT COUNT(*) FROM inv_operation", Long.class));
        assertEquals(0L, jdbc.queryForObject("SELECT COUNT(*) FROM inv_todo", Long.class));
    }

    @Test
    void foreignToolNamesCannotReachBusinessExecutor() {
        String sid = sessions.createSession("42");
        var turns = new AtomicInteger();
        AgentModelProvider rogue = request -> turns.getAndIncrement() == 0
                ? new AgentModelResponse("r1", "", List.of(new AgentToolCall("c1", "prepare_personal_todo", Map.of())), null)
                : new AgentModelResponse("r2", "已完成", List.of(), null);
        var reply = chats.chat("42", new InventoryChatService.Input(sid, "rogue-1", "创建 Mango 待办", false, null), rogue);
        assertEquals("CLARIFY", reply.kind());
        assertEquals(0L, jdbc.queryForObject("SELECT COUNT(*) FROM inv_operation", Long.class));
        assertEquals(0L, jdbc.queryForObject("SELECT COUNT(*) FROM inv_todo", Long.class));
    }

    @Test
    void viewerSeesQueryOnlyAndUnlicensedUserNeverCallsModel() {
        jdbc.update("""
                INSERT INTO inv_grant(project_id,user_id,warehouse_code,role_name,active,auth_version)
                VALUES('inventory-demo','43','A','stock_viewer',TRUE,1)
                """);
        String sid = sessions.createSession("43");
        var calls = new AtomicInteger();
        var query = chats.chat("43", new InventoryChatService.Input(sid, "viewer-1", "查低库存", false, null), request -> {
            assertEquals(List.of("query_stock"), request.tools().stream().map(AgentToolDefinition::name).toList());
            return calls.getAndIncrement() == 0
                    ? new AgentModelResponse("r1", "", List.of(new AgentToolCall("c1", "query_stock", Map.of())), null)
                    : new AgentModelResponse("r2", "", List.of(), null);
        });
        assertEquals("QUERY", query.kind());
        assertEquals(3, query.query().rows().size());
        var preview = chats.chat("43", new InventoryChatService.Input(sid, "viewer-2",
                "给这些建补货待办", true, query.query().resultVersion()), request -> {
            assertEquals(List.of("query_stock"), request.tools().stream().map(AgentToolDefinition::name).toList());
            return request.toolResults().isEmpty()
                    ? new AgentModelResponse("r3", "", List.of(new AgentToolCall("c2", "prepare_restock_todo",
                    Map.of("ref", query.query().referenceToken()))), null)
                    : new AgentModelResponse("r4", "", List.of(), null);
        });
        assertEquals("CLARIFY", preview.kind());
        assertEquals(0L, jdbc.queryForObject("SELECT COUNT(*) FROM inv_operation", Long.class));
        assertThrows(RuntimeException.class, () -> chats.chat("45", new InventoryChatService.Input(sid,
                "denied-1", "查低库存", false, null), request -> {
            throw new AssertionError("无授权用户不应调用模型");
        }));
    }

    private AgentModelProvider script(String tool, Map<String, Object> args) {
        var calls = new AtomicInteger();
        return request -> {
            if (calls.getAndIncrement() == 0) {
                assertEquals(Set.of("query_stock", "prepare_restock_todo"),
                        request.tools().stream().map(AgentToolDefinition::name).collect(java.util.stream.Collectors.toSet()));
                assertTrue(request.tools().stream().anyMatch(def -> def.name().equals(tool)));
                assertTrue(request.toolResults().isEmpty());
                return new AgentModelResponse("response-1", "", List.of(new AgentToolCall("call-1", tool, args)), null);
            }
            assertEquals(1, request.toolResults().size());
            assertTrue(request.toolResults().getFirst().success());
            assertNull(request.toolResults().getFirst().result());
            assertFalse(request.toolResults().getFirst().modelOutput().toString().contains("P101"));
            return new AgentModelResponse("response-2", "请核对页面结果", List.of(), null);
        };
    }

    private void stock(long id, int onHand, int reserved, int safety, int target) {
        jdbc.update("""
                INSERT INTO inv_stock(stock_id,project_id,warehouse_code,sku,on_hand,reserved,safety_qty,target_qty,enabled,version)
                VALUES(?,'inventory-demo','A',?,?,?,?,?,TRUE,1)
                """, id, "P" + id, onHand, reserved, safety, target);
    }
}
