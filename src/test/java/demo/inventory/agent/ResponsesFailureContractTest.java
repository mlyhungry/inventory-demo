package demo.inventory.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mm.fruits.agent.core.AgentModelRequest;
import com.mm.fruits.agent.responses.ResponsesProtocolAdapter;
import com.openai.client.okhttp.OpenAIOkHttpClient;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 以本机端点验证 Responses 的鉴权失败和超时，不连接真实模型。 */
class ResponsesFailureContractTest {
    private final ResponsesProtocolAdapter adapter = new ResponsesProtocolAdapter(new ObjectMapper());
    private final AgentModelRequest request = new AgentModelRequest("查低库存", null, null, List.of(), List.of());

    @Test
    void unauthorizedResponseFailsClosedWithoutEchoingCredential() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        server.createContext("/v1/responses", exchange -> {
            calls.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            byte[] body = "{\"error\":{\"message\":\"credential rejected\"}}".getBytes();
            exchange.sendResponseHeaders(401, body.length);
            try (var output = exchange.getResponseBody()) { output.write(body); }
        });
        server.start();
        String credential = "isolated-test-secret-401";
        var client = OpenAIOkHttpClient.builder().apiKey(credential)
                .baseUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/v1")
                .maxRetries(0).timeout(Duration.ofSeconds(2)).build();
        try {
            RuntimeException failure = assertThrows(RuntimeException.class, () -> adapter.complete(request, client,
                    new ResponsesProtocolAdapter.Options("test-endpoint", "test-model", "low", "测试指令")));
            assertFalse(failure.toString().contains(credential));
        } finally {
            client.close();
            server.stop(0);
        }
    }

    @Test
    void slowEndpointFailureDoesNotRetryOrEchoCredential() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        server.createContext("/v1/responses", exchange -> {
            calls.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            try { Thread.sleep(1800); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            try {
                byte[] body = "{}".getBytes();
                exchange.sendResponseHeaders(200, body.length);
                try (var output = exchange.getResponseBody()) { output.write(body); }
            } catch (java.io.IOException disconnected) {
                exchange.close();
            }
        });
        server.start();
        String credential = "isolated-test-secret-timeout";
        var client = OpenAIOkHttpClient.builder().apiKey(credential)
                .baseUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/v1")
                .maxRetries(0).timeout(Duration.ofSeconds(1)).build();
        try {
            long started = System.nanoTime();
            RuntimeException failure = assertThrows(RuntimeException.class, () -> adapter.complete(request, client,
                    new ResponsesProtocolAdapter.Options("test-endpoint", "test-model", "low", "测试指令")));
            long elapsedMs = Duration.ofNanos(System.nanoTime() - started).toMillis();
            assertTrue(elapsedMs < 2500, "Slow endpoint failure should return within the test bound, elapsed=" + elapsedMs + "ms");
            assertFalse(failure.toString().contains(credential));
            assertEquals(1, calls.get(), "Disabled retry policy must send one request");
        } finally {
            client.close();
            server.stop(0);
        }
    }
}
