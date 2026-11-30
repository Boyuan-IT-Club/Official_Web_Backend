package club.boyuan.official.web.file;

import club.boyuan.official.integration.storage.CosFile;
import club.boyuan.official.integration.storage.CosStorageService;
import com.qcloud.cos.exception.CosServiceException;
import java.io.ByteArrayInputStream;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class FileControllerTest {
    private final CosStorageService storage = mock(CosStorageService.class);
    private final FileController controller = new FileController(storage);

    @Test
    void streamsOriginalBytesAndCacheMetadata() throws Exception {
        byte[] bytes = { 1, 2, 3 };
        when(storage.isEnabled()).thenReturn(true);
        when(storage.open("avatars/fixture.png")).thenReturn(new CosFile(new ByteArrayInputStream(bytes), "image/png", bytes.length));
        var response = new MockHttpServletResponse();
        controller.download("avatars", "fixture.png", response);
        assertArrayEquals(bytes, response.getContentAsByteArray());
        assertEquals("image/png", response.getContentType());
        assertEquals(bytes.length, response.getContentLengthLong());
        assertEquals("public, max-age=31536000, immutable", response.getHeader("Cache-Control"));
    }

    @Test
    void disabledStorageAndMissingObjectKeepReturning404() throws Exception {
        var disabled = new MockHttpServletResponse();
        controller.download("avatars", "missing.png", disabled);
        assertEquals(404, disabled.getStatus());
        var missingObject = new CosServiceException("fixture");
        missingObject.setErrorCode("NoSuchKey");
        when(storage.isEnabled()).thenReturn(true);
        when(storage.open("avatars/missing.png")).thenThrow(missingObject);
        var missing = new MockHttpServletResponse();
        controller.download("avatars", "missing.png", missing);
        assertEquals(404, missing.getStatus());
    }
}
