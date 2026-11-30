package club.boyuan.official.domain.notification.service;

import club.boyuan.official.domain.notification.InterviewNotificationType;

/**
 * 面试邮件通知：预约成功、定时提醒、录取/未录取。
 */
public interface InterviewNotificationService {

    /** 预约成功后异步发送邮件 */
    void enqueueBookingSuccess(Integer scheduleId, String requestId);

    /** 定时扫描并投递提醒（前一天 12:00 / 当天 8:00） */
    void dispatchReminders(InterviewNotificationType reminderType);

    /** 批量发送面试结果通知（录取/未录取） */
    boolean enqueueResultNotification(Integer resultId, String customBody, String requestId);

    /** 简历未通过初筛的通知入队（面试之前发，按简历定位收件人） */
    boolean enqueueResumeRejectedNotification(Integer resumeId, String customBody, String requestId);
}
