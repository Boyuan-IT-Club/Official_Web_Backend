package club.boyuan.official.web.admission;

import club.boyuan.official.domain.notification.dto.SendNotificationsRequestDTO;
import club.boyuan.official.domain.notification.dto.SendNotificationsResponseDTO;

import club.boyuan.official.domain.admission.dto.BatchDecisionRequestDTO;
import club.boyuan.official.domain.admission.dto.BatchDecisionResponseDTO;
import club.boyuan.official.domain.admission.dto.InterviewResultResponseDTO;
import club.boyuan.official.domain.admission.dto.InterviewResultSaveDTO;
import club.boyuan.official.domain.admission.dto.PreAdmissionBatchRequestDTO;
import club.boyuan.official.domain.admission.dto.PreAdmissionFinalizeRequestDTO;
import club.boyuan.official.domain.admission.dto.PreAdmissionListResponseDTO;
import club.boyuan.official.domain.admission.dto.PreAdmissionMutationResponseDTO;
import club.boyuan.official.domain.admission.dto.PreAdmissionRemoveRequestDTO;

import club.boyuan.official.web.interview.SessionAssignmentController;


import java.util.Map;
import club.boyuan.official.common.dto.*;
import club.boyuan.official.domain.interview.dto.*;
import club.boyuan.official.persistence.entity.InterviewResult;
import club.boyuan.official.domain.admission.service.IInterviewResultService;
import club.boyuan.official.domain.admission.service.PreAdmissionService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/**
 * <p>
 * 面试结果表 前端控制器
 * </p>
 *
 * @author dhy
 * @since 2026-01-28
 */
@RestController
@RequestMapping("/api/interview/result")
@Slf4j
@RequiredArgsConstructor
// 本类此前没有任何类级/方法级鉴权，只落到 SecurityConfig 的 anyRequest().authenticated()，
// 也就是任何登录用户（含学生本人）都能改自己的录取结果、群发通知、拉取全体结果名单。
// 与同域的 SessionAssignmentController 对齐，统一收到 resume:audit 之下。
@PreAuthorize("hasAnyAuthority('interview:result', 'resume:audit')")
public class InterviewResultController {

    private final IInterviewResultService interviewResultService;
    private final PreAdmissionService preAdmissionService;

    /** 预录取草稿列表，同时返回各拟录取部门人数。 */
    @GetMapping("/pre-admission")
    public ResponseEntity<ResponseMessage<PreAdmissionListResponseDTO>> preAdmissionList(
            @RequestParam Integer cycleId,
            @RequestParam(required = false) String name,
            @RequestParam(required = false) String department,
            @RequestParam(defaultValue = "1") Integer page,
            @RequestParam(defaultValue = "20") Integer size) {
        return ResponseEntity.ok(ResponseMessage.success(
                preAdmissionService.list(cycleId, name, department, page, size)));
    }

    /** 批量加入预录取名单；重复加入等价于换到新的拟录取部门。 */
    @PostMapping("/pre-admission/batch")
    public ResponseEntity<ResponseMessage<PreAdmissionMutationResponseDTO>> savePreAdmission(
            @Valid @RequestBody PreAdmissionBatchRequestDTO request) {
        return ResponseEntity.ok(ResponseMessage.success(preAdmissionService.save(request)));
    }

    /** 从草稿名单移出，不改变任何学生可见状态。 */
    @PostMapping("/pre-admission/remove")
    public ResponseEntity<ResponseMessage<PreAdmissionMutationResponseDTO>> removePreAdmission(
            @Valid @RequestBody PreAdmissionRemoveRequestDTO request) {
        return ResponseEntity.ok(ResponseMessage.success(preAdmissionService.remove(request)));
    }

    /**
     * 将本周期整份预录取名单原子转成正式“通过”决定。
     * 此处不发邮件，发布后仍由既有 send-notifications 接口显式通知。
     */
    @PostMapping("/pre-admission/finalize")
    public ResponseEntity<ResponseMessage<Map<String, Integer>>> finalizePreAdmission(
            @Valid @RequestBody PreAdmissionFinalizeRequestDTO request) {
        int published = preAdmissionService.finalizeCycle(request.getCycleId());
        return ResponseEntity.ok(ResponseMessage.success(Map.of("published", published)));
    }
    @PostMapping("/send-notifications")
    public ResponseEntity<ResponseMessage<SendNotificationsResponseDTO>> sendNotifications(
            @Valid @RequestBody SendNotificationsRequestDTO requestDTO
    ) {
        try {
            log.info("发送面试结果通知,通知类型{},结果id数量{}", requestDTO.getNotificationType(), requestDTO.getResultIds().size());
            SendNotificationsResponseDTO responseDTO = interviewResultService.sendNotifications(requestDTO);
            return ResponseEntity.ok(ResponseMessage.success(responseDTO));
        } catch (Exception e) {
            log.error("发送面试结果通知失败", e);
            return ResponseEntity.badRequest()
                    .body(ResponseMessage.error(400, "发送面试结果通知失败"));
        }
    }

    /**
     * 批量录取 / 批量标记未通过：先勾选候选人，再一次性写入决定与录取部门。
     * 逐条录入在几十上百人时不现实，这是管理端「结果与通知」的主要入口。
     */
    @PostMapping("/batch-decision")
    public ResponseEntity<ResponseMessage<BatchDecisionResponseDTO>> batchDecision(
            @Valid @RequestBody BatchDecisionRequestDTO requestDTO
    ) {
        log.info("批量录取，cycleId={}，decision={}，deptId={}，共 {} 人",
                requestDTO.getCycleId(), requestDTO.getDecision(),
                requestDTO.getAssignedDeptId(), requestDTO.getResultIds().size());
        BatchDecisionResponseDTO responseDTO = interviewResultService.batchDecision(requestDTO);
        return ResponseEntity.ok(ResponseMessage.success(responseDTO));
    }

    /**
     * 从本周期的生效面试安排生成结果名单（decision=0 待定），已有结果行的安排跳过。
     * 此前结果行只有飞书拉取会创建 —— 不接飞书「结果与通知」就是空的。
     * 生成后用下方的单行更新 / 批量录取即可全站内定结果，飞书变成可选项。
     */
    @PostMapping("/seed-from-schedules")
    public ResponseEntity<ResponseMessage<Map<String, Integer>>> seedFromSchedules(
            @RequestParam Integer cycleId) {
        int created = interviewResultService.seedFromSchedules(cycleId);
        return ResponseEntity.ok(ResponseMessage.success(Map.of("created", created)));
    }

    @GetMapping("/list")
    public ResponseEntity<ResponseMessage<InterviewResultResponseDTO>> list(
            @RequestParam Integer cycleId,
            @RequestParam(required = false) String name,
            @RequestParam(required = false) String decision,
            @RequestParam(required = false) String department,
            @RequestParam(defaultValue = "1") Integer page,
            @RequestParam(defaultValue = "10") Integer size
    ) {
        try {
            log.info("获取面试结果列表");
            InterviewResultResponseDTO responseDTO = interviewResultService.list(cycleId, name, decision, department, page, size);
            ResponseMessage<InterviewResultResponseDTO> response = ResponseMessage.success(responseDTO);
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            log.error("获取面试结果列表失败", e);
            return ResponseEntity.badRequest()
                    .body(ResponseMessage.error(400, "获取面试结果列表失败"));
        }

    }

    @PutMapping("/update/{resultId}")
    public ResponseEntity<ResponseMessage<InterviewResult>> update(@PathVariable Integer resultId,
                                                                   @Valid @RequestBody InterviewResultSaveDTO interviewResult) {
        try {
            log.info("更新面试结果");
            InterviewResult result = interviewResultService.update(resultId, interviewResult);
            return ResponseEntity.ok(ResponseMessage.success(result));
        } catch (Exception e) {
            log.error("更新面试结果失败", e);
            return ResponseEntity.badRequest()
                    .body(ResponseMessage.error(400, "更新面试结果失败"));
        }
    }

    //根据resultId获取面试结果
    @GetMapping("/get/{resultId}")
    public ResponseEntity<ResponseMessage<InterviewResult>> get(@PathVariable Integer resultId) {
        try {
            log.info("获取面试结果");
            InterviewResult result = interviewResultService.getById(resultId);
            return ResponseEntity.ok(ResponseMessage.success(result));
        } catch (Exception e) {
            log.error("获取面试结果失败", e);
            return ResponseEntity.badRequest()
                    .body(ResponseMessage.error(400, "获取面试结果失败"));
        }
    }
}
