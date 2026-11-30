package club.boyuan.official.domain.feedback;

import club.boyuan.official.domain.feedback.dto.FeedbackAdminView;
import club.boyuan.official.domain.feedback.service.IFeedbackService;
import club.boyuan.official.persistence.entity.User;
import club.boyuan.official.persistence.mapper.UserMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

@SpringBootTest
@Transactional
class FeedbackAdminProjectionIntegrationTest {
    @Autowired private IFeedbackService feedback;
    @Autowired private UserMapper users;

    @Test
    void adminListKeepsLoginNameAndDisplayNameSeparate() {
        User user = new User();
        user.setUsername("feedback_projection");
        user.setName("反馈测试");
        user.setPassword("unused");
        user.setEmail("feedback-projection@example.invalid");
        user.setStatus(1);
        users.insert(user);

        var saved = feedback.create(user.getUserId(), "other", "projection test", List.of("feedback/test.png"));
        FeedbackAdminView view = feedback.pageAll("other", 0, 0, 10).getContent().stream()
                .filter(row -> saved.getFeedbackId().equals(row.getFeedbackId()))
                .findFirst().orElseThrow();
        assertEquals(user.getUsername(), view.getUsername());
        assertEquals(user.getName(), view.getUserName());
        assertEquals(1, view.getImageCount());
    }
}
