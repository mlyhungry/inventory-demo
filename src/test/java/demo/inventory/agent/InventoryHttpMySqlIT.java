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
import java.util.Base64;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** 完整 HTTP + JWT + Responses 模拟端点 + MySQL + Redis 链路。 */
@EnabledIfEnvironmentVariable(named = "INV_IT_JDBC_URL", matches = ".+")
class InventoryHttpMySqlIT {
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void threeTurnsAndReceiptWorkThroughIsolatedHttpApp() throws Exception {
        assumeTrue(System.getenv("INV_IT_REDIS_PORT") != null);
        String project = "http-it-" + UUID.randomUUID();
        long base = (UUID.randomUUID().getMostSignificantBits() & 0x3fffffffffffffffL) / 10 * 10;
        byte[] secret = ("test-secret-" + UUID.randomUUID() + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8);
        String secret64 = Base64.getEncoder().encodeToString(secret);
        var jdbc = new JdbcTemplate(new DriverManagerDataSource(System.getenv("INV_IT_JDBC_URL"),
                System.getenv("INV_IT_DB_USER"), System.getenv("INV_IT_DB_PASSWORD")));
        var modelCalls = new AtomicInteger();
        var outbound = new CopyOnWriteArrayList<String>();
        var currentReference = new AtomicReference<String>();
        HttpServer model = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        model.createContext("/v1/responses", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            outbound.add(body);
            int call = modelCalls.incrementAndGet();
            boolean followup = body.contains("function_call_output");
            String name = call <= 2 ? "query_stock" : call <= 4 ? "query_stock" : "prepare_restock_todo";
            String args = call <= 2 ? "{\"maxAvailable\":null}" : call <= 4 ? "{\"maxAvailable\":3}"
                    : "{\"ref\":\"" + currentReference.get() + "\"}";
            String response = followup
                    ? "{\"id\":\"resp_" + call + "\",\"object\":\"response\",\"created_at\":1,\"status\":\"completed\",\"model\":\"test-model\",\"output\":[{\"type\":\"message\",\"id\":\"m_" + call + "\",\"status\":\"completed\",\"role\":\"assistant\",\"content\":[{\"type\":\"output_text\",\"text\":\"请核对\"}]}]}"
                    : "{\"id\":\"resp_" + call + "\",\"object\":\"response\",\"created_at\":1,\"status\":\"completed\",\"model\":\"test-model\",\"output\":[{\"type\":\"function_call\",\"id\":\"fc_" + call + "\",\"call_id\":\"call_" + call + "\",\"name\":\"" + name + "\",\"arguments\":" + mapper.writeValueAsString(args) + ",\"status\":\"completed\"}]}";
            byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (var out = exchange.getResponseBody()) { out.write(bytes); }
        });
        model.start();
        ServletWebServerApplicationContext app = null;
        try {
            app = (ServletWebServerApplicationContext) new SpringApplicationBuilder(InventoryApplication.class)
                    .run("--server.port=0", "--inventory.agent.project-id=" + project,
                            "--inventory.agent.enabled=true", "--inventory.agent.restock-enabled=true",
                            "--inventory.agent.model.mode=responses", "--inventory.agent.model.name=test-model",
                            "--inventory.agent.model.base-url=http://127.0.0.1:" + model.getAddress().getPort() + "/v1",
                            "--inventory.agent.model.api-key=test-key", "--inventory.security.secret-base64=" + secret64,
                            "--spring.datasource.url=" + System.getenv("INV_IT_JDBC_URL"),
                            "--spring.datasource.username=" + System.getenv("INV_IT_DB_USER"),
                            "--spring.datasource.password=" + System.getenv("INV_IT_DB_PASSWORD"),
                            "--spring.data.redis.url=redis://:" + System.getenv("INV_IT_REDIS_PASSWORD")
                                    + "@127.0.0.1:" + System.getenv("INV_IT_REDIS_PORT"),
                            "--spring.flyway.enabled=true");
            jdbc.update("INSERT INTO inv_grant(project_id,user_id,warehouse_code,role_name,active,auth_version) VALUES(?,'42','A','stock_planner',TRUE,1)", project);
            stock(jdbc, project, base + 1, 5, 2, 5, 12);
            stock(jdbc, project, base + 2, 4, 4, 2, 8);
            stock(jdbc, project, base + 3, 9, 1, 10, 15);
            String root = "http://127.0.0.1:" + app.getWebServer().getPort() + "/inventory/agent";
            String token = jwt(secret, "42");
            JsonNode session = send(root + "/sessions", token, "POST", null, 200);
            String sid = session.get("sessionId").asText();
            JsonNode m1 = send(root + "/chat", token, "POST", chat(sid, "m1", "查一下我负责仓库的低库存", null), 200);
            assertEquals("QUERY", m1.get("kind").asText());
            assertEquals(3, m1.at("/query/rows").size());
            long v1 = m1.at("/query/resultVersion").asLong();
            stock(jdbc, project, base + 7, 2, 1, 5, 10);
            JsonNode m2 = send(root + "/chat", token, "POST", chat(sid, "m2", "其中只看可用不超过 3 件的", v1), 200);
            assertEquals(2, m2.at("/query/rows").size());
            assertEquals(base + 1, m2.at("/query/rows/0/stockId").asLong());
            assertEquals(base + 2, m2.at("/query/rows/1/stockId").asLong());
            currentReference.set(m2.at("/query/referenceToken").asText());
            JsonNode m3 = send(root + "/chat", token, "POST", chat(sid, "m3", "给这些建一张我的补货待办",
                    m2.at("/query/resultVersion").asLong()), 200);
            assertEquals("PREVIEW", m3.get("kind").asText());
            String op = m3.at("/preview/operationId").asText();
            assertEquals(0L, count(jdbc, project));
            JsonNode confirmed = send(root + "/actions/operations/" + op + "/confirm", token, "POST", null, 200);
            assertEquals(17, confirmed.at("/receipt/totalQty").asInt());
            assertEquals(confirmed.get("receipt"), send(root + "/actions/operations/" + op, token, "GET", null, 200).get("receipt"));
            assertEquals(1L, count(jdbc, project));
            assertEquals(6, modelCalls.get());
            assertTrue(outbound.stream().allMatch(body -> body.contains("\"store\":false")
                    && !body.contains("P" + (base + 1)) && !body.contains(token)
                    && !body.contains(System.getenv("INV_IT_DB_PASSWORD"))));
            send(root + "/actions/operations/" + op, jwt(secret, "43"), "GET", null, 409);
        } finally {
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

    private JsonNode send(String url, String token, String method, Object body, int status) throws Exception {
        var builder = HttpRequest.newBuilder(URI.create(url)).header("Authorization", "Bearer " + token);
        if (body != null) builder.header("Content-Type", "application/json");
        HttpRequest request = builder.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body))).build();
        var response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(status, response.statusCode(), response.body());
        return response.body().isBlank() ? mapper.createObjectNode() : mapper.readTree(response.body());
    }

    private Object chat(String sid, String key, String message, Long version) {
        return new InventoryChatService.Input(sid, key, message, version != null, version);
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

    private long count(JdbcTemplate jdbc, String project) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM inv_todo WHERE project_id = ?", Long.class, project);
    }

    private void stock(JdbcTemplate jdbc, String project, long id, int onHand, int reserved, int safety, int target) {
        jdbc.update("""
                INSERT INTO inv_stock(stock_id,project_id,warehouse_code,sku,on_hand,reserved,safety_qty,target_qty,enabled,version)
                VALUES(?,?,'A',?,?,?,?,?,TRUE,1)
                """, id, project, "P" + id, onHand, reserved, safety, target);
    }
}
