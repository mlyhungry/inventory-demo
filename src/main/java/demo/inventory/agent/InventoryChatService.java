package demo.inventory.agent;

import com.mm.fruits.agent.core.*;
import demo.inventory.memory.InventoryResultSessionService;
import demo.inventory.operation.RestockOperationService;
import demo.inventory.security.WarehouseScopeService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.regex.Pattern;

/** 每轮只给模型临时工具；对象、身份和最终结果由宿主绑定。 */
@Service
public class InventoryChatService {
    private static final Pattern KEY = Pattern.compile("[A-Za-z0-9_-]{1,80}");
    private final InventoryResultSessionService sessions;
    private final RestockOperationService operations;
    private final WarehouseScopeService scopes;
    private final AgentEngine engine;
    private final boolean enabled;
    private final boolean restockEnabled;
    private final ConcurrentHashMap<String, AgentCancellationToken> active = new ConcurrentHashMap<>();

    public InventoryChatService(InventoryResultSessionService sessions, RestockOperationService operations,
                                WarehouseScopeService scopes, AgentEngine engine,
                                @Value("${inventory.agent.enabled:false}") boolean enabled,
                                @Value("${inventory.agent.restock-enabled:false}") boolean restockEnabled) {
        this.sessions = sessions;
        this.operations = operations;
        this.scopes = scopes;
        this.engine = engine;
        this.enabled = enabled;
        this.restockEnabled = restockEnabled;
    }

    public Reply chat(String owner, Input input, AgentModelProvider model) {
        if (!enabled) throw new AgentQueryException("库存助手已暂停");
        if (input == null || input.sessionId() == null || input.clientMessageId() == null
                || !KEY.matcher(input.clientMessageId()).matches() || input.message() == null
                || input.message().isBlank() || input.message().length() > 4000
                || input.continueSession() != (input.baseResultVersion() != null))
            throw new AgentQueryException("消息参数无效");
        var scope = scopes.current(owner, input.clientMessageId(), input.sessionId());
        // 本人会话先验；续问须在模型调用前绑定当前完整结果。
        sessions.history(owner, input.sessionId());
        String requestDigest = hash(input.sessionId() + "\u001f" + input.clientMessageId() + "\u001f"
                + input.message() + "\u001f" + input.continueSession() + "\u001f" + input.baseResultVersion());
        var priorQuery = sessions.replayMessage(owner, input.sessionId(), input.clientMessageId(), requestDigest);
        if (priorQuery != null) return new Reply("QUERY", "已恢复原查询结果。", priorQuery, null, 0, 0);
        var priorPreview = operations.findByRequest(owner, input.sessionId(), input.clientMessageId(), requestDigest);
        if (priorPreview != null) return new Reply("PREVIEW", "已恢复原操作状态。", null, priorPreview, 0, 0);
        InventoryResultSessionService.Selected selected = input.continueSession()
                ? sessions.currentSelection(owner, input.sessionId(), input.baseResultVersion()) : null;
        String selectedRef = selected == null ? null : selected.selection().token();
        List<Long> selectedIds = selected == null ? null : selected.ids();
        long claimGeneration = sessions.claimMessage(owner, input.sessionId(), input.clientMessageId());
        try {
            return runClaimed(owner, input, model, scope.principal(), selectedRef, selectedIds,
                    requestDigest, claimGeneration);
        } finally {
            sessions.releaseMessage(owner, input.sessionId(), input.clientMessageId(), claimGeneration);
        }
    }

    private Reply runClaimed(String owner, Input input, AgentModelProvider model, AgentPrincipal principal,
                             String selectedRef, List<Long> selectedIds, String requestDigest, long claimGeneration) {
        var queryTool = new AgentTool() {
            public AgentToolDefinition definition() {
                return new AgentToolDefinition("query_stock", "查询本人授权仓库的低库存；maxAvailable 为可用件数上限",
                        Map.of("type", "object", "properties", Map.of("maxAvailable", Map.of("type", List.of("integer", "null"))),
                                "required", List.of("maxAvailable"), "additionalProperties", false),
                        Set.of("stock_planner", "stock_viewer"), true);
            }
            public AgentToolExecution execute(Map<String, Object> arguments, AgentPrincipal principal) {
                if (arguments == null || arguments.keySet().stream().anyMatch(key -> !"maxAvailable".equals(key)))
                    throw new AgentQueryException("库存查询参数无效");
                Integer max = parseMax(arguments.get("maxAvailable"));
                var reply = sessions.query(owner, input.sessionId(), input.clientMessageId(), max,
                        input.baseResultVersion(), selectedRef, requestDigest, claimGeneration);
                return new AgentToolExecution(Map.of("count", reply.totalRows(), "complete", reply.complete()), reply);
            }
        };
        var previewTool = new AgentPreviewTool() {
            public AgentToolDefinition definition() {
                return new AgentToolDefinition("prepare_restock_todo", "为当前完整结果准备一张本人补货待办；只预览，不确认",
                        Map.of("type", "object", "properties", Map.of("ref", Map.of("type", "string")),
                                "required", List.of("ref"), "additionalProperties", false),
                        Set.of("stock_planner"), false);
            }
            public AgentToolExecution execute(Map<String, Object> arguments, AgentPrincipal principal) {
                if (arguments == null || arguments.size() != 1 || !(arguments.get("ref") instanceof String ref)
                        || selectedRef == null || !selectedRef.equals(ref) || selectedIds == null)
                    throw new AgentQueryException("当前结果引用无效，请重新查询");
                var view = operations.preview(owner, input.sessionId(), input.clientMessageId(),
                        input.baseResultVersion(), ref, requestDigest, claimGeneration);
                return new AgentToolExecution(Map.of("status", view.status(), "lineCount", view.preview().size(),
                        "totalQty", view.preview().stream().mapToInt(RestockOperationService.Line::qty).sum()), view);
            }
        };
        String prompt = "你是库存助手。只根据已登记工具处理当前请求；工具只返摘要，不能猜测库存行。"
                + "查询可使用 query_stock；补货仅能请求 prepare_restock_todo 预览，确认必须由用户另行调用。"
                + "当前请求：" + input.message()
                + (selectedRef == null ? "\n当前没有可用的续问对象。"
                : "\n当前完整结果版本：" + input.baseResultVersion() + "；当前引用：" + selectedRef
                + "。‘其中’按当前结果继续筛选；‘这些’仅指当前结果。勿使用旧引用。");
        List<AgentTool> tools = restockEnabled ? List.of(queryTool, previewTool) : List.of(queryTool);
        String activeKey = owner + "\u001f" + input.sessionId() + "\u001f" + input.clientMessageId();
        var cancellation = new AgentCancellationToken();
        if (active.putIfAbsent(activeKey, cancellation) != null)
            throw new AgentQueryException("消息正在处理，请稍后用原消息号重试");
        AgentRunResult run;
        try {
            run = engine.run(prompt, principal, model, tools, cancellation);
        } finally {
            active.remove(activeKey, cancellation);
        }
        var successful = run.toolResults().stream().filter(AgentToolResult::success).toList();
        if (successful.size() != 1) return new Reply("CLARIFY", "未执行任何业务操作，请明确查询或预览需求。",
                null, null, run.modelTurns(), run.toolCalls());
        Object result = successful.getFirst().result();
        if (result instanceof InventoryResultSessionService.QueryReply query)
            return new Reply("QUERY", "已查询库存，请查看完整结果。", query, null, run.modelTurns(), run.toolCalls());
        if (result instanceof RestockOperationService.View preview)
            return new Reply("PREVIEW", "已准备待确认预览，请核对后手动确认。",
                    null, preview, run.modelTurns(), run.toolCalls());
        return new Reply("CLARIFY", "未执行任何业务操作，请重新说明需求。",
                null, null, run.modelTurns(), run.toolCalls());
    }

    private Integer parseMax(Object raw) {
        if (raw == null) return null;
        if (!(raw instanceof Number number) || number.longValue() < 0 || number.longValue() > Integer.MAX_VALUE
                || number.doubleValue() != number.longValue()) throw new AgentQueryException("可用件数无效");
        return number.intValue();
    }

    private String hash(String value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(value.getBytes(StandardCharsets.UTF_8))); }
        catch (NoSuchAlgorithmException ex) { throw new IllegalStateException("缺少 SHA-256", ex); }
    }

    public CancelReply cancel(String owner, String session, String clientMessageId) {
        if (session == null || clientMessageId == null || !KEY.matcher(clientMessageId).matches())
            throw new AgentQueryException("取消参数无效");
        sessions.history(owner, session);
        String key = owner + "\u001f" + session + "\u001f" + clientMessageId;
        AgentCancellationToken token = active.get(key);
        if (token != null) token.cancel();
        sessions.cancelCurrent(owner, session);
        var preview = operations.findByRequest(owner, session, clientMessageId);
        return new CancelReply(token != null, preview);
    }

    public record Input(String sessionId, String clientMessageId, String message,
                        boolean continueSession, Long baseResultVersion) { }
    public record Reply(String kind, String text, InventoryResultSessionService.QueryReply query,
                        RestockOperationService.View preview, int modelTurns, int toolCalls) { }
    public record CancelReply(boolean runningRequestCancelled, RestockOperationService.View savedPreview) { }
}
