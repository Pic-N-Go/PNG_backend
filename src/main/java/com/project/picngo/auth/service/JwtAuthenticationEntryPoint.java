package com.project.picngo.auth.service;

import com.project.picngo.common.alert.AlertMdc;
import com.project.picngo.common.exception.ErrorResponse;
import com.project.picngo.common.exception.code.AuthErrorCode;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

@Slf4j
@Component
@RequiredArgsConstructor
public class JwtAuthenticationEntryPoint implements AuthenticationEntryPoint {

    private final ObjectMapper objectMapper;

    @Override
    public void commence(HttpServletRequest request, HttpServletResponse response, AuthenticationException authException) throws IOException, ServletException {

        Object attribute = request.getAttribute(JwtAuthenticationFilter.AUTH_ERROR_CODE_ATTRIBUTE);

        AuthErrorCode errorCode = attribute instanceof AuthErrorCode code ? code : AuthErrorCode.LOGIN_REQUIRED;

        // 토큰 만료·없음은 정상이라 로그를 남기지 않는다. 위조·형식 오류는 서버 키가 바뀌었거나 공격일 수 있어
        // 경고를 남긴다. 10분에 5번 쌓이면 디스코드로 경고 급증 알림이 간다.
        if (errorCode == AuthErrorCode.ACCESS_TOKEN_INVALID) {
            AlertMdc.runWithRequest(request, errorCode.name(),
                    () -> log.warn("유효하지 않은 액세스 토큰 [{} {}]", request.getMethod(), request.getRequestURI()));
        }

        response.setStatus(errorCode.getStatus().value());

        response.setContentType(MediaType.APPLICATION_JSON_VALUE);

        response.setCharacterEncoding(StandardCharsets.UTF_8.name());

        objectMapper.writeValue(response.getOutputStream(), ErrorResponse.of(errorCode));
    }
}
