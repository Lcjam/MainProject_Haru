package com.example.demo.security.oauth2;

import com.example.demo.dto.auth.LoginResponse;
import com.example.demo.mapper.UserMapper;
import com.example.demo.model.User;
import com.example.demo.security.JwtTokenProvider;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.List;

/**
 * 소셜 로그인 결과를 화면에 넘기는 일회용 코드.
 * 세션이 Redis에 있으면 요청마다 세션 객체가 달라 synchronized(session)으로는 동시 교환을 막지 못한다.
 * 그래서 코드를 별도 Redis 키에 두고 GETDEL 하나로 읽고 지운다.
 */
@Service
public class OAuth2LoginCodeService {
    private static final String KEY_PREFIX = "oauth2:login-code:";
    private static final Duration CODE_TTL = Duration.ofMinutes(2);

    private final SecureRandom secureRandom = new SecureRandom();
    private final JwtTokenProvider jwtTokenProvider;
    private final StringRedisTemplate redis;
    private final UserMapper userMapper;

    public OAuth2LoginCodeService(JwtTokenProvider jwtTokenProvider, StringRedisTemplate redis, UserMapper userMapper) {
        this.jwtTokenProvider = jwtTokenProvider;
        this.redis = redis;
        this.userMapper = userMapper;
    }

    public String issue(HttpServletRequest request, CustomOAuth2User user) {
        byte[] bytes = new byte[32];
        secureRandom.nextBytes(bytes);
        String code = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        redis.opsForValue().set(key(request.getSession(), code), user.getEmail(), CODE_TTL);
        return code;
    }

    public LoginResponse consume(HttpServletRequest request, String code) {
        if (!StringUtils.hasText(code)) {
            return null;
        }
        HttpSession session = request.getSession(false);
        if (session == null) {
            return null;
        }
        String email = redis.opsForValue().getAndDelete(key(session, code));
        if (email == null) {
            return null;
        }
        // 콜백 뒤에 탈퇴하거나 권한이 바뀌었을 수 있으므로 토큰을 만들기 직전의 회원 정보를 쓴다.
        User user = userMapper.findByEmail(email);
        if (user == null || !"Active".equals(user.getAccountStatus())) {
            return null;
        }
        return LoginResponse.builder()
                .success(true)
                .token(jwtTokenProvider.createToken(user.getId().intValue(), user.getEmail(), List.of("ROLE_" + user.getAuthority())))
                .email(user.getEmail())
                .nickname(user.getNickname())
                .message("로그인 성공")
                .build();
    }

    /** 세션 번호가 키에 들어가므로 다른 브라우저의 요청이나 틀린 코드는 정상 코드를 찾지도 지우지도 못한다. */
    private static String key(HttpSession session, String code) {
        return KEY_PREFIX + session.getId() + ":" + code;
    }
}
