package club.boyuan.official.web.ratelimit;

import club.boyuan.official.common.exception.RateLimitExceededException;
import club.boyuan.official.integration.ratelimit.RateLimitCounter;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class IdentityRateLimiter {
    private final RateLimitProperties rateLimitProperties;
    private final RateLimitCounter counter;

    /**
     * 按业务身份（邮箱等）限流，超限直接抛 429。
     * <p>
     * 这条路径专给 Controller 用：拦截器跑在读请求体之前，拿不到邮箱，
     * 所以邮箱维度只能等参数解析完再查。规则缺失时放行——宁可不限，
     * 也不要因为漏配一行 yml 把注册入口整个关掉。
     *
     * @param ruleName application.yml 中 rate-limit.identity-rules 下的规则名
     * @param identity 业务身份，调用方需自带前缀（如 "email:xxx@stu.ecnu.edu.cn"）
     */
    public void acquireIdentityOrThrow(String ruleName, String identity) {
        if (!rateLimitProperties.isEnabled()) {
            return;
        }
        var rule = rateLimitProperties.getIdentityRules().get(ruleName);
        if (rule == null) {
            return;
        }
        if (!counter.tryAcquire(ruleName, identity, rule.getLimit(), rule.getWindowSeconds())) {
            throw new RateLimitExceededException(rule.getWindowSeconds());
        }
    }
}
