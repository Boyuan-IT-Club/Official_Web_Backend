package club.boyuan.official.integration.rabbit;

import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import lombok.RequiredArgsConstructor;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class ConfirmedMessagePublisher {
    private final RabbitTemplate rabbit;

    public boolean publish(String queue, Object body, long deliveryId, String token)
            throws InterruptedException, ExecutionException, TimeoutException {
        var correlation = new CorrelationData(token);
        rabbit.convertAndSend("", queue, body, message -> {
            message.getMessageProperties().setMessageId("delivery-" + deliveryId);
            return message;
        }, correlation);
        return correlation.getFuture().get(8, TimeUnit.SECONDS).isAck() && correlation.getReturned() == null;
    }
}
