package club.boyuan.official.web.file;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import club.boyuan.official.integration.storage.CosFile;
import club.boyuan.official.integration.storage.CosStorageService;
import java.io.ByteArrayInputStream;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest
@AutoConfigureMockMvc
class PublicFileAccessTest {
    @Autowired private MockMvc http;
    @MockitoBean private CosStorageService storage;

    @Test
    void anonymousReadsReachOnlyThePublicImagePrefixes() throws Exception {
        byte[] image = {1, 2, 3};
        when(storage.isEnabled()).thenReturn(true);
        for (String prefix : List.of("activities", "avatars", "qrcodes")) {
            String key = prefix + "/fixture.png";
            when(storage.open(key)).thenReturn(new CosFile(new ByteArrayInputStream(image), "image/png", image.length));
            http.perform(get("/api/files/" + key)).andExpect(status().isOk())
                    .andExpect(content().bytes(image)).andExpect(content().contentType("image/png"))
                    .andExpect(header().string("Cache-Control", "public, max-age=31536000, immutable"));
        }
        http.perform(get("/api/files/resume/fixture.pdf")).andExpect(status().isUnauthorized());
        verify(storage, never()).open("resume/fixture.pdf");
    }
}
