package demo.inventory.operation;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mm.fruits.agent.core.AgentOperationPolicy;
import com.mm.fruits.agent.core.AgentQueryException;
import demo.inventory.memory.InventoryResultSessionService;
import demo.inventory.query.StockSnapshotQueryService;
import demo.inventory.security.WarehouseScopeService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/** 操作表是预览、确认和回执的事实来源；模型只可请求预览。 */
@Service
public class RestockOperationService {
    private static final String ACTION = "PREPARE_RESTOCK_TODO";
    private static final Pattern KEY = Pattern.compile("[A-Za-z0-9_-]{1,80}");
    private final JdbcTemplate jdbc;
    private final NamedParameterJdbcTemplate named;
    private final InventoryResultSessionService sessions;
    private final WarehouseScopeService scopes;
    private final ObjectMapper mapper;
    private final TransactionTemplate writes;
    private final String project;
    private final boolean enabled;

    public RestockOperationService(JdbcTemplate jdbc, NamedParameterJdbcTemplate named,
                                   InventoryResultSessionService sessions, WarehouseScopeService scopes,
                                   ObjectMapper mapper, PlatformTransactionManager manager,
                                   @Value("${inventory.agent.project-id}") String project,
                                   @Value("${inventory.agent.restock-enabled:false}") boolean enabled) {
        this.jdbc = jdbc;
        this.named = named;
        this.sessions = sessions;
        this.scopes = scopes;
        this.mapper = mapper;
        this.writes = new TransactionTemplate(manager);
        this.project = project;
        this.enabled = enabled;
    }

    public View preview(String owner, String session, String requestKey, long resultVersion, String reference) {
        return preview(owner, session, requestKey, resultVersion, reference, null);
    }

    public View preview(String owner, String session, String requestKey, long resultVersion, String reference,
                        String originalRequestDigest) {
        return preview(owner, session, requestKey, resultVersion, reference, originalRequestDigest, null);
    }

    public View preview(String owner, String session, String requestKey, long resultVersion, String reference,
                        String originalRequestDigest, Long claimGeneration) {
        requireEnabled();
        if (owner == null || session == null || requestKey == null || !KEY.matcher(requestKey).matches()
                || resultVersion < 1 || reference == null || reference.isBlank()) throw invalid();
        String commandDigest = hash(session + "\u001f" + resultVersion + "\u001f" + reference);
        String requestDigest = originalRequestDigest == null ? commandDigest : originalRequestDigest;
        View replay = replayByKey(owner, session, requestKey, commandDigest, requestDigest);
        if (replay != null) return replay;
        var selected = sessions.currentSelection(owner, session, resultVersion);
        if (!selected.selection().token().equals(reference)) throw invalid();
        if (selected.ids().isEmpty() || selected.ids().size() > 20) throw new AgentQueryException("补货候选须为 1 至 20 行");
        try {
            return writes.execute(tx -> {
                lockSession(owner, session, resultVersion, requestKey, claimGeneration);
                var scope = scopes.currentForUpdate(owner, requestKey, session);
                if (!scope.authorizationVersion().equals(selected.scope().authorizationVersion())) throw invalid();
                List<Line> lines = loadLines(selected.ids(), true);
                checkVisible(lines, selected.snapshots(), scope, true);
                String snapshot = json(lines);
                String operation = UUID.randomUUID().toString();
                Instant now = databaseNow();
                Instant expires = now.plusSeconds(300);
                jdbc.update("""
                        INSERT INTO inv_operation(operation_id,project_id,owner_id,session_id,request_key,
                            action_name,request_digest,command_digest,authorization_version,snapshot_json,snapshot_digest,status,
                            expire_time,created_user)
                        VALUES(?,?,?,?,?,?,?,?,?,?,?,'PREPARED',?,?)
                        """, operation, project, owner, session, requestKey, ACTION, requestDigest,
                        commandDigest, scope.authorizationVersion(), snapshot, hash(snapshot), Timestamp.from(expires), owner);
                return new View(operation, "PREPARED", expires, lines, null);
            });
        } catch (DataIntegrityViolationException duplicate) {
            View winner = replayByKey(owner, session, requestKey, commandDigest, requestDigest);
            if (winner != null) return winner;
            throw duplicate;
        }
    }

    public View get(String owner, String operation) {
        return apply(owner, operation, AgentOperationPolicy.Intent.READ);
    }

    public View confirm(String owner, String operation) {
        requireEnabled();
        return apply(owner, operation, AgentOperationPolicy.Intent.CONFIRM);
    }

    public View cancel(String owner, String operation) {
        return apply(owner, operation, AgentOperationPolicy.Intent.CANCEL);
    }

    public View findByRequest(String owner, String session, String requestKey) {
        return findByRequest(owner, session, requestKey, null);
    }

    public View findByRequest(String owner, String session, String requestKey, String originalRequestDigest) {
        if (owner == null || session == null || requestKey == null || !KEY.matcher(requestKey).matches())
            throw invalid();
        var rows = jdbc.query("""
                SELECT operation_id,request_digest FROM inv_operation WHERE project_id = ? AND owner_id = ?
                    AND session_id = ? AND request_key = ?
                """, (rs, n) -> new RequestRow(rs.getString(1), rs.getString(2)), project, owner, session, requestKey);
        if (rows.isEmpty()) return null;
        if (originalRequestDigest != null && !originalRequestDigest.equals(rows.getFirst().digest()))
            throw new AgentQueryException("请求键已用于不同操作");
        return get(owner, rows.getFirst().operation());
    }

    private View apply(String owner, String operation, AgentOperationPolicy.Intent intent) {
        if (owner == null || operation == null || !isUuid(operation)) throw invalid();
        return writes.execute(tx -> {
            String session = operationSession(owner, operation);
            lockSessionAny(owner, session);
            var scope = scopes.currentForUpdate(owner, operation, session);
            Row row = lockOperation(owner, operation);
            if (!session.equals(row.session())) throw new IllegalStateException("操作会话变化");
            if ("PREPARED".equals(row.status())
                    && !row.authorizationVersion().equals(scope.authorizationVersion())) {
                updateStatus(row.operation(), "PREPARED", "INVALIDATED");
                return new View(operation, "INVALIDATED", row.expires(), List.of(), null);
            }
            List<Line> lines = parseLines(row.snapshot());
            requireReadable(lines, scope);
            if (!hash(row.snapshot()).equals(row.snapshotDigest())) throw new IllegalStateException("操作快照摘要不匹配");
            Instant now = databaseNow();
            var decision = AgentOperationPolicy.decide(row.status(), row.expires(), now, intent);
            if (decision == AgentOperationPolicy.Decision.BLOCK) throw new IllegalStateException("操作状态异常");
            if (decision == AgentOperationPolicy.Decision.EXPIRE) {
                updateStatus(row.operation(), "PREPARED", "EXPIRED");
                return new View(operation, "EXPIRED", row.expires(), List.of(), null);
            }
            if (decision == AgentOperationPolicy.Decision.REPLAY_SUCCESS) {
                if (row.receipt() == null || row.todoId() == null) throw new IllegalStateException("成功操作缺少回执");
                return new View(operation, "SUCCEEDED", row.expires(), List.of(), parseReceipt(row.receipt()));
            }
            if (decision == AgentOperationPolicy.Decision.RETURN_STATUS)
                return new View(operation, row.status(), row.expires(),
                        "PREPARED".equals(row.status()) ? lines : List.of(), null);
            if (decision == AgentOperationPolicy.Decision.CANCEL) {
                updateStatus(row.operation(), "PREPARED", "CANCELLED");
                return new View(operation, "CANCELLED", row.expires(), List.of(), null);
            }
            if (!enabled) throw new AgentQueryException("补货待办已暂停");
            if (!scope.principal().roles().contains("stock_planner") || !allPlanner(lines, scope)) {
                updateStatus(row.operation(), "PREPARED", "INVALIDATED");
                return new View(operation, "INVALIDATED", row.expires(), List.of(), null);
            }
            if (!sessionActive(owner, row.session())) {
                updateStatus(row.operation(), "PREPARED", "INVALIDATED");
                return new View(operation, "INVALIDATED", row.expires(), List.of(), null);
            }
            List<Long> ids = lines.stream().map(Line::stockId).toList();
            List<Line> fresh = loadLines(ids, true);
            if (!fresh.equals(lines)) {
                updateStatus(row.operation(), "PREPARED", "INVALIDATED");
                return new View(operation, "INVALIDATED", row.expires(), List.of(), null);
            }
            if (!databaseNow().isBefore(row.expires())) {
                updateStatus(row.operation(), "PREPARED", "EXPIRED");
                return new View(operation, "EXPIRED", row.expires(), List.of(), null);
            }
            jdbc.update("INSERT INTO inv_todo(project_id,owner_id,operation_id,status) VALUES(?,?,?,'OPEN')",
                    project, owner, operation);
            Long todoId = jdbc.queryForObject("SELECT todo_id FROM inv_todo WHERE operation_id = ?", Long.class, operation);
            for (Line line : lines) jdbc.update("""
                    INSERT INTO inv_todo_line(todo_id,stock_id,qty,warehouse_code,sku) VALUES(?,?,?,?,?)
                    """, todoId, line.stockId(), line.qty(), line.warehouse(), line.sku());
            Instant completed = databaseNow();
            Receipt receipt = new Receipt(operation, todoId, lines.size(),
                    lines.stream().mapToInt(Line::qty).sum(), completed);
            if (jdbc.update("""
                    UPDATE inv_operation SET status = 'SUCCEEDED',todo_id = ?,receipt_json = ?,
                        confirmed_time = ?,updated_time = CURRENT_TIMESTAMP(6)
                    WHERE operation_id = ? AND project_id = ? AND owner_id = ? AND status = 'PREPARED'
                    """, todoId, json(receipt), Timestamp.from(completed), operation, project, owner) != 1)
                throw new IllegalStateException("操作回执保存失败");
            return new View(operation, "SUCCEEDED", row.expires(), List.of(), receipt);
        });
    }

    private View replayByKey(String owner, String session, String key, String commandDigest, String requestDigest) {
        var rows = jdbc.query("""
                SELECT operation_id,session_id,action_name,command_digest,request_digest FROM inv_operation
                WHERE project_id = ? AND owner_id = ? AND request_key = ?
                """, (rs, n) -> new Replay(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5)),
                project, owner, key);
        if (rows.isEmpty()) return null;
        Replay prior = rows.getFirst();
        if (!session.equals(prior.session()) || !AgentOperationPolicy.matches(prior.action(), prior.commandDigest(), ACTION, commandDigest)
                || !requestDigest.equals(prior.requestDigest()))
            throw new AgentQueryException("请求键已用于不同操作");
        return get(owner, prior.operation());
    }

    private Row lockOperation(String owner, String operation) {
        var rows = jdbc.query("""
                SELECT operation_id,session_id,status,expire_time,snapshot_json,snapshot_digest,todo_id,receipt_json,
                    authorization_version
                FROM inv_operation WHERE project_id = ? AND owner_id = ? AND operation_id = ? FOR UPDATE
                """, (rs, n) -> new Row(rs.getString(1), rs.getString(2), rs.getString(3),
                rs.getTimestamp(4).toInstant(), rs.getString(5), rs.getString(6),
                rs.getObject(7, Long.class), rs.getString(8), rs.getString(9)), project, owner, operation);
        if (rows.isEmpty()) throw new AgentQueryException("操作不存在或无权访问");
        return rows.getFirst();
    }

    private String operationSession(String owner, String operation) {
        var rows = jdbc.query("""
                SELECT session_id FROM inv_operation WHERE project_id = ? AND owner_id = ? AND operation_id = ?
                """, (rs, n) -> rs.getString(1), project, owner, operation);
        if (rows.isEmpty()) throw new AgentQueryException("操作不存在或无权访问");
        return rows.getFirst();
    }

    private void lockSessionAny(String owner, String session) {
        var rows = jdbc.query("""
                SELECT active FROM inv_session WHERE project_id = ? AND owner_id = ? AND session_id = ? FOR UPDATE
                """, (rs, n) -> rs.getBoolean(1), project, owner, session);
        if (rows.isEmpty()) throw new AgentQueryException("操作会话不存在");
    }

    private void lockSession(String owner, String session, long version, String requestKey, Long claimGeneration) {
        String leaseGuard = claimGeneration == null
                ? " AND (active_message_id IS NULL OR message_lease_until <= CURRENT_TIMESTAMP(6))"
                : " AND active_message_id = ? AND message_generation = ? AND message_lease_until > CURRENT_TIMESTAMP(6)";
        Object[] args = claimGeneration == null
                ? new Object[]{project, owner, session}
                : new Object[]{project, owner, session, requestKey, claimGeneration};
        var rows = jdbc.query("""
                SELECT result_version FROM inv_session WHERE project_id = ? AND owner_id = ?
                    AND session_id = ? AND active = TRUE
                """ + leaseGuard + " FOR UPDATE", (rs, n) -> rs.getLong(1), args);
        if (rows.size() != 1 || rows.getFirst() != version) throw invalid();
    }

    private boolean sessionActive(String owner, String session) {
        Integer count = jdbc.queryForObject("""
                SELECT COUNT(*) FROM inv_session WHERE project_id = ? AND owner_id = ? AND session_id = ? AND active = TRUE
                """, Integer.class, project, owner, session);
        return count != null && count == 1;
    }

    private List<Line> loadLines(List<Long> ids, boolean lock) {
        var params = new MapSqlParameterSource("project", project).addValue("ids", ids);
        return named.query("""
                SELECT stock_id,warehouse_code,sku,on_hand,reserved,safety_qty,target_qty,enabled,version
                FROM inv_stock WHERE project_id = :project AND stock_id IN (:ids) ORDER BY stock_id
                """ + (lock ? " FOR UPDATE" : ""), params, (rs, n) -> {
            int available = rs.getInt("on_hand") - rs.getInt("reserved");
            return new Line(rs.getLong("stock_id"), rs.getString("warehouse_code"), rs.getString("sku"),
                    rs.getInt("on_hand"), rs.getInt("reserved"), rs.getInt("safety_qty"),
                    rs.getInt("target_qty"), rs.getBoolean("enabled"), rs.getLong("version"),
                    rs.getInt("target_qty") - available);
        });
    }

    private void checkVisible(List<Line> lines, List<StockSnapshotQueryService.Snapshot> snapshots,
                              WarehouseScopeService.Scope scope, boolean planner) {
        if (lines.size() != snapshots.size() || planner && !allPlanner(lines, scope)) throw invalid();
        requireReadable(lines, scope);
        for (int i = 0; i < lines.size(); i++) {
            Line line = lines.get(i);
            var prior = snapshots.get(i);
            if (line.stockId() != prior.stockId() || !line.warehouse().equals(prior.warehouse())
                    || !line.sku().equals(prior.sku()) || line.version() != prior.version()
                    || line.onHand() - line.reserved() != prior.available() || line.qty() != prior.suggested()
                    || !line.enabled() || line.onHand() - line.reserved() >= line.safety()
                    || line.qty() <= 0 || line.qty() > 10000) throw new AgentQueryException("库存已变化，请重新查询");
        }
    }

    private void requireReadable(List<Line> lines, WarehouseScopeService.Scope scope) {
        Set<String> warehouses = scope.grants().stream().map(WarehouseScopeService.Grant::warehouse)
                .collect(java.util.stream.Collectors.toSet());
        if (lines.stream().anyMatch(line -> !warehouses.contains(line.warehouse())))
            throw new AgentQueryException("操作不存在或无权访问");
    }

    private boolean allPlanner(List<Line> lines, WarehouseScopeService.Scope scope) {
        Set<String> warehouses = scope.grants().stream().filter(g -> g.role().equals("stock_planner"))
                .map(WarehouseScopeService.Grant::warehouse).collect(java.util.stream.Collectors.toSet());
        return lines.stream().allMatch(line -> warehouses.contains(line.warehouse()));
    }

    private void updateStatus(String operation, String from, String to) {
        if (jdbc.update("""
                UPDATE inv_operation SET status = ?,updated_time = CURRENT_TIMESTAMP(6)
                WHERE operation_id = ? AND project_id = ? AND status = ?
                """, to, operation, project, from) != 1) throw new IllegalStateException("操作状态更新失败");
    }

    private Instant databaseNow() {
        return jdbc.queryForObject("SELECT CURRENT_TIMESTAMP(6)", Timestamp.class).toInstant();
    }

    private List<Line> parseLines(String value) {
        try { return mapper.readValue(value, mapper.getTypeFactory().constructCollectionType(List.class, Line.class)); }
        catch (JsonProcessingException ex) { throw new IllegalStateException("操作快照损坏", ex); }
    }

    private Receipt parseReceipt(String value) {
        try { return mapper.readValue(value, Receipt.class); }
        catch (JsonProcessingException ex) { throw new IllegalStateException("操作回执损坏", ex); }
    }

    private String json(Object value) {
        try { return mapper.writeValueAsString(value); }
        catch (JsonProcessingException ex) { throw new IllegalStateException("操作序列化失败", ex); }
    }

    private String hash(String value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(value.getBytes(StandardCharsets.UTF_8))); }
        catch (NoSuchAlgorithmException ex) { throw new IllegalStateException("缺少 SHA-256", ex); }
    }

    private boolean isUuid(String value) {
        try { return UUID.fromString(value).toString().equals(value); }
        catch (RuntimeException ex) { return false; }
    }

    private void requireEnabled() {
        if (!enabled) throw new AgentQueryException("补货待办已暂停");
    }

    private AgentQueryException invalid() { return new AgentQueryException("补货候选或请求无效，请重新查询"); }

    private record Replay(String operation, String session, String action, String commandDigest, String requestDigest) { }
    private record RequestRow(String operation, String digest) { }
    private record Row(String operation, String session, String status, Instant expires, String snapshot,
                       String snapshotDigest, Long todoId, String receipt, String authorizationVersion) { }
    public record Line(long stockId, String warehouse, String sku, int onHand, int reserved, int safety,
                       int target, boolean enabled, long version, int qty) { }
    public record Receipt(String operationId, long todoId, int lineCount, int totalQty, Instant completedTime) { }
    public record View(String operationId, String status, Instant expiresAt, List<Line> preview, Receipt receipt) { }
}
