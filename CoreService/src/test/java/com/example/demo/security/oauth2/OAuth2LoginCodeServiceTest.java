package com.example.demo.security.oauth2;

import com.example.demo.dto.auth.LoginResponse;
import com.example.demo.mapper.UserMapper;
import com.example.demo.model.User;
import com.example.demo.security.JwtTokenProvider;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class OAuth2LoginCodeServiceTest {
    private final JwtTokenProvider tokenProvider = mock(JwtTokenProvider.class);
    private final InMemoryLoginCodeRedis redis = new InMemoryLoginCodeRedis();
    private final UserMapper userMapper = mock(UserMapper.class);
    private final OAuth2LoginCodeService service = new OAuth2LoginCodeService(tokenProvider, redis.template, userMapper);

    @BeforeEach
    void activeMember() {
        when(userMapper.findByEmail("user@example.com")).thenReturn(member("Haru", "USER", "Active"));
    }

    @Test
    void exchangesCodeOnceOnlyForTheIssuingBrowserSession() {
        when(tokenProvider.createToken(any(), any(), any())).thenReturn("jwt-value");
        var session = new MockHttpSession();
        var issuingRequest = new MockHttpServletRequest();
        issuingRequest.setSession(session);
        String code = service.issue(issuingRequest, user());

        var sameBrowser = new MockHttpServletRequest();
        sameBrowser.setSession(session);
        assertThat(service.consume(sameBrowser, code)).extracting("token", "email", "nickname")
                .containsExactly("jwt-value", "user@example.com", "Haru");
        assertThat(service.consume(sameBrowser, code)).isNull();

        var otherBrowser = new MockHttpServletRequest();
        otherBrowser.setSession(new MockHttpSession());
        assertThat(service.consume(otherBrowser, code)).isNull();
    }

    @Test
    void anotherBrowserOrAWrongCodeDoesNotUseUpTheRightCode() {
        when(tokenProvider.createToken(any(), any(), any())).thenReturn("jwt-value");
        var browser = requestWith(new MockHttpSession());
        String code = service.issue(browser, user());

        assertThat(service.consume(requestWith(new MockHttpSession()), code)).isNull();
        assertThat(service.consume(browser, "wrong")).isNull();
        assertThat(service.consume(browser, " ")).isNull();
        assertThat(service.consume(new MockHttpServletRequest(), code)).isNull();
        verifyNoInteractions(userMapper);

        var login = service.consume(browser, code);
        assertThat(login.isSuccess()).isTrue();
        assertThat(login.getMessage()).isEqualTo("로그인 성공");
    }

    @Test
    void storesOnlyTheEmailForTwoMinutesAndIssuesTheTokenAtExchange() {
        when(tokenProvider.createToken(7, "user@example.com", List.of("ROLE_USER"))).thenReturn("jwt-value");
        var session = new MockHttpSession();
        String code = service.issue(requestWith(session), user());

        String key = "oauth2:login-code:" + session.getId() + ":" + code;
        verify(tokenProvider, never()).createToken(any(), any(), any());
        assertThat(code).hasSize(43);
        assertThat(redis.values).containsExactly(Map.entry(key, "user@example.com"));
        assertThat(redis.ttls).containsExactly(Map.entry(key, Duration.ofMinutes(2)));

        assertThat(service.consume(requestWith(session), code)).extracting("token", "email", "nickname")
                .containsExactly("jwt-value", "user@example.com", "Haru");
        assertThat(redis.values).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"Withdrawal", "Deactivated", "Dormant"})
    void accountDeactivatedAfterTheCallbackGetsNoToken(String status) {
        var browser = requestWith(new MockHttpSession());
        String code = service.issue(browser, user());
        when(userMapper.findByEmail("user@example.com")).thenReturn(member("Haru", "USER", status));

        assertThat(service.consume(browser, code)).isNull();

        verify(tokenProvider, never()).createToken(any(), any(), any());
        assertThat(redis.values).isEmpty();
    }

    @Test
    void accountRemovedAfterTheCallbackGetsNoToken() {
        var browser = requestWith(new MockHttpSession());
        String code = service.issue(browser, user());
        when(userMapper.findByEmail("user@example.com")).thenReturn(null);

        assertThat(service.consume(browser, code)).isNull();
        verify(tokenProvider, never()).createToken(any(), any(), any());
    }

    @Test
    void tokenCarriesTheRoleAndNicknameHeldAtExchange() {
        when(tokenProvider.createToken(7, "user@example.com", List.of("ROLE_ADMIN"))).thenReturn("admin-jwt");
        var browser = requestWith(new MockHttpSession());
        String code = service.issue(browser, user());
        when(userMapper.findByEmail("user@example.com")).thenReturn(member("Renamed", "ADMIN", "Active"));

        LoginResponse login = service.consume(browser, code);

        assertThat(login.getToken()).isEqualTo("admin-jwt");
        assertThat(login.getNickname()).isEqualTo("Renamed");
    }

    private static User member(String nickname, String authority, String status) {
        return User.builder().id(7L).email("user@example.com").nickname(nickname).authority(authority).accountStatus(status).build();
    }

    private static MockHttpServletRequest requestWith(MockHttpSession session) {
        var request = new MockHttpServletRequest();
        request.setSession(session);
        return request;
    }

    private static CustomOAuth2User user() {
        return new CustomOAuth2User(7, "user@example.com", "Haru",
                List.of(new SimpleGrantedAuthority("ROLE_USER")), Map.of("email", "user@example.com"), "email");
    }
}
