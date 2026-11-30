package club.boyuan.official.web.sse;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import club.boyuan.official.domain.recruitment.service.InterviewFeishuImportService;
import club.boyuan.official.integration.feishu.dto.FeishuSyncTaskStatusDTO;
import club.boyuan.official.integration.task.AsyncTaskChannel;
import club.boyuan.official.integration.task.TaskEvents;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest
@AutoConfigureMockMvc
class TaskStreamHttpTest {
    @Autowired private MockMvc http;
    @Autowired private TaskEvents events;
    @MockitoBean private InterviewFeishuImportService tasks;

    @Test
    void anonymousRequestCannotSubscribeToImportProgress() throws Exception {
        http.perform(get("/api/interview/feishu/import/tasks/71/stream"))
                .andExpect(status().isUnauthorized());
        verifyNoInteractions(tasks);
    }

    @Test
    @WithMockUser(authorities = "feishu:sync")
    void streamsCurrentAndFinalStatusAndReconnectsToTheCompletedTask() throws Exception {
        long id = ThreadLocalRandom.current().nextLong(1_000_000, 1_000_000_000);
        String url = "/api/interview/feishu/import/tasks/" + id + "/stream";
        var pending = new FeishuSyncTaskStatusDTO().setTaskId(id).setStatus("PENDING");
        var done = new FeishuSyncTaskStatusDTO().setTaskId(id).setStatus("SUCCESS");
        when(tasks.getImportTaskStatus(id)).thenReturn(pending, done);
        var first = http.perform(get(url)).andExpect(request().asyncStarted()).andReturn();
        events.publish(AsyncTaskChannel.BOOKING, String.valueOf(id), Map.of("status", "UNRELATED"), true);
        events.publish(AsyncTaskChannel.FEISHU, String.valueOf(id + 1), Map.of("status", "UNRELATED"), true);
        events.publish(AsyncTaskChannel.FEISHU, String.valueOf(id), done, true);
        var stream = http.perform(asyncDispatch(first)).andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM))
                .andReturn().getResponse().getContentAsString();
        assertTrue(stream.contains("event:status"));
        assertTrue(stream.indexOf("PENDING") >= 0 && stream.indexOf("SUCCESS") > stream.indexOf("PENDING"));
        assertFalse(stream.contains("UNRELATED"));
        var reconnect = http.perform(get(url)).andExpect(request().asyncStarted()).andReturn();
        var last = http.perform(asyncDispatch(reconnect)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertTrue(last.contains("event:status") && last.contains("SUCCESS"));
        assertFalse(last.contains("PENDING"));
    }
}
