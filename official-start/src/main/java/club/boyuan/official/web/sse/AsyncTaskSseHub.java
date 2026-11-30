package club.boyuan.official.web.sse;

import club.boyuan.official.integration.task.AsyncTaskChannel;
import club.boyuan.official.integration.task.AsyncTaskSseEnvelope;
import java.io.IOException;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArraySet;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@Component
public class AsyncTaskSseHub {
    private static final long SSE_TIMEOUT_MS = Duration.ofMinutes(30).toMillis();
    private final Map<String, CopyOnWriteArraySet<SseEmitter>> emitters = new ConcurrentHashMap<>();

    public SseEmitter register(AsyncTaskChannel channel, String key) {
        String mapKey = mapKey(channel, key);
        SseEmitter emitter = new SseEmitter(SSE_TIMEOUT_MS);
        emitters.computeIfAbsent(mapKey, k -> new CopyOnWriteArraySet<>()).add(emitter);
        emitter.onCompletion(() -> removeEmitter(mapKey, emitter));
        emitter.onTimeout(() -> removeEmitter(mapKey, emitter));
        emitter.onError(ex -> removeEmitter(mapKey, emitter));
        return emitter;
    }

    @EventListener
    public void onTaskEvent(AsyncTaskSseEnvelope envelope) {
        dispatchLocal(envelope.getChannel(), envelope.getKey(), envelope.getPayloadJson(), envelope.isTerminal());
    }

    private void dispatchLocal(AsyncTaskChannel channel, String key, String payloadJson, boolean terminal) {
        CopyOnWriteArraySet<SseEmitter> set = emitters.get(mapKey(channel, key));
        if (set == null || set.isEmpty()) {
            return;
        }
        for (SseEmitter emitter : set) {
            try {
                emitter.send(SseEmitter.event().name("status").data(payloadJson));
                if (terminal) {
                    emitter.complete();
                    removeEmitter(mapKey(channel, key), emitter);
                }
            } catch (IOException ex) {
                removeEmitter(mapKey(channel, key), emitter);
            }
        }
    }

    private void removeEmitter(String mapKey, SseEmitter emitter) {
        CopyOnWriteArraySet<SseEmitter> set = emitters.get(mapKey);
        if (set != null) {
            set.remove(emitter);
            if (set.isEmpty()) {
                emitters.remove(mapKey);
            }
        }
    }

    private static String mapKey(AsyncTaskChannel channel, String key) {
        return channel.name() + ":" + key;
    }
}
