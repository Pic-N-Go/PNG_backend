package com.project.picngo.common.exception;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import com.project.picngo.common.alert.ErrorLogAlertAppender;
import com.project.picngo.common.alert.ErrorLogEvent;
import com.project.picngo.common.alert.ServerErrorAlerter;
import com.project.picngo.common.exception.code.AuthErrorCode;
import com.project.picngo.common.exception.code.CommunityErrorCode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 앱 전용 서비스라 요청은 거의 우리 앱이 보낸다. 그래서 4xx가 몰리면 앱이나 서버 쪽 문제일 가능성이 크다.
 * 예외 처리기의 4xx 경고도 경고 급증 집계(같은 종류 10분에 5번)에 넣되, 정상적인 사용자 상황은 뺀다.
 *
 * <p>계기: 옛 관리자 앱이 지워진 {@code POST /admin/contests/theme-image}를 계속 불러 405가 났는데 알림이 없었다.
 */
class ClientErrorSurgeAlertTest {

    private final MockMvc mockMvc = MockMvcBuilders
            .standaloneSetup(new SampleController())
            .setControllerAdvice(new GlobalExceptionHandler())
            .build();

    private final Logger handlerLogger = (Logger) LoggerFactory.getLogger(GlobalExceptionHandler.class);
    private final ServerErrorAlerter alerter = mock(ServerErrorAlerter.class);
    private final ErrorLogAlertAppender alertAppender = new ErrorLogAlertAppender(alerter);

    @BeforeEach
    void setUp() {
        alertAppender.setContext((LoggerContext) LoggerFactory.getILoggerFactory());
        alertAppender.start();
        handlerLogger.addAppender(alertAppender);
    }

    @AfterEach
    void tearDown() {
        handlerLogger.detachAppender(alertAppender);
        alertAppender.stop();
    }

    @Test
    @DisplayName("405는 경고 급증 집계로 넘긴다 — 에러 코드로 묶고 요청 경로를 싣는다")
    void methodNotAllowedIsCounted() throws Exception {
        mockMvc.perform(post("/admin/contests/theme-image")).andExpect(status().isMethodNotAllowed());

        ArgumentCaptor<ErrorLogEvent> captor = ArgumentCaptor.forClass(ErrorLogEvent.class);
        verify(alerter).warn(captor.capture());
        assertThat(captor.getValue().alertKey()).isEqualTo("METHOD_NOT_ALLOWED");
        assertThat(captor.getValue().httpPath()).isEqualTo("/admin/contests/theme-image");
    }

    @Test
    @DisplayName("권한 없음(403) 같은 앱 쪽 문제 4xx는 에러 코드별로 센다")
    void forbiddenIsCounted() throws Exception {
        mockMvc.perform(get("/posts/forbidden")).andExpect(status().isForbidden());

        ArgumentCaptor<ErrorLogEvent> captor = ArgumentCaptor.forClass(ErrorLogEvent.class);
        verify(alerter).warn(captor.capture());
        assertThat(captor.getValue().alertKey()).isEqualTo("POST_FORBIDDEN");
    }

    @Test
    @DisplayName("요청 값 검증 실패(400)도 센다")
    void typeMismatchIsCounted() throws Exception {
        mockMvc.perform(get("/admin/contests/abc")).andExpect(status().isBadRequest());

        verify(alerter).warn(org.mockito.ArgumentMatchers.any());
    }

    @Test
    @DisplayName("비밀번호 틀림(400)과 없는 글(404)은 정상적인 사용자 상황이라 세지 않는다")
    void normalClientErrorsAreNotCounted() throws Exception {
        mockMvc.perform(get("/login/wrong-password")).andExpect(status().isBadRequest());
        mockMvc.perform(get("/posts/missing")).andExpect(status().isNotFound());

        verify(alerter, never()).warn(org.mockito.ArgumentMatchers.any());
    }

    @Test
    @DisplayName("401은 토큰 위조·형식 오류만 센다")
    void unauthorizedCountsOnlyInvalidToken() {
        assertThat(GlobalExceptionHandler.countsTowardSurge(AuthErrorCode.ACCESS_TOKEN_INVALID)).isTrue();
        assertThat(GlobalExceptionHandler.countsTowardSurge(AuthErrorCode.APPLE_IDENTITY_TOKEN_INVALID)).isTrue();
        assertThat(GlobalExceptionHandler.countsTowardSurge(AuthErrorCode.ACCESS_TOKEN_EXPIRED)).isFalse();
        assertThat(GlobalExceptionHandler.countsTowardSurge(AuthErrorCode.LOGIN_REQUIRED)).isFalse();
        assertThat(GlobalExceptionHandler.countsTowardSurge(AuthErrorCode.INVALID_REFRESH_TOKEN)).isFalse();
    }

    @Test
    @DisplayName("탈퇴 계정 로그인(403)·복구 기간 지남(410)은 정상적인 사용자 상황이라 세지 않는다")
    void withdrawnAccountIsNotCounted() {
        assertThat(GlobalExceptionHandler.countsTowardSurge(AuthErrorCode.ACCOUNT_WITHDRAWN)).isFalse();
        assertThat(GlobalExceptionHandler.countsTowardSurge(AuthErrorCode.RESTORE_PERIOD_EXPIRED)).isFalse();
        assertThat(GlobalExceptionHandler.countsTowardSurge(AuthErrorCode.INVALID_CURRENT_PASSWORD)).isFalse();
    }

    @RestController
    static class SampleController {
        @GetMapping("/admin/contests/{contestId}")
        String get(@PathVariable Long contestId) {
            return "ok";
        }

        @PatchMapping("/admin/contests/{contestId}")
        String patch(@PathVariable Long contestId) {
            return "ok";
        }

        @GetMapping("/posts/forbidden")
        String forbidden() {
            throw new CustomException(CommunityErrorCode.POST_FORBIDDEN);
        }

        @GetMapping("/posts/missing")
        String missing() {
            throw new CustomException(CommunityErrorCode.POST_NOT_FOUND);
        }

        @GetMapping("/login/wrong-password")
        String wrongPassword() {
            throw new CustomException(AuthErrorCode.INVALID_LOGIN);
        }
    }
}
