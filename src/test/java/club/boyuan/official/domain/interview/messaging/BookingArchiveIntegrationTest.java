package club.boyuan.official.domain.interview.messaging;

import static org.junit.jupiter.api.Assertions.*;

import club.boyuan.official.messaging.InterviewBookingMessage;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Message;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

@SpringBootTest
@Transactional
class BookingArchiveIntegrationTest {
    @Autowired private InterviewBookingConsumer consumer;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;

    @Test
    void redeliveryRetainsTheOriginalWireEvidenceAndOneArchiveRow() throws Exception {
        String brokerId = UUID.randomUUID().toString();
        String archiveKey = "unidentified:" + UUID.nameUUIDFromBytes(brokerId.getBytes(StandardCharsets.UTF_8));
        var body = new InterviewBookingMessage();
        body.setUserId(41);
        var incoming = new Message(json.writeValueAsBytes(body));
        incoming.getMessageProperties().setMessageId(brokerId);
        consumer.handlePersist(body, incoming);
        body.setUserId(42);
        var repeated = new Message(json.writeValueAsBytes(body));
        repeated.getMessageProperties().setMessageId(brokerId);
        consumer.handlePersist(body, repeated);

        var evidence = jdbc.queryForList(
                "SELECT review_evidence FROM message_delivery WHERE aggregate_type='INTERVIEW_BOOKING' AND aggregate_id=?",
                String.class, archiveKey);
        assertEquals(1, evidence.size());
        JsonNode record = json.readTree(evidence.get(0));
        assertEquals("ARCHIVED_FOR_REVIEW", record.path("disposition").asText());
        JsonNode first = record.path("retiredBooking");
        assertEquals(41, first.path("booking").path("userId").asInt());
        assertEquals(brokerId, first.path("messageId").asText());
        assertArrayEquals(incoming.getBody(), Base64.getDecoder().decode(first.path("wireBody").asText()));
    }
}
