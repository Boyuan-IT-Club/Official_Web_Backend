package club.boyuan.official.persistence.projection;

import lombok.Data;

import java.time.LocalDateTime;

@Data
public class AssessmentCandidateProjection {
    private String githubUsername;
    private Integer userId;
    private String userName;
    private Boolean member;
    private Integer latestTotalScore;
    private Integer maxTotalScore;
    private Integer submissionCount;
    private LocalDateTime lastEvaluatedAt;
}
