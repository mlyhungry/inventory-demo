package demo.inventory.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import demo.inventory.InventoryApplication;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** 确认事务已提交但响应丢失时，只按原操作号查单和重试。 */
@EnabledIfEnvironmentVariable(named = "INV_IT_JDBC_URL", matches = ".+")
class ResponseDropRecoveryMySqlIT {
    private final ObjectMapper mapper = new ObjectMapper();
    private final HttpClient client = HttpClient.newHttpClient();

    @Test
    void threeLostResponsesRecoverSameReceiptsAfterRestart() throws Exception {
        assumeTrue(System.getenv("INV_IT_REDIS_PORT") != null);
        String project = "drop-it-" + UUID.randomUUID();
        long stockId = (UUID.randomUUID().getMostSignificantBits() & 0x3fffffffffffffffL) / 10 * 10 + 1;
        byte[] secret = ("test-secret-" + UUID.randomUUID() + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8);
        String secret64 = Base64.getEncoder().encodeToString(secret);
        String token = jwt(secret, "42");
        var jdbc = new JdbcTemplate(new DriverManagerDataSource(System.getenv("INV_IT_JDBC_URL"),
                System.getenv("INV_IT_DB_USER"), System.getenv("INV_IT_DB_PASSWORD")));
        var modelCalls = new AtomicInteger();
        HttpServer model = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        model.createContext("/v1/responses", exchange -> {
            int call = modelCalls.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            String output = call == 1
                    ? "{\"type\":\"function_call\",\"id\":\"fc_1\",\"call_id\":\"call_1\",\"name\":\"query_stock\",\"arguments\":\"{\\\"maxAvailable\\\":null}\",\"status\":\"completed\"}"
                    : "{\"type\":\"message\",\"id\":\"m_2\",\"role\":\"assistant\",\"status\":\"completed\",\"content\":[{\"type\":\"output_text\",\"text\":\"请查看结果\"}]}";
            byte[] bytes = ("{\"id\":\"resp_" + call + "\",\"object\":\"response\",\"created_at\":1,\"status\":\"completed\",\"model\":\"test-model\",\"output\":[" + output + "]}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (var out = exchange.getResponseBody()) { out.write(bytes); }
        });
        model.start();
        ServletWebServerApplicationContext app = null;
        HttpServer dropper = null;
        try {
            app = start(project, secret64, model.getAddress().getPort());
            jdbc.update("INSERT INTO inv_grant(project_id,user_id,warehouse_code,role_name,active,auth_version) VALUES(?,'42','A','stock_planner',TRUE,1)", project);
            jdbc.update("INSERT INTO inv_stock(project_id,stock_id,warehouse_code,sku,on_hand,reserved,safety_qty,target_qty,enabled,version) VALUES(?,?,'A',?,5,2,5,12,TRUE,1)",
                    project, stockId, "DROP-" + stockId);
            String root = root(app);
            String sid = send(root + "/sessions", token, "POST", null, 200).path("sessionId").asText();
            JsonNode query = send(root + "/chat", token, "POST",
                    new InventoryChatService.Input(sid, "drop-query", "查低库存", false, null), 200);
            assertEquals("QUERY", query.path("kind").asText());
            assertEquals(1, query.at("/query/rows").size());
            long version = query.at("/query/resultVersion").asLong();
            String reference = query.at("/query/referenceToken").asText();
            assertEquals(2, modelCalls.get());

            var operations = new ArrayList<String>();
            for (int n = 0; n < 3; n++) {
                JsonNode preview = send(root + "/actions/operations", token, "POST",
                        new demo.inventory.operation.RestockOperationController.PreviewRequest(
                                sid, "drop-preview-" + n, version, reference), 200);
                assertEquals("PREPARED", preview.path("status").asText());
                operations.add(preview.path("operationId").asText());
            }
            assertEquals(3, operations.stream().distinct().count());
            assertEquals(0L, count(jdbc, "inv_todo", project));

            var committed = new ArrayList<JsonNode>();
            var upstreamRoot = root;
            dropper = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            dropper.createContext("/", exchange -> {
                try {
                    var forwarded = HttpRequest.newBuilder(URI.create(upstreamRoot + exchange.getRequestURI()))
                            .header("Authorization", exchange.getRequestHeaders().getFirst("Authorization"))
                            .POST(HttpRequest.BodyPublishers.noBody()).build();
                    var result = client.send(forwarded, HttpResponse.BodyHandlers.ofString());
                    if (result.statusCode() == 200) {
                        synchronized (committed) { committed.add(mapper.readTree(result.body()).path("receipt")); }
                    }
                    byte[] failure = "response discarded after upstream completion".getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(502, failure.length);
                    try (var out = exchange.getResponseBody()) { out.write(failure); }
                } catch (Exception failure) {
                    exchange.sendResponseHeaders(503, -1);
                } finally { exchange.close(); }
            });
            dropper.start();
            String proxy = "http://127.0.0.1:" + dropper.getAddress().getPort();
            for (int n = 0; n < 3; n++) {
                send(proxy + "/actions/operations/" + operations.get(n) + "/confirm", token, "POST", null, 502);
                JsonNode recovered = send(root + "/actions/operations/" + operations.get(n), token, "GET", null, 200);
                assertEquals("SUCCEEDED", recovered.path("status").asText());
                assertEquals(committed.get(n), recovered.path("receipt"));
                assertEquals(operations.get(n), recovered.at("/receipt/operationId").asText());
                assertEquals(1, recovered.at("/receipt/lineCount").asInt());
                assertEquals(9, recovered.at("/receipt/totalQty").asInt());
                assertEquals(recovered.path("receipt"), send(root + "/actions/operations/" + operations.get(n)
                        + "/confirm", token, "POST", null, 200).path("receipt"));
            }
            assertEquals(3L, count(jdbc, "inv_todo", project));
            assertEquals(3L, count(jdbc, "inv_todo_line", project));
            assertEquals(0L, jdbc.queryForObject("SELECT COUNT(*) FROM inv_todo_line l LEFT JOIN inv_todo t ON t.todo_id = l.todo_id WHERE t.todo_id IS NULL", Long.class));
            app.close();
            app = start(project, secret64, model.getAddress().getPort());
            root = root(app);
            for (int n = 0; n < 3; n++) {
                JsonNode recovered = send(root + "/actions/operations/" + operations.get(n), token, "GET", null, 200);
                assertEquals(committed.get(n), recovered.path("receipt"));
                assertEquals(committed.get(n), send(root + "/actions/operations/" + operations.get(n)
                        + "/confirm", token, "POST", null, 200).path("receipt"));
            }
            assertEquals(3L, count(jdbc, "inv_todo", project));
            assertEquals(3L, count(jdbc, "inv_todo_line", project));
            assertEquals(0L, jdbc.queryForObject("SELECT COUNT(*) FROM inv_todo_line l LEFT JOIN inv_todo t ON t.todo_id = l.todo_id WHERE t.todo_id IS NULL", Long.class));
            assertEquals(2, modelCalls.get());

            // 以不可达的本机端口模拟本项目 Redis 断连；回执只读主库，旧引用不得静默退回全量。
            app.close();
            app = start(project, secret64, model.getAddress().getPort(), 1);
            root = root(app);
            for (int n = 0; n < 3; n++) {
                assertEquals(committed.get(n), send(root + "/actions/operations/" + operations.get(n),
                        token, "GET", null, 200).path("receipt"));
            }
            var unavailablePreview = client.send(HttpRequest.newBuilder(URI.create(root + "/actions/operations"))
                    .header("Authorization", "Bearer " + token)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(
                            new demo.inventory.operation.RestockOperationController.PreviewRequest(
                                    sid, "redis-unavailable", version, reference)))).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(409, unavailablePreview.statusCode(), unavailablePreview.body());
            assertEquals("INVALID_OPERATION", mapper.readTree(unavailablePreview.body()).path("code").asText());
            assertFalse(unavailablePreview.body().contains(reference));
            assertFalse(unavailablePreview.body().contains(System.getenv("INV_IT_REDIS_PASSWORD")));
            assertEquals(3L, count(jdbc, "inv_todo", project));
            assertEquals(3L, count(jdbc, "inv_operation", project));
        } finally {
            if (dropper != null) dropper.stop(0);
            if (app != null) app.close();
            model.stop(0);
            jdbc.update("DELETE FROM inv_todo_line WHERE todo_id IN (SELECT todo_id FROM inv_todo WHERE project_id = ?)", project);
            jdbc.update("DELETE FROM inv_todo WHERE project_id = ?", project);
            jdbc.update("DELETE FROM inv_operation WHERE project_id = ?", project);
            jdbc.update("DELETE FROM inv_message WHERE project_id = ?", project);
            jdbc.update("DELETE FROM inv_session WHERE project_id = ?", project);
            jdbc.update("DELETE FROM inv_stock WHERE project_id = ?", project);
            jdbc.update("DELETE FROM inv_grant WHERE project_id = ?", project);
        }
    }

    private ServletWebServerApplicationContext start(String project, String secret, int modelPort) {
        return start(project, secret, modelPort, Integer.parseInt(System.getenv("INV_IT_REDIS_PORT")));
    }

    private ServletWebServerApplicationContext start(String project, String secret, int modelPort, int redisPort) {
        return (ServletWebServerApplicationContext) new SpringApplicationBuilder(InventoryApplication.class)
                .run("--server.port=0", "--inventory.agent.project-id=" + project,
                        "--inventory.agent.enabled=true", "--inventory.agent.restock-enabled=true",
                        "--inventory.agent.model.mode=responses", "--inventory.agent.model.name=test-model",
                        "--inventory.agent.model.base-url=http://127.0.0.1:" + modelPort + "/v1",
                        "--inventory.agent.model.api-key=test-key", "--inventory.security.secret-base64=" + secret,
                        "--spring.datasource.url=" + System.getenv("INV_IT_JDBC_URL"),
                        "--spring.datasource.username=" + System.getenv("INV_IT_DB_USER"),
                        "--spring.datasource.password=" + System.getenv("INV_IT_DB_PASSWORD"),
                        "--spring.data.redis.url=redis://:" + System.getenv("INV_IT_REDIS_PASSWORD")
                                + "@127.0.0.1:" + redisPort,
                        "--spring.flyway.enabled=true");
    }

    private String root(ServletWebServerApplicationContext app) {
        return "http://127.0.0.1:" + app.getWebServer().getPort() + "/inventory/agent";
    }

    private JsonNode send(String url, String token, String method, Object body, int status) throws Exception {
        var builder = HttpRequest.newBuilder(URI.create(url)).header("Authorization", "Bearer " + token);
        if (body != null) builder.header("Content-Type", "application/json");
        var request = builder.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body))).build();
        var response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(status, response.statusCode(), response.body());
        return status == 502 || response.body().isBlank() ? mapper.createObjectNode() : mapper.readTree(response.body());
    }

    private long count(JdbcTemplate jdbc, String table, String project) {
        String sql = "inv_todo_line".equals(table)
                ? "SELECT COUNT(*) FROM inv_todo_line WHERE todo_id IN (SELECT todo_id FROM inv_todo WHERE project_id = ?)"
                : "inv_operation".equals(table) ? "SELECT COUNT(*) FROM inv_operation WHERE project_id = ?"
                : "SELECT COUNT(*) FROM inv_todo WHERE project_id = ?";
        return jdbc.queryForObject(sql, Long.class, project);
    }

    private String jwt(byte[] secret, String subject) throws Exception {
        String header = url64("{\"alg\":\"HS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));
        String payload = url64(("{\"iss\":\"inventory-demo-auth\",\"aud\":[\"inventory-demo\"],\"sub\":\""
                + subject + "\",\"exp\":" + Instant.now().plusSeconds(600).getEpochSecond() + "}").getBytes(StandardCharsets.UTF_8));
        String content = header + "." + payload;
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret, "HmacSHA256"));
        return content + "." + url64(mac.doFinal(content.getBytes(StandardCharsets.UTF_8)));
    }

    private String url64(byte[] bytes) { return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes); }
}
