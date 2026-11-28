package com.project.picngo.common.alert;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.ILoggerFactory;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.stereotype.Component;

/**
 * 앱이 다 뜬 뒤 ERROR 로그 알림 어펜더를 루트 로거에 붙인다.
 * 웹훅이 없으면(로컬·테스트) 붙이지 않아 로그 경로에 아무 영향이 없다.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ErrorLogAlertRegistrar implements ApplicationListener<ApplicationReadyEvent>, DisposableBean {

    static final String APPENDER_NAME = "DISCORD_ERROR_ALERT";

    private final ServerErrorAlerter alerter;
    private ErrorLogAlertAppender appender;

    @Override
    public synchronized void onApplicationEvent(ApplicationReadyEvent event) {
        if (!alerter.isEnabled() || appender != null) {
            return;
        }
        ILoggerFactory factory = LoggerFactory.getILoggerFactory();
        if (!(factory instanceof LoggerContext context)) {
            log.warn("Logback이 아니어서 ERROR 로그 알림을 붙이지 않습니다 ({})", factory.getClass().getSimpleName());
            return;
        }
        ErrorLogAlertAppender created = new ErrorLogAlertAppender(alerter);
        created.setContext(context);
        created.setName(APPENDER_NAME);
        created.start();
        context.getLogger(Logger.ROOT_LOGGER_NAME).addAppender(created);
        appender = created;
        log.info("ERROR 로그 디스코드 알림을 켰습니다");
    }

    @Override
    public synchronized void destroy() {
        if (appender == null) {
            return;
        }
        if (LoggerFactory.getILoggerFactory() instanceof LoggerContext context) {
            context.getLogger(Logger.ROOT_LOGGER_NAME).detachAppender(appender);
        }
        appender.stop();
        appender = null;
    }
}
