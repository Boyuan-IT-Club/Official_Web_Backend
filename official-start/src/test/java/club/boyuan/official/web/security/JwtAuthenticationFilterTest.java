package club.boyuan.official.web.security;

import club.boyuan.official.common.dto.ResponseMessage;
import club.boyuan.official.common.exception.BusinessExceptionEnum;
import club.boyuan.official.common.utils.JwtTokenUtil;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.test.web.servlet.result.MockMvcResultMatchers;

import java.security.Key;
import java.util.List;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

@SpringBootTest
@AutoConfigureMockMvc
class JwtAuthenticationFilterTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JwtTokenUtil jwtTokenUtil;

    @MockitoBean
    private RedisTemplate<String, Object> redisTemplate;

    private String validToken;
    private String invalidToken = "invalid-jwt-token";
    private String secretKey;
    private Key signingKey;

    @BeforeEach
    void setUp() {
        // 准备测试数据
        String username = "testuser";
        Integer userId = 1;
        List<String> roles = List.of("USER");
        List<String> permissions = List.of("user:read");

        // 生成有效Token
        validToken = jwtTokenUtil.generateToken(username, userId, roles, permissions);

        // 模拟Redis黑名单检查
        when(redisTemplate.hasKey(anyString())).thenReturn(false);
    }

    @Test
    void testFilterWithValidToken() throws Exception {
        // 测试使用有效Token访问需要认证的接口
        mockMvc.perform(MockMvcRequestBuilders.get("/api/user-roles/1/roles")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + validToken)
                .contentType(MediaType.APPLICATION_JSON))
                .andExpect(MockMvcResultMatchers.status().isOk());
    }

    @Test
    void batchFreezeRejectsTheSignedInAccount() throws Exception {
        String token = jwtTokenUtil.generateToken("operator", 7, List.of(), List.of("user:manage"));
        mockMvc.perform(MockMvcRequestBuilders.put("/api/admin/users/batch-status")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"frozen\",\"userIds\":[19,\"7\"]}"))
                .andExpect(MockMvcResultMatchers.status().isForbidden())
                .andExpect(MockMvcResultMatchers.jsonPath("$.message").value("不能冻结自己的账号"));
    }

    @Test
    void testFilterWithInvalidToken() throws Exception {
        // 测试使用无效Token访问需要认证的接口
        mockMvc.perform(MockMvcRequestBuilders.get("/api/user-roles/1/roles")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + invalidToken)
                .contentType(MediaType.APPLICATION_JSON))
                .andExpect(MockMvcResultMatchers.status().isUnauthorized())
                .andExpect(result -> {
                    String content = result.getResponse().getContentAsString();
                    ResponseMessage<?> response = new ObjectMapper().readValue(content, ResponseMessage.class);
                    // HTTP 状态为 401，响应体沿用业务码（token 验证失败）
                    assertEquals(BusinessExceptionEnum.JWT_VERIFICATION_FAILED.getCode(), response.getCode());
                });
    }

    @Test
    void testFilterWithoutToken() throws Exception {
        // 测试没有Token访问需要认证的接口
        mockMvc.perform(MockMvcRequestBuilders.get("/api/user-roles/1/roles")
                .contentType(MediaType.APPLICATION_JSON))
                .andExpect(MockMvcResultMatchers.status().isUnauthorized());
    }

    @Test
    void testFilterWithPublicEndpoint() throws Exception {
        // 测试访问公开接口（不需要Token）
        mockMvc.perform(MockMvcRequestBuilders.get("/api/health")
                .contentType(MediaType.APPLICATION_JSON))
                .andExpect(MockMvcResultMatchers.status().isOk());
    }

    private void assertEquals(int expected, int actual) {
        if (expected != actual) {
            throw new AssertionError("Expected: " + expected + ", Actual: " + actual);
        }
    }
}
