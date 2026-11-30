package club.boyuan.official.integration.task;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@NoArgsConstructor
@AllArgsConstructor
public class AsyncTaskSseEnvelope {

    private AsyncTaskChannel channel;
    private String key;
    private String payloadJson;
    private boolean terminal;
}
