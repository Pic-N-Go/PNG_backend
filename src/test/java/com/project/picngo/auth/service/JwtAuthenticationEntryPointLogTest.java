package com.project.picngo.auth.service;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.project.picngo.common.alert.AlertMdc;
import com.project.picngo.common.exception.code.AuthErrorCode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import tools.jackson.databind.ObjectMapper;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * 토큰 401은 보안 필터에서 바로 응답해서 예외 처리기를 거치지 않는다. 그래서 따로 경고를 남겨야 알림 집계에 들어간다.
 * 위조·형식 오류만 남기고, 만료·없음은 정상이라 남기지 않는다.
 */
class JwtAuthenticationEntryPointLogTest {

    private final JwtAuthenticationEntryPoint entryPoint = new JwtAuthenticationEntryPoint(mock(ObjectMapper.class));
    private final Logger logger = (Logger) LoggerFactory.getLogger(JwtAuthenticationEntryPoint.class);
    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();

    @BeforeEach
    void setUp() {
        appender.start();
        logger.addAppender(appender);
    }

    @AfterEach
    void tearDown() {
        logger.detachAppender(appender);
        appender.stop();
    }

    @Test
    @DisplayName("위조·형식 오류 토큰은 요청 경로와 묶음 키를 실어 경고를 남긴다")
    void invalidTokenIsWarned() throws Exception {
        entryPoint.commence(request(AuthErrorCode.ACCESS_TOKEN_INVALID), new MockHttpServletResponse(), null);

        List<ILoggingEvent> warns = warns();
        assertThat(warns).hasSize(1);
        assertThat(warns.get(0).getFormattedMessage()).contains("GET /users/me");
        assertThat(warns.get(0).getMDCPropertyMap()).containsEntry(AlertMdc.ALERT_KEY, "ACCESS_TOKEN_INVALID");
    }

    @Test
    @DisplayName("만료·없음은 정상이라 경고를 남기지 않는다")
    void expiredOrMissingTokenIsNotWarned() throws Exception {
        entryPoint.commence(request(AuthErrorCode.ACCESS_TOKEN_EXPIRED), new MockHttpServletResponse(), null);
        entryPoint.commence(request(AuthErrorCode.ACCESS_TOKEN_REQUIRED), new MockHttpServletResponse(), null);
        entryPoint.commence(request(null), new MockHttpServletResponse(), null);

        assertThat(warns()).isEmpty();
    }

    private static MockHttpServletRequest request(AuthErrorCode code) {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/users/me");
        if (code != null) {
            request.setAttribute(JwtAuthenticationFilter.AUTH_ERROR_CODE_ATTRIBUTE, code);
        }
        return request;
    }

    private List<ILoggingEvent> warns() {
        return appender.list.stream().filter(event -> event.getLevel() == Level.WARN).toList();
    }
}
