package club.boyuan.official.integration.redis.task;

import club.boyuan.official.integration.task.AsyncTaskChannel;
import club.boyuan.official.integration.task.AsyncTaskSseEnvelope;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;
import java.nio.charset.StandardCharsets;

import club.boyuan.official.integration.task.TaskEvents;
import org.springframework.context.ApplicationEventPublisher;

@Component
@RequiredArgsConstructor
@Slf4j
public class RedisTaskEvents implements TaskEvents, MessageListener {
    private static final String REDIS_TOPIC = "official:async-task:sse";

    private final StringRedisTemplate stringRedisTemplate;
    private final ObjectMapper objectMapper;
    private final RedisMessageListenerContainer redisMessageListenerContainer;
    private final ApplicationEventPublisher localEvents;

    @PostConstruct
    void subscribeRedis() {
        redisMessageListenerContainer.addMessageListener(this, new ChannelTopic(REDIS_TOPIC));
    }

    @Override
    public void publish(AsyncTaskChannel channel, String key, Object data, boolean terminal) {
        try {
            String payloadJson = objectMapper.writeValueAsString(data);
            AsyncTaskSseEnvelope envelope = new AsyncTaskSseEnvelope(channel, key, payloadJson, terminal);
            localEvents.publishEvent(envelope);
            stringRedisTemplate.convertAndSend(REDIS_TOPIC, objectMapper.writeValueAsString(envelope));
        } catch (JsonProcessingException e) {
            log.error("SSE 序列化失败 channel={}, key={}", channel, key, e);
        }
    }

    @Override
    public void onMessage(Message message, byte[] pattern) {
        String body = new String(message.getBody(), StandardCharsets.UTF_8);
        try {
            AsyncTaskSseEnvelope envelope = objectMapper.readValue(body, AsyncTaskSseEnvelope.class);
            if (envelope.getChannel() == null || envelope.getKey() == null) {
                return;
            }
            localEvents.publishEvent(envelope);
        } catch (Exception ex) {
            log.warn("SSE Redis 消息解析失败 body={}", body, ex);
        }
    }
}
