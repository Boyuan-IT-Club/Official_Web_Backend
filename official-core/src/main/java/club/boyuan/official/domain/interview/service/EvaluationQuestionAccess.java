package club.boyuan.official.domain.interview.service;

import club.boyuan.official.common.utils.SecurityUtil;
import club.boyuan.official.persistence.mapper.EvaluationScopeMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class EvaluationQuestionAccess {
    private final EvaluationScopeMapper scope;

    public void require(long resumeId, int cycleId, Integer scheduleId, boolean write) {
        String username = SecurityUtil.getCurrentUsername();
        if (resumeId < 1 || resumeId > Integer.MAX_VALUE || cycleId < 1)
            throw new AccessDeniedException("候选人无效");
        boolean auditor = scope.boardGrants(username).contains("resume:audit");
        if (auditor && !write && scheduleId == null) return;
        boolean permitted = auditor
                ? scope.matchesSchedule((int) resumeId, cycleId, scheduleId, write)
                : scope.candidate(scope.viewerId(username), (int) resumeId, cycleId, scheduleId, null, write);
        if (!permitted) throw new AccessDeniedException("候选人超出当前账号的评价范围");
    }
}
