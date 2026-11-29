package com.project.picngo.common.alert;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.LoggingEvent;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

@ExtendWith(MockitoExtension.class)
class ErrorLogAlertAppenderTest {

    private final LoggerContext context = new LoggerContext();

    @Mock
    private ServerErrorAlerter alerter;

    @Test
    @DisplayName("우리 코드의 ERROR 로그는 알림으로 넘긴다 (예외·요청 정보 포함)")
    void forwardsAppErrorLog() {
        ErrorLogAlertAppender appender = new ErrorLogAlertAppender(alerter);
        IllegalStateException e = new IllegalStateException("boom");
        LoggingEvent event = event("com.project.picngo.course.service.CourseService", Level.ERROR, "코스 {} 실패", e, 12L);
        event.setMDCPropertyMap(Map.of(
                AlertMdc.ALERT_KEY, "IMAGE_UPLOAD_FAILED",
                AlertMdc.HTTP_METHOD, "PATCH",
                AlertMdc.HTTP_PATH, "/courses/12",
                AlertMdc.HTTP_ROUTE, "/courses/{courseId}"));
        ArgumentCaptor<ErrorLogEvent> captor = ArgumentCaptor.forClass(ErrorLogEvent.class);

        appender.doAppend(started(appender, event));

        verify(alerter).alert(captor.capture());
        ErrorLogEvent forwarded = captor.getValue();
        assertThat(forwarded.messageTemplate()).isEqualTo("코스 {} 실패");
        assertThat(forwarded.message()).isEqualTo("코스 12 실패");
        assertThat(forwarded.throwable()).isSameAs(e);
        assertThat(forwarded.alertKey()).isEqualTo("IMAGE_UPLOAD_FAILED");
        assertThat(forwarded.httpMethod()).isEqualTo("PATCH");
        assertThat(forwarded.httpPath()).isEqualTo("/courses/12");
        assertThat(forwarded.httpRoute()).isEqualTo("/courses/{courseId}");
    }

    @Test
    @DisplayName("우리 코드의 WARN은 바로 알리지 않고 급증 집계(warn)로만 넘긴다")
    void forwardsWarnToSurgeCounter() {
        ErrorLogAlertAppender appender = new ErrorLogAlertAppender(alerter);

        appender.doAppend(started(appender, event("com.project.picngo.external.TourApiClient", Level.WARN, "재시도", null)));

        verify(alerter).warn(any(ErrorLogEvent.class));
        verify(alerter, never()).alert(any(ErrorLogEvent.class));
    }

    @Test
    @DisplayName("4xx 경고(예외 처리기)와 INFO 이하는 집계하지 않는다")
    void ignoresClientErrorWarnAndInfo() {
        ErrorLogAlertAppender appender = new ErrorLogAlertAppender(alerter);

        appender.doAppend(started(appender, event(ErrorLogAlertAppender.CLIENT_ERROR_LOGGER, Level.WARN, "CustomException: {}", null, "x")));
        appender.doAppend(started(appender, event("com.project.picngo.external.TourApiClient", Level.INFO, "조회", null)));

        verifyNoInteractions(alerter);
    }

    @Test
    @DisplayName("예외 처리기의 4xx 경고는 묶음 키가 실린 것만 급증 집계로 넘긴다")
    void forwardsClientErrorWarnOnlyWithAlertKey() {
        ErrorLogAlertAppender appender = new ErrorLogAlertAppender(alerter);
        LoggingEvent counted = event(ErrorLogAlertAppender.CLIENT_ERROR_LOGGER, Level.WARN, "CustomException: {}", null, "x");
        counted.setMDCPropertyMap(Map.of(AlertMdc.ALERT_KEY, "METHOD_NOT_ALLOWED"));

        appender.doAppend(started(appender, counted));

        verify(alerter).warn(any());
    }

    @Test
    @DisplayName("라이브러리 로그는 알리지 않는다")
    void ignoresLibraryLogs() {
        ErrorLogAlertAppender appender = new ErrorLogAlertAppender(alerter);

        appender.doAppend(started(appender, event("org.hibernate.engine.jdbc.spi.SqlExceptionHelper", Level.ERROR, "x", null)));

        verifyNoInteractions(alerter);
    }

    @Test
    @DisplayName("알림 장치 자신의 로그는 다시 알리지 않는다 (무한 반복 방지)")
    void ignoresAlertPackage() {
        ErrorLogAlertAppender appender = new ErrorLogAlertAppender(alerter);

        appender.doAppend(started(appender, event("com.project.picngo.common.alert.ServerErrorAlerter", Level.ERROR, "x", null)));

        verifyNoInteractions(alerter);
    }

    @Test
    @DisplayName("알림 쪽에서 예외가 나도 로그를 찍는 쪽으로 번지지 않는다")
    void alerterFailureDoesNotPropagate() {
        ErrorLogAlertAppender appender = new ErrorLogAlertAppender(alerter);
        doThrow(new IllegalStateException("alert broken")).when(alerter).alert(any());

        assertThatCode(() -> appender.doAppend(started(appender,
                event("com.project.picngo.user.service.UserPurgeScheduler", Level.ERROR, "x", null))))
                .doesNotThrowAnyException();
    }

    private LoggingEvent started(ErrorLogAlertAppender appender, LoggingEvent event) {
        appender.setContext(context);
        appender.start();
        return event;
    }

    private LoggingEvent event(String loggerName, Level level, String template, Throwable throwable, Object... args) {
        Logger logger = context.getLogger(loggerName);
        return new LoggingEvent(Logger.class.getName(), logger, level, template, throwable, args);
    }
}
