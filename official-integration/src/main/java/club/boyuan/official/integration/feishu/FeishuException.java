package club.boyuan.official.integration.feishu;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

@Getter
public class FeishuException extends RuntimeException {
    @Getter
    @RequiredArgsConstructor
    public enum Reason {
        NOT_CONFIGURED(3501, "飞书应用未配置"),
        AUTH_FAILED(3502, "飞书鉴权失败"),
        TABLE_URL_INVALID(3503, "飞书表格 URL 无效"),
        IMPORT_FAILED(3506, "飞书导入失败"),
        SYNC_TASK_NOT_FOUND(3507, "飞书同步任务不存在");

        private final int code;
        private final String message;
    }

    private final Reason reason;

    public FeishuException(Reason reason) {
        this(reason, reason.getMessage());
    }

    public FeishuException(Reason reason, String message) {
        super(message);
        this.reason = reason;
    }
}
