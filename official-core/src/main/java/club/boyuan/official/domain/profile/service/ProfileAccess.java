package club.boyuan.official.domain.profile.service;

import club.boyuan.official.common.utils.SecurityUtil;
import club.boyuan.official.domain.profile.dto.CandidateProfileDetail;
import club.boyuan.official.persistence.mapper.EvaluationScopeMapper;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class ProfileAccess {
    private final IProfileService profileService;
    private final EvaluationScopeMapper scope;

    public void requireGlobal() {
        if (!canReadSensitiveFields()) throw new AccessDeniedException("没有查看候选档案权限");
    }

    private boolean canReadSensitiveFields() {
        Integer viewer = scope.viewerId(SecurityUtil.getCurrentUsername());
        return viewer != null && scope.materialGrants(viewer).stream()
                .anyMatch(p -> "resume:view".equals(p) || "evaluation:view".equals(p));
    }

    public CandidateProfileDetail boardDetail(Integer userId, Integer cycleId, Integer resumeId) {
        if (canReadSensitiveFields()) {
            requireGlobal();
            return profileService.getProfile(userId);
        }
        var viewer = scope.viewerId(SecurityUtil.getCurrentUsername());
        if (viewer == null || !scope.candidate(viewer, resumeId, cycleId, null, userId, false)) {
            throw new AccessDeniedException("无权查看该简历的候选档案");
        }
        var full = profileService.getProfile(userId);
        var result = new CandidateProfileDetail();
        result.setUserId(userId);
        result.setName(full.getName());
        result.setUsername(full.getUsername());
        result.setResumes(List.of());
        result.setInterviews(List.of());
        result.setAwards(List.of());
        result.setSubmissions(full.getSubmissions() == null ? List.of() : full.getSubmissions().stream()
                .filter(s -> cycleId.equals(s.getCycleId())).toList());
        return result;
    }
}
