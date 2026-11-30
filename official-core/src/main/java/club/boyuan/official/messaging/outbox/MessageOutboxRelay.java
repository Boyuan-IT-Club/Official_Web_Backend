package club.boyuan.official.messaging.outbox;

import club.boyuan.official.infra.config.RabbitMQConfig;
import club.boyuan.official.domain.notification.service.DeliveryLedger;
import club.boyuan.official.messaging.FeishuSyncMessage;
import club.boyuan.official.messaging.InterviewBookingMessage;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import club.boyuan.official.integration.rabbit.ConfirmedMessagePublisher;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import java.util.UUID;

@Component
@RequiredArgsConstructor
@Slf4j
public class MessageOutboxRelay {
    private final OutboxProperties properties;
    private final DeliveryLedger ledger;
    private final ObjectMapper json;
    private final ConfirmedMessagePublisher publisher;

    @Scheduled(fixedDelayString = "${outbox.relay-interval-ms:1000}")
    public void relayPending() {
        if (!properties.isEnabled()) return;
        for (int i = 0; i < properties.getBatchSize(); i++) {
            String token = UUID.randomUUID().toString();
            var row = ledger.lease(token, properties.getMaxRetries());
            if (row == null) return;
            try {
                String queue;
                Object body;
                switch (row.event()) {
                    case "EMAIL_NOTIFICATION" -> { queue = RabbitMQConfig.INTERVIEW_NOTIFICATION_QUEUE; body = row.mail(); }
                    case "FEISHU_SYNC" -> { queue = RabbitMQConfig.FEISHU_SYNC_QUEUE; body = json.readValue(row.payload(), FeishuSyncMessage.class); }
                    case "INTERVIEW_BOOKING_PERSIST" -> { queue = RabbitMQConfig.INTERVIEW_BOOKING_QUEUE; body = json.readValue(row.payload(), InterviewBookingMessage.class); }
                    default -> throw new IllegalArgumentException("Unknown outbox event");
                }
                boolean accepted = publisher.publish(queue, body, row.id(), token);
                ledger.publication(row.id(), token, accepted, accepted ? null : "Broker did not confirm routing", properties.getMaxRetries());
            } catch (Exception e) {
                if (e instanceof InterruptedException) Thread.currentThread().interrupt();
                ledger.publication(row.id(), token, false, e.getClass().getSimpleName(), properties.getMaxRetries());
                log.warn("消息队列待复核或重试 deliveryId={}", row.id(), e);
                return;
            }
        }
    }
}
