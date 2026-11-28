package com.project.picngo.common.alert;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

class ErrorLogAlertRegistrarTest {

    private final Logger root = ((LoggerContext) LoggerFactory.getILoggerFactory()).getLogger(Logger.ROOT_LOGGER_NAME);
    private ErrorLogAlertRegistrar registrar;

    @AfterEach
    void tearDown() throws Exception {
        if (registrar != null) {
            registrar.destroy();
        }
    }

    @Test
    @DisplayName("웹훅이 있으면 앱 기동 후 루트 로거에 붙어 ERROR 로그를 알림으로 넘기고, 종료 시 떨어진다")
    void attachesWhenEnabled() throws Exception {
        ServerErrorAlerter alerter = mock(ServerErrorAlerter.class);
        given(alerter.isEnabled()).willReturn(true);
        registrar = new ErrorLogAlertRegistrar(alerter);

        registrar.onApplicationEvent(mock(ApplicationReadyEvent.class));
        LoggerFactory.getLogger("com.project.picngo.sample.SampleScheduler").error("스케줄러 실패");

        assertThat(root.getAppender(ErrorLogAlertRegistrar.APPENDER_NAME)).isNotNull();
        verify(alerter).alert(any(ErrorLogEvent.class));

        registrar.destroy();
        assertThat(root.getAppender(ErrorLogAlertRegistrar.APPENDER_NAME)).isNull();
    }

    @Test
    @DisplayName("웹훅이 없으면(로컬·테스트) 아무것도 붙이지 않는다")
    void doesNothingWhenDisabled() {
        ServerErrorAlerter alerter = mock(ServerErrorAlerter.class);
        given(alerter.isEnabled()).willReturn(false);
        registrar = new ErrorLogAlertRegistrar(alerter);

        registrar.onApplicationEvent(mock(ApplicationReadyEvent.class));
        LoggerFactory.getLogger("com.project.picngo.sample.SampleScheduler").error("스케줄러 실패");

        assertThat(root.getAppender(ErrorLogAlertRegistrar.APPENDER_NAME)).isNull();
        verify(alerter, never()).alert(any());
    }
}
