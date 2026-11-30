package club.boyuan.official.persistence.projection;

import lombok.Data;

import java.time.LocalDateTime;

@Data
public class FeedbackAdminProjection {
    private Long feedbackId;
    private Integer userId;
    private String loginName;
    private String displayName;
    private String category;
    private String content;
    private Integer imageCount;
    private Integer handled;
    private String handledByName;
    private LocalDateTime handledAt;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
}
