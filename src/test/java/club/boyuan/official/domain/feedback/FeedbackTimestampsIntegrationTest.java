package club.boyuan.official.domain.feedback;

import club.boyuan.official.domain.feedback.service.IFeedbackService;
import club.boyuan.official.persistence.mapper.FeedbackMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertNotNull;

@SpringBootTest
@Transactional
class FeedbackTimestampsIntegrationTest {
    @Autowired private IFeedbackService feedback;
    @Autowired private FeedbackMapper rows;

    @Test
    void submissionGetsBothTimestampsBeforeItIsReturned() {
        var created = feedback.create(1, "other", "timestamp regression", List.of());
        assertNotNull(created.getCreatedAt());
        assertNotNull(created.getUpdatedAt());
        var stored = rows.selectById(created.getFeedbackId());
        assertNotNull(stored.getCreatedAt());
        assertNotNull(stored.getUpdatedAt());
    }
}
