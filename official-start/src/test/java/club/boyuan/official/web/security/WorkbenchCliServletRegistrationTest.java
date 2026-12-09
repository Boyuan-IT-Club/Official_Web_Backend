package club.boyuan.official.web.security;

import club.boyuan.official.domain.organization.service.WorkbenchMembershipService;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.servlet.context.AnnotationConfigServletWebServerApplicationContext;
import org.springframework.boot.web.servlet.DelegatingFilterProxyRegistrationBean;
import org.springframework.boot.web.servlet.ServletRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Profile;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.ClientAuthenticationMethod;
import org.springframework.security.oauth2.core.OAuth2AccessToken;
import org.springframework.security.oauth2.server.authorization.JdbcOAuth2AuthorizationService;
import org.springframework.security.oauth2.server.authorization.OAuth2Authorization;
import org.springframework.security.oauth2.server.authorization.OAuth2TokenType;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClient;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClientRepository;
import org.springframework.security.oauth2.server.authorization.settings.OAuth2TokenFormat;
import org.springframework.security.oauth2.server.authorization.settings.TokenSettings;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ResponseBody;
import org.springframework.stereotype.Controller;
import org.springframework.web.servlet.DispatcherServlet;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 真实 Servlet 注册与嵌套 forward 验收；不加载应用或任何外部基础设施。 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class WorkbenchCliServletRegistrationTest {
    private static final String SECRET = "servlet-registration-jwt-test-secret-at-least-32-bytes";
    private static final String CLI_TOKEN = "wbcli_servlet_registration_access";
    private AnnotationConfigServletWebServerApplicationContext context;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    @BeforeAll
    void startTomcat() {
        context = new AnnotationConfigServletWebServerApplicationContext();
        context.getEnvironment().setActiveProfiles("workbench-cli-servlet-fixture");
        context.getEnvironment().getPropertySources().addFirst(new org.springframework.core.env.MapPropertySource(
                "jwt-fixture", java.util.Map.of("jwt.secret", SECRET)));
        context.register(ServerConfiguration.class);
        startContext(context);
    }

    private static void startContext(AnnotationConfigServletWebServerApplicationContext application) {
        try {
            application.refresh();
            application.start();
        } catch (RuntimeException failure) {
            application.close();
            throw failure;
        }
    }

    @AfterAll
    void stopTomcat() {
        if (context != null) context.close();
        http.close();
    }

    @BeforeEach
    void resetFixtures() {
        context.getBean(WorkbenchCliSecurityConfiguration.class).setEnabled(true);
        context.getBean(ProbeController.class).resetCalls();
        clearInvocations(context.getBean(JwtAuthenticationFilter.class),
                context.getBean(ServiceTokenAuthenticationFilter.class),
                context.getBean(WorkbenchCliAuthenticationFilter.class),
                context.getBean(RedisTemplate.class), context.getBean(JdbcOAuth2AuthorizationService.class));
    }

    @Test
    void authenticationFiltersAreAbsentFromServletRegistrations() {
        var registrations = context.getServletContext().getFilterRegistrations();
        assertTrue(registrations.containsKey("springSecurityFilterChain"));
        assertTrue(registrations.values().stream().noneMatch(registration ->
                registration.getClassName().contains("JwtAuthenticationFilter")
                || registration.getClassName().contains("ServiceTokenAuthenticationFilter")
                || registration.getClassName().contains("WorkbenchCliAuthenticationFilter")), registrations.toString());
    }

    @Test
    void signedJwtRunsEachAuthenticationFilterOnce() throws Exception {
        String jwt = Jwts.builder().setSubject("browser-user").claim("userId", 42)
                .setExpiration(Date.from(Instant.now().plusSeconds(120)))
                .signWith(Keys.hmacShaKeyFor(SECRET.getBytes(StandardCharsets.UTF_8))).compact();

        var response = get("/api/probe/identity", jwt);

        assertEquals(200, response.statusCode(), response.body());
        assertEquals("browser-user", response.body());
        verifyEachFilterOnce();
        verify(context.getBean(RedisTemplate.class), times(1)).hasKey("jwt:blacklist:" + jwt);
        verifyNoInteractions(context.getBean(JdbcOAuth2AuthorizationService.class));
    }

    @Test
    void cliAccessRunsEachAuthenticationFilterOnceAndSkipsJwtRedis() throws Exception {
        var response = get("/api/workbench/access-context", CLI_TOKEN);

        assertEquals(200, response.statusCode(), response.body());
        assertEquals("cli-user", response.body());
        verifyEachFilterOnce();
        verify(context.getBean(JdbcOAuth2AuthorizationService.class), times(1))
                .findByToken(CLI_TOKEN, OAuth2TokenType.ACCESS_TOKEN);
        verifyNoInteractions(context.getBean(RedisTemplate.class));
    }

    @Test
    void cliIdentityCannotForwardFromAllowedEndpointToOtherAuthenticatedApi() throws Exception {
        var response = get("/api/workbench/member-candidates", CLI_TOKEN);

        assertEquals(403, response.statusCode(), response.body());
        assertTrue(response.headers().firstValue("Content-Type").orElse("").contains("application/json"));
        var body = new com.fasterxml.jackson.databind.ObjectMapper().readTree(response.body());
        assertTrue(body.has("code"), response.body());
        assertTrue(body.has("message"), response.body());
        assertEquals(0, context.getBean(ProbeController.class).targetCount());
        verify(context.getBean(JdbcOAuth2AuthorizationService.class), times(1))
                .findByToken(CLI_TOKEN, OAuth2TokenType.ACCESS_TOKEN);
    }

    @Test
    void disabledCliAuthenticationNeverReadsAuthorizationStore() throws Exception {
        context.getBean(WorkbenchCliSecurityConfiguration.class).setEnabled(false);

        var response = get("/api/workbench/access-context", CLI_TOKEN);

        assertEquals(401, response.statusCode(), response.body());
        verifyNoInteractions(context.getBean(JdbcOAuth2AuthorizationService.class));
        verifyNoInteractions(context.getBean(RedisTemplate.class));
    }

    private HttpResponse<String> get(String path, String token) throws Exception {
        int port = context.getWebServer().getPort();
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(10)).header("Authorization", "Bearer " + token).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private void verifyEachFilterOnce() throws Exception {
        verify(context.getBean(JwtAuthenticationFilter.class), times(1))
                .doFilter(any(ServletRequest.class), any(ServletResponse.class), any(FilterChain.class));
        verify(context.getBean(ServiceTokenAuthenticationFilter.class), times(1))
                .doFilter(any(ServletRequest.class), any(ServletResponse.class), any(FilterChain.class));
        verify(context.getBean(WorkbenchCliAuthenticationFilter.class), times(1))
                .doFilter(any(ServletRequest.class), any(ServletResponse.class), any(FilterChain.class));
    }

    @Configuration(proxyBeanMethods = false)
    @Profile("workbench-cli-servlet-fixture")
    @EnableWebMvc
    @Import({SecurityConfig.class, WorkbenchCliSecurityConfiguration.class})
    static class ServerConfiguration {
        @Bean
        static org.springframework.context.support.PropertySourcesPlaceholderConfigurer propertyPlaceholders() {
            return new org.springframework.context.support.PropertySourcesPlaceholderConfigurer();
        }

        @Bean
        static BeanPostProcessor spyAuthenticationFilters() {
            return new BeanPostProcessor() {
                @Override public Object postProcessAfterInitialization(Object bean, String name) {
                    return bean instanceof JwtAuthenticationFilter
                            || bean instanceof ServiceTokenAuthenticationFilter
                            || bean instanceof WorkbenchCliAuthenticationFilter ? spy(bean) : bean;
                }
            };
        }

        @Bean
        TomcatServletWebServerFactory webServerFactory() throws Exception {
            Path base = Path.of("target", "cli-servlet-registration").toAbsolutePath();
            Path document = Files.createDirectories(base.resolve("document"));
            Path work = Files.createDirectories(base.resolve("work"));
            var factory = new TomcatServletWebServerFactory(0);
            factory.setAddress(InetAddress.getByName("127.0.0.1"));
            factory.setBaseDirectory(Files.createDirectories(base.resolve("tomcat")).toFile());
            factory.getSettings().setDocumentRoot(document.toFile());
            factory.addContextCustomizers(tomcat -> {
                if (!(tomcat instanceof org.apache.catalina.core.StandardContext standardContext)) {
                    throw new IllegalStateException("Tomcat context must support a project-local work directory");
                }
                standardContext.setWorkDir(work.toString());
            });
            return factory;
        }

        @Bean org.springframework.boot.webmvc.autoconfigure.DispatcherServletPath dispatcherServletPath() {
            return () -> "";
        }
        @Bean DispatcherServlet dispatcherServlet() { return new DispatcherServlet(); }
        @Bean ServletRegistrationBean<DispatcherServlet> dispatcherRegistration(DispatcherServlet servlet) {
            var registration = new ServletRegistrationBean<>(servlet, "/");
            registration.setName("dispatcherServlet");
            registration.setLoadOnStartup(1);
            return registration;
        }
        @Bean DelegatingFilterProxyRegistrationBean securityProxy() {
            var registration = new DelegatingFilterProxyRegistrationBean("springSecurityFilterChain");
            // 模拟未把 FORWARD 映射到安全链的容器，验证 MVC 接缝自身守住嵌套转发。
            registration.setName("springSecurityFilterChain");
            registration.setDispatcherTypes(DispatcherType.REQUEST);
            registration.setOrder(-100);
            return registration;
        }
        @Bean RedisTemplate<String, Object> redisTemplate() { return mock(RedisTemplate.class); }
        @Bean JwtAuthenticationFilter jwtAuthenticationFilter(RedisTemplate<String, Object> redis) {
            return new JwtAuthenticationFilter(redis);
        }
        @Bean ServiceTokenAuthenticationFilter serviceTokenAuthenticationFilter() {
            return new ServiceTokenAuthenticationFilter();
        }
        @Bean WorkbenchMembershipService membership() {
            var membership = mock(WorkbenchMembershipService.class);
            when(membership.accessContext()).thenReturn(new WorkbenchMembershipService.AccessContext(
                    "42", "CLI member", true, true, false, "1", false));
            return membership;
        }
        @Bean RegisteredClientRepository clients() {
            var repository = mock(RegisteredClientRepository.class);
            when(repository.findById("cli-fixture")).thenReturn(client());
            return repository;
        }
        @Bean JdbcOAuth2AuthorizationService authorizations() {
            var service = mock(JdbcOAuth2AuthorizationService.class);
            Instant now = Instant.now();
            var access = new OAuth2AccessToken(OAuth2AccessToken.TokenType.BEARER, CLI_TOKEN,
                    now.minusSeconds(5), now.plusSeconds(600), Set.of("workbench"));
            var authorization = OAuth2Authorization.withRegisteredClient(client()).id("grant-fixture")
                    .principalName("cli-user")
                    .attribute(WorkbenchCliAuthentication.ACCOUNT_ID_ATTRIBUTE, "42")
                    .authorizationGrantType(AuthorizationGrantType.DEVICE_CODE)
                    .authorizedScopes(Set.of("workbench")).accessToken(access).build();
            when(service.findByToken(CLI_TOKEN, OAuth2TokenType.ACCESS_TOKEN)).thenReturn(authorization);
            return service;
        }
        private static RegisteredClient client() {
            return RegisteredClient.withId("cli-fixture").clientId("workbench-cli")
                    .clientAuthenticationMethod(ClientAuthenticationMethod.NONE)
                    .authorizationGrantType(AuthorizationGrantType.DEVICE_CODE)
                    .authorizationGrantType(AuthorizationGrantType.REFRESH_TOKEN).scope("workbench")
                    .tokenSettings(TokenSettings.builder().accessTokenFormat(OAuth2TokenFormat.REFERENCE)
                            .reuseRefreshTokens(false).build())
                    .build();
        }
        @Bean ProbeController probeController() { return new ProbeController(); }
    }

    @Controller
    @Profile("workbench-cli-servlet-fixture")
    static class ProbeController {
        final AtomicInteger targetCalls = new AtomicInteger();
        public void resetCalls() { targetCalls.set(0); }
        public int targetCount() { return targetCalls.get(); }
        @GetMapping({"/api/workbench/access-context", "/api/probe/identity"})
        @ResponseBody
        @PreAuthorize("isAuthenticated()")
        public String identity() { return SecurityContextHolder.getContext().getAuthentication().getName(); }
        @GetMapping("/api/workbench/member-candidates")
        public String forwardToOtherApi() { return "forward:/api/probe/forward-target"; }
        @GetMapping("/api/probe/forward-target")
        @ResponseBody
        @PreAuthorize("isAuthenticated()")
        public String target() {
            targetCalls.incrementAndGet();
            return "unexpected-forward-success";
        }
    }
}
