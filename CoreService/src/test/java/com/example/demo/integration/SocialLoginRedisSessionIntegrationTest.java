package com.example.demo.integration;

import com.example.demo.config.OAuth2Config;
import com.example.demo.config.SecurityBeanConfig;
import com.example.demo.config.SecurityConfig;
import com.example.demo.controller.OAuth2Controller;
import com.example.demo.mapper.UserMapper;
import com.example.demo.model.User;
import com.example.demo.security.JwtAuthenticationEntryPoint;
import com.example.demo.security.JwtTokenBlacklistService;
import com.example.demo.security.JwtTokenProvider;
import com.example.demo.security.oauth2.CustomOAuth2UserService;
import com.example.demo.security.oauth2.OAuth2LoginCodeService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.web.util.UriComponentsBuilder;

import java.io.IOException;
import java.net.CookieManager;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 운영과 같이 세션을 실제 Redis에 두고, Core 두 대와 가짜 제공자로 소셜 로그인을 시작부터 교환까지 확인한다.
 * 메모리 세션(MockHttpSession) 테스트는 세션 직렬화 실패와 서버 간 동시 교환을 잡지 못한다.
 */
@Tag("redis")
class SocialLoginRedisSessionIntegrationTest {
    private static final String REDIRECT_URI = "http://localhost:3000/oauth2/redirect";
    private static final String SESSION_NAMESPACE = "haru:test:session:" + UUID.randomUUID();
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String CODE_KEY_PREFIX = "oauth2:login-code:";
    /** 두 Core가 함께 보는 회원 표. 테스트마다 다른 이메일을 써서 서로 영향을 주지 않는다. */
    private static final Map<String, User> MEMBERS = new ConcurrentHashMap<>();
    private static final Set<String> ISSUED_KEYS = ConcurrentHashMap.newKeySet();

    private static HttpServer provider;
    private static ConfigurableApplicationContext first;
    private static ConfigurableApplicationContext second;

    @BeforeAll
    static void startProviderAndTwoCoreServers() throws Exception {
        provider = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        // 인가 코드 → 액세스 토큰 → 이메일로 그대로 이어서, 콜백의 code 값이 곧 로그인하는 사람이 된다.
        respondJson("/token", exchange -> {
            String form = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String member = UriComponentsBuilder.fromUriString("/?" + form).build().getQueryParams().getFirst("code");
            return "{\"access_token\":\"" + member + "\",\"token_type\":\"Bearer\",\"expires_in\":60}";
        });
        respondJson("/me", exchange -> {
            String member = exchange.getRequestHeaders().getFirst("Authorization").substring("Bearer ".length());
            return "{\"sub\":\"1\",\"email\":\"" + email(member) + "\",\"name\":\"social\"}";
        });
        provider.start();
        first = startCore();
        second = startCore();
    }

    @AfterAll
    static void stopServers() {
        try {
            if (first != null) {
                StringRedisTemplate redis = first.getBean(StringRedisTemplate.class);
                Set<String> owned = new HashSet<>(ISSUED_KEYS);
                owned.addAll(redis.keys(SESSION_NAMESPACE + ":*"));
                redis.delete(owned);
            }
        } finally {
            if (first != null) first.close();
            if (second != null) second.close();
            if (provider != null) provider.stop(0);
        }
    }

    @Test
    void loginStartedOnOneServerFinishesOnAnotherAndTheCodeIsBoundToTheBrowser() throws Exception {
        member("crossing", "Active", "USER");
        Browser browser = new Browser();
        String code = login(browser, "crossing", first, second);

        assertRejected(exchange(new Browser(), first, code));
        assertRejected(exchange(browser, first, "wrong-code"));

        HttpResponse<String> exchanged = exchange(browser, first, code);
        assertEquals(200, exchanged.statusCode());
        assertLoggedIn(exchanged, "crossing", "ROLE_USER");

        assertRejected(exchange(browser, second, code));
    }

    @Test
    void onlyOneOfConcurrentExchangesAcrossTwoServersSucceeds() throws Exception {
        member("racing", "Active", "USER");
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            for (int round = 0; round < 10; round++) {
                Browser browser = new Browser();
                String code = login(browser, "racing", first, second);
                CyclicBarrier gate = new CyclicBarrier(8);
                List<Future<HttpResponse<String>>> results = new ArrayList<>();
                for (int i = 0; i < 8; i++) {
                    ConfigurableApplicationContext core = i % 2 == 0 ? first : second;
                    results.add(pool.submit(() -> {
                        gate.await(10, TimeUnit.SECONDS);
                        return exchange(browser, core, code);
                    }));
                }
                int succeeded = 0;
                List<Integer> statuses = new ArrayList<>();
                for (Future<HttpResponse<String>> result : results) {
                    HttpResponse<String> response = result.get(15, TimeUnit.SECONDS);
                    statuses.add(response.statusCode());
                    if (response.statusCode() == 200) {
                        succeeded++;
                        assertLoggedIn(response, "racing", "ROLE_USER");
                    } else {
                        assertRejected(response);
                    }
                }
                assertEquals(1, succeeded, "round " + round + ": " + statuses);
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void redisHoldsOnlyTheEmailForAtMostTwoMinutes() throws Exception {
        member("stored", "Active", "USER");
        Browser browser = new Browser();
        String code = login(browser, "stored", first, first);
        StringRedisTemplate redis = first.getBean(StringRedisTemplate.class);
        String key = codeKey(browser, code);

        assertEquals(email("stored"), redis.opsForValue().get(key));
        Long ttl = redis.getExpire(key);
        assertNotNull(ttl);
        assertTrue(ttl > 60 && ttl <= 120, "ttl=" + ttl);

        redis.expire(key, Duration.ofMillis(50));
        Thread.sleep(200);
        assertRejected(exchange(browser, first, code));
    }

    @Test
    void secondLoginInTheSameBrowserReplacesTheFirstCode() throws Exception {
        member("again", "Active", "USER");
        Browser browser = new Browser();
        String firstCode = login(browser, "again", first, second);
        String secondCode = login(browser, "again", second, first);

        assertRejected(exchange(browser, first, firstCode));
        assertLoggedIn(exchange(browser, second, secondCode), "again", "ROLE_USER");
    }

    @Test
    void withdrawnAccountReturnsToTheFrontendWithoutACode() throws Exception {
        member("withdrawn", "Withdrawal", "USER");
        Browser browser = new Browser();

        assertEquals(REDIRECT_URI + "?error=authentication_failed", finish(browser, "withdrawn", first, first));

        UserMapper mapper = first.getBean(UserMapper.class);
        verify(mapper).findByEmail(email("withdrawn"));
        verify(mapper, never()).updateLoginTime(email("withdrawn"));
        assertEquals(Set.of(), first.getBean(StringRedisTemplate.class).keys(CODE_KEY_PREFIX + browser.sessionId() + ":*"));
    }

    @Test
    void exchangeUsesTheAccountAsItIsNowNotAsItWasAtTheCallback() throws Exception {
        member("leaving", "Active", "USER");
        Browser leaving = new Browser();
        String leavingCode = login(leaving, "leaving", first, first);
        member("leaving", "Withdrawal", "USER");
        assertRejected(exchange(leaving, first, leavingCode));

        member("demoted", "Active", "ADMIN");
        Browser demoted = new Browser();
        String demotedCode = login(demoted, "demoted", first, first);
        member("demoted", "Active", "USER");
        assertLoggedIn(exchange(demoted, first, demotedCode), "demoted", "ROLE_USER");
    }

    private static void member(String name, String accountStatus, String authority) {
        MEMBERS.put(email(name), User.builder().id(7L).email(email(name)).name("social").nickname("nick-" + name)
                .authority(authority).accountStatus(accountStatus).build());
    }

    private static String email(String member) {
        return member + "@haru.test";
    }

    private static void assertLoggedIn(HttpResponse<String> response, String member, String role) throws Exception {
        assertEquals(200, response.statusCode(), response.body());
        JsonNode login = MAPPER.readTree(response.body()).get("data");
        assertEquals(email(member), login.get("email").asText());
        assertEquals("nick-" + member, login.get("nickname").asText());
        Authentication authentication = first.getBean(JwtTokenProvider.class).getAuthentication(login.get("token").asText());
        assertEquals(email(member), authentication.getName());
        assertEquals(List.of(role), authentication.getAuthorities().stream().map(GrantedAuthority::getAuthority).toList());
    }

    private static void assertRejected(HttpResponse<String> response) throws Exception {
        assertEquals(401, response.statusCode(), response.body());
        assertEquals("AUTH_INVALID", MAPPER.readTree(response.body()).get("code").asText());
    }

    private static String codeKey(Browser browser, String code) {
        return CODE_KEY_PREFIX + browser.sessionId() + ":" + code;
    }

    private static String login(Browser browser, String member, ConfigurableApplicationContext start, ConfigurableApplicationContext callback) throws Exception {
        String location = finish(browser, member, start, callback);
        assertTrue(location.startsWith(REDIRECT_URI + "?code="), location);
        String code = UriComponentsBuilder.fromUriString(location).build().getQueryParams().getFirst("code");
        ISSUED_KEYS.add(codeKey(browser, code));
        return code;
    }

    private static String finish(Browser browser, String member, ConfigurableApplicationContext start, ConfigurableApplicationContext callback) throws Exception {
        HttpResponse<String> toProvider = browser.get(start, "/api/core/auth/oauth2/authorize/google?redirect_uri="
                + URLEncoder.encode(REDIRECT_URI, StandardCharsets.UTF_8));
        assertEquals(302, toProvider.statusCode(), toProvider.body());
        String state = UriComponentsBuilder.fromUriString(location(toProvider)).build().getQueryParams().getFirst("state");
        HttpResponse<String> toFrontend = browser.get(callback, "/api/core/auth/oauth2/callback/google?code=" + member + "&state=" + state);
        assertEquals(302, toFrontend.statusCode(), toFrontend.body());
        return location(toFrontend);
    }

    private static HttpResponse<String> exchange(Browser browser, ConfigurableApplicationContext core, String code) throws Exception {
        return browser.client.send(HttpRequest.newBuilder(uri(core, "/api/core/auth/oauth2/exchange"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"code\":\"" + code + "\"}")).build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String location(HttpResponse<String> response) {
        return response.headers().firstValue("Location").orElseThrow();
    }

    private static URI uri(ConfigurableApplicationContext core, String path) {
        return URI.create("http://localhost:" + core.getEnvironment().getRequiredProperty("local.server.port") + path);
    }

    private static void respondJson(String path, ProviderResponse response) {
        provider.createContext(path, exchange -> {
            byte[] bytes = response.body(exchange).getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
    }

    @FunctionalInterface
    private interface ProviderResponse {
        String body(HttpExchange exchange) throws IOException;
    }

    private static ConfigurableApplicationContext startCore() {
        String providerUrl = "http://127.0.0.1:" + provider.getAddress().getPort();
        String password = System.getenv("HARU_TEST_REDIS_PASSWORD");
        return new SpringApplicationBuilder(TestApplication.class).run(
                "--server.port=0",
                "--spring.jmx.enabled=false",
                "--spring.data.redis.host=" + required("HARU_TEST_REDIS_HOST"),
                "--spring.data.redis.port=" + required("HARU_TEST_REDIS_PORT"),
                "--spring.data.redis.password=" + (password == null ? "" : password),
                "--spring.session.redis.namespace=" + SESSION_NAMESPACE,
                "--oauth2.authorizedRedirectUris=" + REDIRECT_URI,
                "--spring.security.oauth2.client.registration.google.client-id=test-client",
                "--spring.security.oauth2.client.registration.google.client-secret=test-only",
                "--spring.security.oauth2.client.provider.google.authorization-uri=" + providerUrl + "/authorize",
                "--spring.security.oauth2.client.provider.google.token-uri=" + providerUrl + "/token",
                "--spring.security.oauth2.client.provider.google.user-info-uri=" + providerUrl + "/me",
                "--spring.security.oauth2.client.provider.google.user-name-attribute=sub");
    }

    private static String required(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) throw new IllegalStateException(name + " must be explicitly configured");
        return value;
    }

    private static final class Browser {
        private final CookieManager cookies = new CookieManager();
        private final HttpClient client = HttpClient.newBuilder().cookieHandler(cookies).build();

        HttpResponse<String> get(ConfigurableApplicationContext core, String path) throws Exception {
            return client.send(HttpRequest.newBuilder(uri(core, path)).GET().build(), HttpResponse.BodyHandlers.ofString());
        }

        String sessionId() {
            String cookie = cookies.getCookieStore().getCookies().stream()
                    .filter(candidate -> candidate.getName().equals("SESSION")).findFirst().orElseThrow().getValue();
            return new String(Base64.getDecoder().decode(cookie), StandardCharsets.UTF_8);
        }
    }

    @SpringBootConfiguration(proxyBeanMethods = false)
    @EnableAutoConfiguration(exclude = DataSourceAutoConfiguration.class)
    @Import({SecurityConfig.class, OAuth2Config.class, SecurityBeanConfig.class, CustomOAuth2UserService.class,
            OAuth2LoginCodeService.class, OAuth2Controller.class})
    static class TestApplication {
        @Bean JwtTokenProvider jwtTokenProvider() {
            return new JwtTokenProvider("social-login-redis-session-test-secret", 60_000);
        }
        @Bean JwtTokenBlacklistService blacklistService() { return mock(JwtTokenBlacklistService.class); }
        @Bean JwtAuthenticationEntryPoint entryPoint() { return new JwtAuthenticationEntryPoint(); }
        @Bean UserMapper userMapper() {
            UserMapper mapper = mock(UserMapper.class);
            when(mapper.findByEmail(anyString())).thenAnswer(call -> MEMBERS.get(call.<String>getArgument(0)));
            return mapper;
        }
    }
}
