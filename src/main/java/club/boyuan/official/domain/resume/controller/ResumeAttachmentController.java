package club.boyuan.official.domain.resume.controller;

import club.boyuan.official.common.dto.ResponseMessage;
import club.boyuan.official.domain.resume.dto.ResumeAttachmentDTO;
import club.boyuan.official.common.exception.BusinessException;
import club.boyuan.official.common.exception.BusinessExceptionEnum;
import club.boyuan.official.domain.resume.service.AttachmentAccess;
import club.boyuan.official.domain.resume.service.CandidateMaterialScope;
import club.boyuan.official.domain.resume.service.IResumeAttachmentService;
import club.boyuan.official.domain.resume.service.IResumeService;
import club.boyuan.official.domain.account.service.IUserService;
import club.boyuan.official.infra.storage.CosFile;
import club.boyuan.official.common.utils.SecurityUtil;
import club.boyuan.official.persistence.entity.Resume;
import club.boyuan.official.persistence.entity.ResumeAttachment;
import club.boyuan.official.persistence.entity.User;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * 简历附件：学生上传任意格式资料，面试官在管理端预览或下载。
 *
 * 取文件走本控制器而不是 /api/files —— 那条通道是给公开图片用的
 * （头像、活动图，在 SecurityConfig 里白名单放行）。附件是申请人的个人资料，
 * 必须逐次鉴权，绝不能进那份白名单。
 */
@Slf4j
@RestController
@RequestMapping("/api/resumes")
@RequiredArgsConstructor
public class ResumeAttachmentController {

    private final IResumeAttachmentService attachmentService;
    private final IUserService userService;
    private final IResumeService resumeService;
    private final CandidateMaterialScope candidateMaterialScope;

    /** 学生上传附件到自己的简历。 */
    @PostMapping("/{resumeId}/attachments")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<ResponseMessage<ResumeAttachmentDTO>> upload(
            @PathVariable Integer resumeId,
            @RequestParam("file") MultipartFile file) {
        User me = currentUser();
        return ResponseEntity.ok(ResponseMessage.success(
                attachmentService.upload(resumeId, me.getUserId(), file)));
    }

    /**
     * 列出某份简历的附件。本人，或持有看候选人材料的权限（见 AttachmentAccess）。
     *
     * 以前这里只要求登录，理由是「学生看不到别人的简历 id」—— 但简历 id 是连续整数，
     * 随手就能猜到，文件名与大小照样泄露。
     */
    @GetMapping("/{resumeId}/attachments")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<ResponseMessage<List<ResumeAttachmentDTO>>> list(
            @PathVariable Integer resumeId) {
        Resume resume = resumeService.getResumeById(resumeId);
        // 简历不存在时 owner 为 null：只有持权限的人能拿到一个空列表，
        // 学生则一律拒绝 —— 否则「存在 / 不存在」本身就成了可以枚举的信号
        requireCanView(resume == null ? null : resume.getUserId(), resumeId);
        return ResponseEntity.ok().cacheControl(org.springframework.http.CacheControl.noStore()).body(ResponseMessage.success(attachmentService.listByResume(resumeId)));
    }

    /** 删除自己上传的附件。 */
    @DeleteMapping("/attachments/{id}")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<ResponseMessage<?>> delete(@PathVariable Integer id) {
        User me = currentUser();
        attachmentService.delete(id, me.getUserId());
        return ResponseEntity.ok(ResponseMessage.success(null));
    }

    /**
     * 取附件内容。inline=true 时尝试内联预览（管理端不下载直接看）。
     *
     * 内联与否不由调用方说了算：附件是申请人上传的、内容不可信，而本接口与
     * 站点同源。若把 text/html 或 image/svg+xml 内联返回，上传者就能在
     * 管理端的源上执行脚本、读走面试官的登录态——存储型 XSS。
     * 所以只有服务端认定安全的类型才内联，其余一律强制下载。
     */
    @GetMapping("/attachments/{id}/content")
    @PreAuthorize("isAuthenticated()")
    public void content(@PathVariable Integer id,
                        @RequestParam(name = "inline", defaultValue = "false") boolean inline,
                        @RequestHeader(value = "Range", required = false) String range,
                        HttpServletResponse response) throws IOException {
        ResumeAttachment a = attachmentService.getOrThrow(id);
        requireCanView(a.getUserId(), a.getResumeId());
        response.setHeader("Cache-Control", "private, no-store");
        boolean canInline = inline && attachmentService.previewable(a.getContentType(), a.getFileName());

        CosFile file = attachmentService.open(a);
        if (file.contentType() != null) {
            response.setContentType(file.contentType());
        }
        if (file.contentLength() >= 0) {
            response.setContentLengthLong(file.contentLength());
        }

        // nosniff 不能省：不加的话浏览器会去嗅探内容，把一个声称 text/plain
        // 的文件当 HTML 执行，绕过上面那道类型判断
        response.setHeader("X-Content-Type-Options", "nosniff");
        // 即便内联，也在沙箱里渲染：禁掉脚本、表单与同源访问
        response.setHeader("Content-Security-Policy", "sandbox; default-src 'none'; img-src 'self' data:; media-src 'self'");
        response.setHeader("Content-Disposition",
                (canInline ? "inline" : "attachment") + "; filename*=UTF-8''"
                        + URLEncoder.encode(a.getFileName(), StandardCharsets.UTF_8).replace("+", "%20"));

        try (InputStream in = file.inputStream(); OutputStream out = response.getOutputStream()) {
            long size = file.contentLength();
            if (size < 0 || range == null) {
                if (size >= 0) response.setHeader("Accept-Ranges", "bytes");
                in.transferTo(out);
                return;
            }
            response.setHeader("Accept-Ranges", "bytes");
            try {
                var parts = org.springframework.http.HttpRange.parseRanges(range);
                if (parts.size() != 1 || size == 0) throw new IllegalArgumentException();
                long start = parts.get(0).getRangeStart(size), end = parts.get(0).getRangeEnd(size);
                if (start < 0 || start > end || start >= size) throw new IllegalArgumentException();
                response.setStatus(206);
                response.setHeader("Content-Range", "bytes " + start + "-" + end + "/" + size);
                response.setContentLengthLong(end - start + 1);
                org.springframework.util.StreamUtils.copyRange(in, out, start, end);
            } catch (IllegalArgumentException invalid) {
                response.setStatus(416);
                response.setContentLengthLong(0);
                response.setHeader("Content-Range", "bytes */" + size);
            }
        }
    }

    /**
     * 取附件的限时直链，浏览器拿去直接从 COS 下载 / 预览，不再经过本服务转发。
     *
     * 服务器公网出口只有 5~8Mbps、全员共享：附件走 /content 转发时，一份大 PDF
     * 就能把管道占满，同时发出的列表请求排队超时，页面报「获取简历列表失败」。
     * 鉴权与 /content 完全一致；直链 15 分钟过期。
     *
     * url 为 null 表示 COS 未启用，前端退回 /content。
     */
    @GetMapping("/attachments/{id}/url")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<ResponseMessage<Map<String, Object>>> url(
            @PathVariable Integer id,
            @RequestParam(name = "inline", defaultValue = "false") boolean inline,
            @RequestParam(defaultValue = "false") boolean controlled) {
        ResumeAttachment a = attachmentService.getOrThrow(id);
        boolean restricted = requireCanView(a.getUserId(), a.getResumeId());
        String url = null;
        if (!restricted) url = attachmentService.presignedUrl(a, inline);
        else if (controlled) url = "/api/resumes/attachments/" + id + "/content?inline=" + inline;
        Map<String, Object> body = new java.util.HashMap<>();
        body.put("url", url);
        return ResponseEntity.ok().cacheControl(org.springframework.http.CacheControl.noStore()).body(ResponseMessage.success(body));
    }

    /**
     * 本人或持看候选人材料权限的人才能看，否则 403（规则见 AttachmentAccess）。
     *
     * 面试官一个权限码都不占，他的可见范围由场次绑定给出：自己要面的那几个人。
     * 这条 fallback 让面试评价表里的附件对面试官可见，同时不让他能枚举别人的。
     */
    private boolean requireCanView(Integer ownerUserId, Integer resumeId) {
        User me = currentUser();
        Integer myId = me == null ? null : me.getUserId();
        Collection<String> authorities = new java.util.HashSet<>(currentAuthorities());
        authorities.retainAll(candidateMaterialScope.currentGrants(myId));
        if (AttachmentAccess.canView(ownerUserId, myId, authorities)) {
            return false;
        }
        if (AttachmentAccess.isScopedViewer(authorities)
                && candidateMaterialScope.canReadResume(myId, resumeId)) {
            return true;
        }
        throw new BusinessException(BusinessExceptionEnum.PERMISSION_DENIED);
    }

    private static Collection<String> currentAuthorities() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || auth.getAuthorities() == null) {
            return List.of();
        }
        return auth.getAuthorities().stream().map(GrantedAuthority::getAuthority).toList();
    }

    private User currentUser() {
        return userService.getUserByUsername(SecurityUtil.getCurrentUsername());
    }
}
