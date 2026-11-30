package club.boyuan.official.integration.ratelimit;

public interface RateLimitCounter {
    boolean tryAcquire(String ruleName, String identity, int limit, int windowSeconds);
}
