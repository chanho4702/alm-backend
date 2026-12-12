package com.platform.almbackend.config;

import com.platform.common.security.InternalTokenFilter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.intercept.AuthorizationFilter;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

/**
 * 서비스 간 전용 경로({@code /internal/**})의 보안 체인 — 부르는 쪽이 사람이 아니라 이관 엔진(migration-service)이라
 * JWT 체인({@link SecurityConfig})과 갈라 둔다. 게이트웨이·nginx는 이 경로를 라우팅하지 않는다.
 */
@Configuration
public class InternalApiSecurityConfig {
    public static final String ACTOR_HEADER = "X-Actor-Id";
    static final String DENIED_MESSAGE = "내부 전용 경로입니다.";
    private static final String ROLE = "INTERNAL";

    @Bean
    @Order(0)
    SecurityFilterChain internalFilterChain(
            HttpSecurity http, @Value("${platform.alm.import.internal-token:}") String tokens) throws Exception {
        http.securityMatcher("/internal/**")
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .csrf(csrf -> csrf.disable())
                // 빈으로 노출하지 않는다 — Boot가 서블릿 필터로 한 번 더 등록해 모든 경로에서 돈다
                .addFilterBefore(new SharedTokenFilter(tokens), AuthorizationFilter.class)
                .authorizeHttpRequests(auth -> auth.anyRequest().hasRole(ROLE))
                .exceptionHandling(e -> e
                        .authenticationEntryPoint((request, response, ex) -> deny(response))
                        .accessDeniedHandler((request, response, ex) -> deny(response)));
        return http.build();
    }

    /**
     * 공유 토큰 검사 — {@code 신,구} 목록을 받는다(무중단 교체). 값 비교는 스타터 필터(상수 시간)에 맡기고, 유효한 값이
     * 하나도 없으면 전부 거부한다. 스타터 0.17.0 필터는 값 하나만 받아서 여기서 나눈다.
     */
    private static final class SharedTokenFilter extends OncePerRequestFilter {
        private final List<InternalTokenFilter> accepted;

        SharedTokenFilter(String tokens) {
            this.accepted = Arrays.stream(tokens == null ? new String[0] : tokens.split(","))
                    .map(String::trim).filter(token -> !token.isEmpty())
                    .map(InternalTokenFilter::new).toList();
        }

        @Override
        protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
                throws ServletException, IOException {
            String presented = request.getHeader(InternalTokenFilter.DEFAULT_HEADER);
            boolean ok = false;
            if (presented != null) {
                for (InternalTokenFilter candidate : accepted) ok |= candidate.matches(presented);
            }
            if (!ok) {
                deny(response);
                return;
            }
            SecurityContext context = SecurityContextHolder.createEmptyContext();
            context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(
                    "internal", null, List.of(new SimpleGrantedAuthority("ROLE_" + ROLE))));
            SecurityContextHolder.setContext(context);
            chain.doFilter(request, response);
        }
    }

    /** 토큰이 없는지 틀렸는지 알려 주지 않는다 — 본문은 플랫폼 오류 계약을 지킨다 */
    private static void deny(HttpServletResponse response) throws IOException {
        response.setStatus(HttpServletResponse.SC_FORBIDDEN);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.getOutputStream().write(("{\"error\":\"" + DENIED_MESSAGE + "\"}").getBytes(StandardCharsets.UTF_8));
    }
}
