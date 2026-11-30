package club.boyuan.official.web.profile;

import club.boyuan.official.common.dto.ResponseMessage;
import club.boyuan.official.domain.profile.service.IProfileService;
import club.boyuan.official.domain.profile.dto.CandidateProfileDetail;
import club.boyuan.official.domain.profile.dto.CandidateProfileListRow;
import lombok.AllArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import club.boyuan.official.domain.profile.service.ProfileAccess;
import java.util.List;

/** 候选档案（个人主页）：管理员/面试官查看候选人跨周期聚合数据。 */
@RestController
@RequestMapping("/api/admin/profiles")
@AllArgsConstructor
public class ProfileController {

    private final IProfileService profileService;
    private final ProfileAccess access;

    /** 候选档案列表：有面试安排的候选人，按最近面试时间排序。跨全部周期。 */
    @GetMapping
    @PreAuthorize("hasAuthority('resume:view') or hasAuthority('evaluation:view')")
    public ResponseEntity<ResponseMessage<List<CandidateProfileListRow>>> list() {
        access.requireGlobal();
        return ResponseEntity.ok(
                new ResponseMessage<>(200, "候选档案列表获取成功", profileService.listCandidates()));
    }

    /** 具备材料权限的查看者读取跨周期完整档案。 */
    @GetMapping("/{userId}")
    @PreAuthorize("hasAnyAuthority('resume:view','evaluation:view')")
    public ResponseEntity<ResponseMessage<CandidateProfileDetail>> detail(@PathVariable Integer userId) {
        access.requireGlobal();
        return ResponseEntity.ok().cacheControl(org.springframework.http.CacheControl.noStore()).body(ResponseMessage.success(profileService.getProfile(userId)));
    }

    @GetMapping("/{userId}/cycles/{cycleId}/resumes/{resumeId}")
    @PreAuthorize("hasAnyAuthority('resume:view','evaluation:view','interview:evaluate')")
    public ResponseEntity<ResponseMessage<CandidateProfileDetail>> boardDetail(@PathVariable Integer userId,
            @PathVariable Integer cycleId, @PathVariable Integer resumeId) {
        return ResponseEntity.ok().cacheControl(org.springframework.http.CacheControl.noStore())
                .body(ResponseMessage.success(access.boardDetail(userId, cycleId, resumeId)));
    }
}
