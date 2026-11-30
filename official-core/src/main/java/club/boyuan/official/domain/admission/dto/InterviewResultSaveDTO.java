package club.boyuan.official.domain.admission.dto;

import lombok.Data;

@Data
public class InterviewResultSaveDTO {
    private Integer decision;
    private Integer assignedDeptId;
    private Integer decisionBy;
}
