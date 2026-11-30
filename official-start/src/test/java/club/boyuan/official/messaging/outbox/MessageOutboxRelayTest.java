package club.boyuan.official.messaging.outbox;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import club.boyuan.official.domain.notification.service.DeliveryLedger;
import club.boyuan.official.infra.config.RabbitMQConfig;
import club.boyuan.official.integration.rabbit.ConfirmedMessagePublisher;
import club.boyuan.official.messaging.FeishuSyncMessage;
import club.boyuan.official.messaging.InterviewBookingMessage;
import club.boyuan.official.messaging.InterviewNotificationMessage;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessagePostProcessor;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;

class MessageOutboxRelayTest {
    private final OutboxProperties properties = new OutboxProperties();
    private final DeliveryLedger ledger = mock(DeliveryLedger.class);
    private final RabbitTemplate rabbit = mock(RabbitTemplate.class);
    private final MessageOutboxRelay relay =
            new MessageOutboxRelay(properties, ledger, new ObjectMapper(), new ConfirmedMessagePublisher(rabbit));

    @Test
    void standbyDoesNotClaim() {
        properties.setEnabled(false);
        relay.relayPending();
        verifyNoInteractions(ledger, rabbit);
    }

    static Stream<Arguments> routes() {
        var mail = new InterviewNotificationMessage();
        mail.setDeliveryId(7L);
        var booking = new InterviewBookingMessage();
        booking.setRequestId("booking-1");
        return Stream.of(
                Arguments.of(new DeliveryLedger.Dispatch(7, "EMAIL_NOTIFICATION", null, mail),
                        RabbitMQConfig.INTERVIEW_NOTIFICATION_QUEUE, mail),
                Arguments.of(new DeliveryLedger.Dispatch(7, "FEISHU_SYNC", "{\"taskId\":99}", null),
                        RabbitMQConfig.FEISHU_SYNC_QUEUE, new FeishuSyncMessage(99L)),
                Arguments.of(new DeliveryLedger.Dispatch(7, "INTERVIEW_BOOKING_PERSIST", "{\"requestId\":\"booking-1\"}", null),
                        RabbitMQConfig.INTERVIEW_BOOKING_QUEUE, booking));
    }

    @ParameterizedTest
    @MethodSource("routes")
    void nackThenAckRetainsTheDeliveryIdentityAcrossLeases(DeliveryLedger.Dispatch row, String queue, Object body) {
        when(ledger.lease(anyString(), eq(properties.getMaxRetries()))).thenReturn(row, row, null);
        List<String> leaseTokens = new ArrayList<>();
        doAnswer(call -> {
            MessagePostProcessor decorate = call.getArgument(3);
            var message = decorate.postProcessMessage(new Message(new byte[0]));
            assertEquals("delivery-7", message.getMessageProperties().getMessageId());
            CorrelationData correlation = call.getArgument(4);
            leaseTokens.add(correlation.getId());
            boolean confirmed = leaseTokens.size() == 2;
            correlation.getFuture().complete(new CorrelationData.Confirm(confirmed, confirmed ? null : "NACK"));
            return null;
        }).when(rabbit).convertAndSend(eq(""), eq(queue), eq(body), any(MessagePostProcessor.class), any(CorrelationData.class));

        relay.relayPending();

        assertEquals(2, leaseTokens.size());
        assertNotEquals(leaseTokens.get(0), leaseTokens.get(1));
        var calls = inOrder(ledger);
        calls.verify(ledger).lease(leaseTokens.get(0), properties.getMaxRetries());
        calls.verify(ledger).publication(7L, leaseTokens.get(0), false, "Broker did not confirm routing", properties.getMaxRetries());
        calls.verify(ledger).lease(leaseTokens.get(1), properties.getMaxRetries());
        calls.verify(ledger).publication(7L, leaseTokens.get(1), true, null, properties.getMaxRetries());
    }
}
