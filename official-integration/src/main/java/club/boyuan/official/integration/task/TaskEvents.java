package club.boyuan.official.integration.task;

public interface TaskEvents {
    void publish(AsyncTaskChannel channel, String key, Object data, boolean terminal);
}
