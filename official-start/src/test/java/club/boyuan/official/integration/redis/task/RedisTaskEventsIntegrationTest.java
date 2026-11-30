package club.boyuan.official.integration.redis.task;

import club.boyuan.official.integration.task.AsyncTaskChannel;
import club.boyuan.official.integration.task.AsyncTaskSseEnvelope;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
class RedisTaskEventsIntegrationTest {
    @Autowired private StringRedisTemplate redis;
    @Autowired private ObjectMapper json;

    @Test
    void deliversTheLocalStatusBeforePublishingTheSameEnvelopeToAnotherSubscriber() throws Exception {
        String key = UUID.randomUUID().toString();
        var local = new LinkedBlockingQueue<AsyncTaskSseEnvelope>();
        var remote = new LinkedBlockingQueue<AsyncTaskSseEnvelope>();
        var container = new RedisMessageListenerContainer();
        container.setConnectionFactory(redis.getConnectionFactory());
        container.afterPropertiesSet();
        try {
            var receiver = new RedisTaskEvents(redis, json, container, event -> {
                if (event instanceof AsyncTaskSseEnvelope status && key.equals(status.getKey())) remote.add(status);
            });
            receiver.subscribeRedis();
            container.start();
            var sender = new RedisTaskEvents(redis, json, container, event -> local.add((AsyncTaskSseEnvelope) event));
            sender.publish(AsyncTaskChannel.BOOKING, key, Map.of("status", "DONE"), true);
            var first = local.remove();
            var second = remote.poll(5, TimeUnit.SECONDS);
            assertNotNull(second);
            assertEquals(AsyncTaskChannel.BOOKING, second.getChannel());
            assertEquals(key, second.getKey());
            assertEquals("DONE", json.readTree(second.getPayloadJson()).get("status").asText());
            assertEquals(first.getPayloadJson(), second.getPayloadJson());
            assertTrue(second.isTerminal());
        } finally {
            container.destroy();
        }
    }
}
