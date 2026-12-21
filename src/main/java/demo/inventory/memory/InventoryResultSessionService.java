package demo.inventory.memory;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mm.fruits.agent.core.*;
import demo.inventory.query.StockSnapshotQueryService;
import demo.inventory.security.WarehouseScopeService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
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
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/** 最近结果在数据库按会话版本发布，短期令牌仅由核心和独立 Redis 存储。 */
@Service
public class InventoryResultSessionService {
    private static final Pattern MESSAGE_KEY = Pattern.compile("[A-Za-z0-9_-]{1,80}");
    private final JdbcTemplate jdbc;
    private final WarehouseScopeService scopes;
    private final StockSnapshotQueryService stockQueries;
    private final AgentQueryEngine engine;
    private final ObjectMapper mapper;
    private final TransactionTemplate writes;
    private final String projectId;

    public InventoryResultSessionService(JdbcTemplate jdbc, WarehouseScopeService scopes,
                                         StockSnapshotQueryService stockQueries, AgentQueryEngine engine,
                                         ObjectMapper mapper, PlatformTransactionManager manager,
                                         @Value("${inventory.agent.project-id}") String projectId) {
        this.jdbc = jdbc;
        this.scopes = scopes;
        this.stockQueries = stockQueries;
        this.engine = engine;
        this.mapper = mapper;
        this.writes = new TransactionTemplate(manager);
        this.projectId = projectId;
    }

    public String createSession(String ownerId) {
        if (ownerId == null || ownerId.isBlank()) throw invalid();
        scopes.current(ownerId, "create", null);
        String sessionId = UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO inv_session(session_id,project_id,owner_id,result_version,request_generation,active)
                VALUES(?,?,?,0,0,TRUE)
                """, sessionId, projectId, ownerId);
        return sessionId;
    }

    public List<String> listSessions(String ownerId) {
        scopes.current(ownerId, "list", null);
        return jdbc.query("""
                SELECT session_id FROM inv_session WHERE project_id = ? AND owner_id = ? AND active = TRUE
                ORDER BY created_at DESC, session_id DESC
                """, (rs, n) -> rs.getString(1), projectId, ownerId);
    }

    public QueryReply query(String ownerId, String sessionId, String clientMessageId,
                            Integer maxAvailable, Long baseResultVersion, String withinRef) {
        return query(ownerId, sessionId, clientMessageId, maxAvailable, baseResultVersion, withinRef, null);
    }

    public QueryReply query(String ownerId, String sessionId, String clientMessageId,
                            Integer maxAvailable, Long baseResultVersion, String withinRef,
                            String originalRequestDigest) {
        return query(ownerId, sessionId, clientMessageId, maxAvailable, baseResultVersion, withinRef,
                originalRequestDigest, null);
    }

    public QueryReply query(String ownerId, String sessionId, String clientMessageId,
                            Integer maxAvailable, Long baseResultVersion, String withinRef,
                            String originalRequestDigest, Long claimGeneration) {
        if (sessionId == null || !uuid(sessionId) || clientMessageId == null
                || !MESSAGE_KEY.matcher(clientMessageId).matches() || maxAvailable != null && maxAvailable < 0
                || (withinRef == null) != (baseResultVersion == null)) throw invalid();
        var scope = scopes.current(ownerId, clientMessageId, sessionId);
        String digest = digest(sessionId + "\u001f" + maxAvailable + "\u001f" + baseResultVersion + "\u001f" + withinRef);
        String requestDigest = originalRequestDigest == null ? digest : originalRequestDigest;
        QueryReply prior = priorReply(ownerId, clientMessageId, requestDigest, scope.authorizationVersion(), sessionId);
        if (prior != null) return prior;
        State state = requireState(ownerId, sessionId);
        List<Long> withinIds = null;
        if (withinRef != null) {
            if (baseResultVersion == null || baseResultVersion != state.resultVersion()) throw invalid();
            AgentContinuationPolicy.Selection selection = parseSelection(state.selectionJson());
            String token = AgentContinuationPolicy.requireSelected(scope.principal(), selection,
                    baseResultVersion, "stock", "stockId", scope.authorizationVersion(), Instant.now());
            if (!token.equals(withinRef)) throw invalid();
            withinIds = engine.resolveExactReference(scope.principal(), "stock", "stockId",
                    scope.authorizationVersion(), token).stream().map(Long::parseLong).toList();
        }
        long generation = state.generation() + 1;
        String claimGuard = claimGeneration == null
                ? " AND (active_message_id IS NULL OR message_lease_until <= CURRENT_TIMESTAMP(6))"
                : " AND active_message_id = ? AND message_generation = ? AND message_lease_until > CURRENT_TIMESTAMP(6)";
        Object[] claimArgs = claimGeneration == null
                ? new Object[]{generation, projectId, ownerId, sessionId, state.resultVersion(), state.generation()}
                : new Object[]{generation, projectId, ownerId, sessionId, state.resultVersion(), state.generation(),
                    clientMessageId, claimGeneration};
        if (jdbc.update("""
                UPDATE inv_session SET request_generation = ?, selection_json = NULL, snapshot_json = NULL,
                    authorization_version = NULL, result_expires_at = NULL,
                    updated_at = CURRENT_TIMESTAMP(6)
                WHERE project_id = ? AND owner_id = ? AND session_id = ? AND active = TRUE
                    AND result_version = ? AND request_generation = ?
                """ + claimGuard, claimArgs) != 1) {
            throw new AgentQueryException("会话已有更新，请重新加载");
        }
        var bundle = stockQueries.query(scope.principal(), scope.authorizationVersion(), maxAvailable, withinIds);
        String token = bundle.query().references().get("stockId");
        boolean complete = token != null && bundle.snapshots().size() == bundle.query().result().rows().size()
                && bundle.query().result().totalRows() == bundle.query().result().rows().size();
        Instant expiresAt = complete ? Instant.now().plusSeconds(240) : null;
        long nextVersion = state.resultVersion() + 1;
        AgentContinuationPolicy.Selection selection = complete
                ? new AgentContinuationPolicy.Selection(projectId, ownerId, scope.principal().roles(), sessionId,
                nextVersion, "stock", "stockId", token, scope.authorizationVersion(), expiresAt, true)
                : null;
        var reply = new QueryReply(nextVersion, bundle.query().result().rows(), bundle.query().result().totalRows(),
                bundle.snapshots(), complete ? token : null, expiresAt, complete);
        writes.executeWithoutResult(tx -> {
            var currentScope = scopes.currentForUpdate(ownerId, clientMessageId, sessionId);
            if (!scope.authorizationVersion().equals(currentScope.authorizationVersion())) {
                throw new AgentQueryException("仓库授权已变化，请重新查询");
            }
            Object[] publishArgs = claimGeneration == null
                    ? new Object[]{nextVersion, json(selection), json(bundle.snapshots()), scope.authorizationVersion(),
                        expiresAt == null ? null : Timestamp.from(expiresAt), projectId, ownerId, sessionId,
                        state.resultVersion(), generation}
                    : new Object[]{nextVersion, json(selection), json(bundle.snapshots()), scope.authorizationVersion(),
                        expiresAt == null ? null : Timestamp.from(expiresAt), projectId, ownerId, sessionId,
                        state.resultVersion(), generation, clientMessageId, claimGeneration};
            int updated = jdbc.update("""
                    UPDATE inv_session SET result_version = ?, selection_json = ?, snapshot_json = ?,
                        authorization_version = ?, result_expires_at = ?, updated_at = CURRENT_TIMESTAMP(6)
                    WHERE project_id = ? AND owner_id = ? AND session_id = ? AND active = TRUE
                        AND result_version = ? AND request_generation = ?
                    """ + claimGuard, publishArgs);
            if (updated != 1) throw new AgentQueryException("会话结果已变化，请重新查询");
            jdbc.update("""
                    INSERT INTO inv_message(project_id,owner_id,session_id,client_message_id,direction,
                                            request_digest,original_request_digest,status,authorization_version)
                    VALUES(?,?,?,?,'USER',?,?,'COMPLETE',?)
                    """, projectId, ownerId, sessionId, clientMessageId, digest, requestDigest, scope.authorizationVersion());
            jdbc.update("""
                    INSERT INTO inv_message(project_id,owner_id,session_id,client_message_id,direction,
                                            request_digest,original_request_digest,status,display_json,authorization_version)
                    VALUES(?,?,?,?,'ASSISTANT',?,?,'COMPLETE',?,?)
                    """, projectId, ownerId, sessionId, clientMessageId, digest, requestDigest,
                    json(reply), scope.authorizationVersion());
        });
        return reply;
    }

    public Selected currentSelection(String ownerId, String sessionId, long resultVersion) {
        var scope = scopes.current(ownerId, "selection", sessionId);
        State state = requireState(ownerId, sessionId);
        if (state.resultVersion() != resultVersion) throw invalid();
        AgentContinuationPolicy.Selection selection = parseSelection(state.selectionJson());
        String token = AgentContinuationPolicy.requireSelected(scope.principal(), selection, resultVersion,
                "stock", "stockId", scope.authorizationVersion(), Instant.now());
        List<String> ids = engine.resolveExactReference(scope.principal(), "stock", "stockId",
                scope.authorizationVersion(), token);
        return new Selected(selection, ids.stream().map(Long::parseLong).toList(),
                parseSnapshots(state.snapshotJson()), scope);
    }

    /** 在模型调用前由数据库认领会话，代次使过期接管后的旧请求无法写入。 */
    public long claimMessage(String ownerId, String sessionId, String clientMessageId) {
        if (clientMessageId == null || !MESSAGE_KEY.matcher(clientMessageId).matches()) throw invalid();
        scopes.current(ownerId, clientMessageId, sessionId);
        // 模型最多 8 轮且单轮请求超时 40 秒，租约覆盖正常上限并保留故障接管期限。
        Instant until = jdbc.queryForObject("SELECT CURRENT_TIMESTAMP(6)", Timestamp.class).toInstant().plusSeconds(600);
        int updated = jdbc.update("""
                UPDATE inv_session SET active_message_id = ?,
                    message_lease_until = ?,
                    message_generation = message_generation + 1
                WHERE project_id = ? AND owner_id = ? AND session_id = ? AND active = TRUE
                    AND (active_message_id IS NULL OR message_lease_until <= CURRENT_TIMESTAMP(6))
                """, clientMessageId, Timestamp.from(until), projectId, ownerId, sessionId);
        if (updated != 1) throw new AgentQueryException("会话消息正在处理，请稍后用原消息号重试");
        return jdbc.queryForObject("""
                SELECT message_generation FROM inv_session
                WHERE project_id = ? AND owner_id = ? AND session_id = ? AND active_message_id = ?
                """, Long.class, projectId, ownerId, sessionId, clientMessageId);
    }

    public void releaseMessage(String ownerId, String sessionId, String clientMessageId, long generation) {
        jdbc.update("""
                UPDATE inv_session SET active_message_id = NULL, message_lease_until = NULL
                WHERE project_id = ? AND owner_id = ? AND session_id = ?
                    AND active_message_id = ? AND message_generation = ?
                """, projectId, ownerId, sessionId, clientMessageId, generation);
    }

    public List<QueryReply> history(String ownerId, String sessionId) {
        var scope = scopes.current(ownerId, "history", sessionId);
        requireState(ownerId, sessionId);
        List<QueryReply> candidates = jdbc.query("""
                SELECT display_json, authorization_version FROM inv_message
                WHERE project_id = ? AND owner_id = ? AND session_id = ? AND direction = 'ASSISTANT'
                ORDER BY message_id ASC
                """, (rs, n) -> scope.authorizationVersion().equals(rs.getString("authorization_version"))
                ? parseReply(rs.getString("display_json")) : null, projectId, ownerId, sessionId).stream()
                .filter(java.util.Objects::nonNull).toList();
        return candidates.stream().filter(reply -> currentlyVisible(reply, scope)).toList();
    }

    private boolean currentlyVisible(QueryReply reply, WarehouseScopeService.Scope scope) {
        if (reply.snapshots() == null) return false;
        var warehouses = scope.grants().stream().map(WarehouseScopeService.Grant::warehouse)
                .collect(java.util.stream.Collectors.toSet());
        for (var snapshot : reply.snapshots()) {
            var current = jdbc.query("""
                    SELECT warehouse_code FROM inv_stock WHERE project_id = ? AND stock_id = ?
                    """, (rs, n) -> rs.getString(1), projectId, snapshot.stockId());
            if (current.size() != 1 || !warehouses.contains(current.getFirst())) return false;
        }
        return true;
    }

    public QueryReply replayMessage(String ownerId, String sessionId, String clientMessageId,
                                    String originalRequestDigest) {
        var scope = scopes.current(ownerId, clientMessageId, sessionId);
        return priorReply(ownerId, clientMessageId, originalRequestDigest,
                scope.authorizationVersion(), sessionId);
    }

    public void cancelCurrent(String ownerId, String sessionId) {
        scopes.current(ownerId, "cancel", sessionId);
        requireState(ownerId, sessionId);
        int updated = jdbc.update("""
                UPDATE inv_session SET request_generation = request_generation + 1,
                    result_version = result_version + 1, selection_json = NULL,
                    snapshot_json = NULL, authorization_version = NULL, result_expires_at = NULL,
                    active_message_id = NULL, message_lease_until = NULL,
                    message_generation = message_generation + 1,
                    updated_at = CURRENT_TIMESTAMP(6)
                WHERE project_id = ? AND owner_id = ? AND session_id = ? AND active = TRUE
                """, projectId, ownerId, sessionId);
        if (updated != 1) throw new AgentQueryException("会话不存在或无权访问");
    }

    public void deleteSession(String ownerId, String sessionId) {
        scopes.current(ownerId, "delete", sessionId);
        requireState(ownerId, sessionId);
        writes.executeWithoutResult(tx -> {
            jdbc.update("DELETE FROM inv_message WHERE project_id = ? AND owner_id = ? AND session_id = ?",
                    projectId, ownerId, sessionId);
            int updated = jdbc.update("""
                    UPDATE inv_session SET active = FALSE, request_generation = request_generation + 1,
                        result_version = result_version + 1, selection_json = NULL, snapshot_json = NULL,
                        authorization_version = NULL, result_expires_at = NULL,
                        active_message_id = NULL, message_lease_until = NULL,
                        message_generation = message_generation + 1,
                        updated_at = CURRENT_TIMESTAMP(6)
                    WHERE project_id = ? AND owner_id = ? AND session_id = ? AND active = TRUE
                    """, projectId, ownerId, sessionId);
            if (updated != 1) throw new AgentQueryException("会话不存在或无权访问");
            jdbc.update("""
                    UPDATE inv_operation SET status = 'CANCELLED', updated_time = CURRENT_TIMESTAMP(6)
                    WHERE project_id = ? AND owner_id = ? AND session_id = ? AND status = 'PREPARED'
                    """, projectId, ownerId, sessionId);
        });
    }

    private QueryReply priorReply(String ownerId, String messageId, String digest, String authorizationVersion,
                                  String sessionId) {
        var rows = jdbc.query("""
                SELECT session_id,COALESCE(original_request_digest,request_digest),authorization_version,display_json FROM inv_message
                WHERE project_id = ? AND owner_id = ? AND client_message_id = ? AND direction = 'ASSISTANT'
                """, (rs, n) -> new Prior(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4)),
                projectId, ownerId, messageId);
        if (rows.isEmpty()) return null;
        Prior prior = rows.getFirst();
        if (!sessionId.equals(prior.sessionId()) || !digest.equals(prior.digest())
                || !authorizationVersion.equals(prior.authorizationVersion())) throw invalid();
        requireState(ownerId, sessionId);
        return parseReply(prior.json());
    }

    private State requireState(String ownerId, String sessionId) {
        if (ownerId == null || sessionId == null || !uuid(sessionId)) throw invalid();
        var rows = jdbc.query("""
                SELECT result_version,request_generation,selection_json,snapshot_json FROM inv_session
                WHERE project_id = ? AND owner_id = ? AND session_id = ? AND active = TRUE
                """, (rs, n) -> new State(rs.getLong(1), rs.getLong(2), rs.getString(3), rs.getString(4)),
                projectId, ownerId, sessionId);
        if (rows.isEmpty()) throw new AgentQueryException("会话不存在或无权访问");
        return rows.getFirst();
    }

    private String json(Object value) {
        if (value == null) return null;
        try { return mapper.writeValueAsString(value); }
        catch (JsonProcessingException ex) { throw new IllegalStateException("会话结果序列化失败", ex); }
    }

    private AgentContinuationPolicy.Selection parseSelection(String value) {
        if (value == null) throw invalid();
        try { return mapper.readValue(value, AgentContinuationPolicy.Selection.class); }
        catch (JsonProcessingException ex) { throw invalid(); }
    }

    private List<StockSnapshotQueryService.Snapshot> parseSnapshots(String value) {
        if (value == null) throw invalid();
        try { return mapper.readValue(value, mapper.getTypeFactory().constructCollectionType(
                List.class, StockSnapshotQueryService.Snapshot.class)); }
        catch (JsonProcessingException ex) { throw invalid(); }
    }

    private QueryReply parseReply(String value) {
        if (value == null) throw invalid();
        try { return mapper.readValue(value, QueryReply.class); }
        catch (JsonProcessingException ex) { throw invalid(); }
    }

    private String digest(String value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(value.getBytes(StandardCharsets.UTF_8))); }
        catch (NoSuchAlgorithmException ex) { throw new IllegalStateException("缺少 SHA-256", ex); }
    }

    private boolean uuid(String value) {
        try { return UUID.fromString(value).toString().equals(value); }
        catch (RuntimeException ex) { return false; }
    }

    private AgentQueryException invalid() { return new AgentQueryException("会话版本或续问引用无效，请重新查询"); }

    private record State(long resultVersion, long generation, String selectionJson, String snapshotJson) { }
    private record Prior(String sessionId, String digest, String authorizationVersion, String json) { }
    public record QueryReply(long resultVersion, List<Map<String, Object>> rows, long totalRows,
                             List<StockSnapshotQueryService.Snapshot> snapshots,
                             String referenceToken, Instant expiresAt, boolean complete) { }
    public record Selected(AgentContinuationPolicy.Selection selection, List<Long> ids,
                           List<StockSnapshotQueryService.Snapshot> snapshots,
                           WarehouseScopeService.Scope scope) { }
}
