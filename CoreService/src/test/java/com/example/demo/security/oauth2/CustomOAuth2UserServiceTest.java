package com.example.demo.security.oauth2;

import com.example.demo.mapper.UserMapper;
import com.example.demo.model.User;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.RequestEntity;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.InternalAuthenticationServiceException;
import org.springframework.security.config.oauth2.client.CommonOAuth2Provider;
import org.springframework.security.oauth2.client.userinfo.OAuth2UserRequest;
import org.springframework.security.oauth2.core.OAuth2AccessToken;
import org.springframework.web.client.RestOperations;

import java.time.Instant;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class CustomOAuth2UserServiceTest {
    private static final String EMAIL = "social@example.com";
    private final UserMapper userMapper = mock(UserMapper.class);
    private final CustomOAuth2UserService service = new CustomOAuth2UserService(userMapper);

    @BeforeEach
    @SuppressWarnings("unchecked")
    void providerReturnsTheUser() {
        RestOperations provider = mock(RestOperations.class);
        when(provider.exchange(any(RequestEntity.class), any(ParameterizedTypeReference.class)))
                .thenReturn(ResponseEntity.ok(Map.of("sub", "1", "email", EMAIL, "name", "social")));
        service.setRestOperations(provider);
    }

    @Test
    void activeMemberLogsInWithTheExistingAccount() {
        when(userMapper.findByEmail(EMAIL)).thenReturn(member("Active"));

        CustomOAuth2User user = (CustomOAuth2User) service.loadUser(request());

        assertThat(user.getUserId()).isEqualTo(7);
        assertThat(user.getEmail()).isEqualTo(EMAIL);
        verify(userMapper).updateLoginTime(EMAIL);
        verify(userMapper, never()).insertUser(any());
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"Withdrawal", "Deactivated", "Dormant"})
    void accountThatIsNotActiveIsRejected(String status) {
        when(userMapper.findByEmail(EMAIL)).thenReturn(member(status));

        assertThatThrownBy(() -> service.loadUser(request())).isInstanceOf(InternalAuthenticationServiceException.class);

        verify(userMapper, never()).updateLoginTime(any());
    }

    @Test
    void passwordLockDoesNotBlockSocialLoginAndStaysInPlace() {
        User locked = member("Active");
        locked.setLoginIsLocked(true);
        when(userMapper.findByEmail(EMAIL)).thenReturn(locked);

        assertThat(service.loadUser(request())).isInstanceOf(CustomOAuth2User.class);

        verify(userMapper, never()).updateLoginLockStatus(any(), anyBoolean());
        verify(userMapper, never()).updateFailedLoginAttempts(any(), anyInt());
    }

    @Test
    void unknownEmailRegistersAnActiveSocialMember() {
        when(userMapper.insertUser(any())).thenAnswer(call -> {
            call.<User>getArgument(0).setId(8L);
            return 1;
        });

        CustomOAuth2User user = (CustomOAuth2User) service.loadUser(request());

        ArgumentCaptor<User> saved = ArgumentCaptor.forClass(User.class);
        verify(userMapper).insertUser(saved.capture());
        assertThat(saved.getValue().getLoginMethod()).isEqualTo("SOCIAL");
        assertThat(saved.getValue().getSocialProvider()).isEqualTo("GOOGLE");
        assertThat(saved.getValue().getAccountStatus()).isEqualTo("Active");
        assertThat(user.getUserId()).isEqualTo(8);
    }

    private static User member(String status) {
        return User.builder().id(7L).email(EMAIL).name("social").nickname("haru").authority("USER").accountStatus(status).build();
    }

    private static OAuth2UserRequest request() {
        var registration = CommonOAuth2Provider.GOOGLE.getBuilder("google").clientId("client").clientSecret("fixture").build();
        var token = new OAuth2AccessToken(OAuth2AccessToken.TokenType.BEARER, "fixture", Instant.now(), Instant.now().plusSeconds(60));
        return new OAuth2UserRequest(registration, token);
    }
}
