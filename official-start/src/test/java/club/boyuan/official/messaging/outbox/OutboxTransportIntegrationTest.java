package club.boyuan.official.messaging.outbox;

import static org.junit.jupiter.api.Assertions.*;

import club.boyuan.official.integration.rabbit.ConfirmedMessagePublisher;
import club.boyuan.official.messaging.FeishuSyncMessage;
import club.boyuan.official.messaging.InterviewBookingMessage;
import club.boyuan.official.messaging.InterviewNotificationMessage;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest(properties = "outbox.enabled=false")
class OutboxTransportIntegrationTest {
    @Autowired private ConfirmedMessagePublisher publisher;
    @Autowired private AmqpAdmin broker;
    @Autowired private RabbitTemplate rabbit;
    @Autowired private MessageOutboxService outbox;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private TransactionTemplate transactions;

    @Test
    void messagesMustReachAQueueAndKeepTheirWireTypeAndDeliveryId() throws Exception {
        var queue = QueueBuilder.durable("test.v8.outbox." + UUID.randomUUID()).expires(120_000).build();
        assertEquals(queue.getName(), broker.declareQueue(queue));
        String missing = queue.getName() + "-missing";
        try {
            var mail = new InterviewNotificationMessage();
            mail.setDeliveryId(77L);
            var booking = new InterviewBookingMessage();
            booking.setRequestId("booking-77");
            for (var body : List.of(mail, new FeishuSyncMessage(77L), booking)) {
                assertFalse(publisher.publish(missing, body, 77L, UUID.randomUUID().toString()));
                assertTrue(publisher.publish(queue.getName(), body, 77L, UUID.randomUUID().toString()));
                var message = rabbit.receive(queue.getName(), 3000);
                assertNotNull(message);
                assertEquals("delivery-77", message.getMessageProperties().getMessageId());
                assertEquals(body.getClass().getName(), message.getMessageProperties().getHeaders().get("__TypeId__"));
                assertEquals(body, rabbit.getMessageConverter().fromMessage(message));
            }
        } finally {
            broker.deleteQueue(queue.getName());
        }
    }

    @Test
    void enqueueUsesTheBusinessTransactionAndCoalescesRepeatedTaskKeys() {
        String key = UUID.randomUUID().toString();
        transactions.executeWithoutResult(tx -> {
            for (int i = 0; i < 2; i++) {
                outbox.enqueue(OutboxEventType.FEISHU_SYNC, "FEISHU_SYNC", key, new FeishuSyncMessage(88L));
            }
            assertEquals(1, taskCount(key));
            tx.setRollbackOnly();
        });
        assertEquals(0, taskCount(key));
    }

    private int taskCount(String key) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM message_delivery WHERE aggregate_type='FEISHU_SYNC' AND aggregate_id=?",
                Integer.class, key);
    }
}
