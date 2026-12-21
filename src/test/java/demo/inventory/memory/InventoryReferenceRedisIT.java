package demo.inventory.memory;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mm.fruits.agent.core.AgentPrincipal;
import com.mm.fruits.agent.core.AgentQueryException;
import demo.inventory.agent.InventoryAgentConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.data.redis.connection.RedisPassword;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "INV_IT_REDIS_PORT", matches = "[0-9]+")
class InventoryReferenceRedisIT {
    @Test
    void isolatedRedisStoresScopedReferenceWithTtl() {
        var config = new RedisStandaloneConfiguration("127.0.0.1",
                Integer.parseInt(System.getenv("INV_IT_REDIS_PORT")));
        config.setPassword(RedisPassword.of(System.getenv("INV_IT_REDIS_PASSWORD")));
        var factory = new LettuceConnectionFactory(config);
        factory.afterPropertiesSet();
        try {
            var redis = new StringRedisTemplate(factory);
            var store = new InventoryAgentConfig().stockReferenceStore(redis, new ObjectMapper());
            var owner = new AgentPrincipal("inventory-it-" + UUID.randomUUID(), "42", Set.of("stock_planner"),
                    "m1", UUID.randomUUID().toString());
            Instant now = Instant.now();
            var ref = store.saveExact(owner, "stock", "stockId", "grant-1", List.of("101", "102"), now);
            String key = "inventory:agent:result-ref:v3:" + part(owner.projectId()) + ":" + part(owner.subjectId())
                    + ":" + part(String.join(",", new TreeSet<>(owner.roles()))) + ":" + part(owner.sessionId())
                    + ":" + ref.token();
            try {
                assertEquals(List.of("101", "102"), store.resolveExact(owner, "stock", "stockId", "grant-1",
                        ref.token(), now));
                assertThrows(AgentQueryException.class,
                        () -> store.resolveExact(new AgentPrincipal("fruits", "42", owner.roles(), "m2", owner.sessionId()),
                                "stock", "stockId", "grant-1", ref.token(), now));
                assertThrows(AgentQueryException.class,
                        () -> store.resolveExact(owner, "stock", "stockId", "grant-2", ref.token(), now));
                assertThrows(AgentQueryException.class,
                        () -> store.resolveExact(owner, "stock", "stockId", "grant-1", ref.token(), now.plusSeconds(300)));
                assertTrue(redis.getExpire(key, TimeUnit.SECONDS) > 0);
            } finally {
                redis.delete(key);
            }
        } finally {
            factory.destroy();
        }
    }

    private String part(String value) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }
}
