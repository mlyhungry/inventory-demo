package demo.inventory.agent;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mm.fruits.agent.core.*;
import com.mm.fruits.agent.responses.ResponsesProtocolAdapter;
import demo.inventory.query.StockSchema;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;

@Configuration
public class InventoryAgentConfig {
    @Bean
    AgentSchemaRegistry stockSchemaRegistry() {
        var registry = new AgentSchemaRegistry();
        registry.register(StockSchema.definition());
        return registry;
    }

    @Bean
    AgentReferenceSemantics stockReferenceSemantics() {
        return new AgentReferenceSemantics().register("stock", "stockId", "stock-row");
    }

    @Bean
    public AgentScopedReferenceStore stockReferenceStore(StringRedisTemplate redis, ObjectMapper mapper) {
        return new AgentScopedReferenceStore("inventory:agent:result-ref", new AgentScopedReferenceStore.Port() {
            public boolean putIfAbsent(String key, AgentScopedReferenceStore.Payload value, Duration ttl) {
                try {
                    return Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(key, mapper.writeValueAsString(value), ttl));
                } catch (JsonProcessingException | RuntimeException ex) {
                    throw new AgentQueryException("库存引用缓存不可用");
                }
            }

            public AgentScopedReferenceStore.Payload get(String key) {
                try {
                    String json = redis.opsForValue().get(key);
                    return json == null ? null : mapper.readValue(json, AgentScopedReferenceStore.Payload.class);
                } catch (JsonProcessingException | RuntimeException ex) {
                    throw new AgentQueryException("库存引用暂不可用，请重新查询");
                }
            }
        });
    }

    @Bean
    AgentQueryEngine stockQueryEngine(AgentSchemaRegistry stockSchemaRegistry, AgentQueryDataSource source,
                                      AgentScopedReferenceStore store, AgentReferenceSemantics semantics) {
        return new AgentQueryEngine(stockSchemaRegistry, source, store, semantics);
    }

    @Bean
    AgentEngine stockAgentEngine() { return new AgentEngine(); }

    @Bean
    ResponsesProtocolAdapter responsesProtocolAdapter(ObjectMapper mapper) {
        return new ResponsesProtocolAdapter(mapper);
    }
}
