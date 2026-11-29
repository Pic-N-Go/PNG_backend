package com.project.picngo.common.alert;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.classic.spi.ThrowableProxy;
import ch.qos.logback.core.AppenderBase;

import java.util.Map;

/**
 * ERROR 로그가 찍히는 순간 디스코드 알림으로 넘기는 Logback 어펜더.
 *
 * <p>스케줄러·컨슈머는 대부분 예외를 안에서 잡고 log.error만 남긴다. 그래서 예외 처리기에 알림을 붙이는 것만으로는
 * 놓치는 곳이 많다. 대신 "최종 실패한 곳은 ERROR로 찍는다"는 규칙 하나로 모든 경로를 덮는다.
 * 중간 단계(재시도 중, 예외를 다시 던지는 곳)는 WARN으로 찍어 알림에서 빠지게 한다.
 *
 * <p>WARN도 넘기지만 한 줄씩 알리지는 않는다. 알리미가 같은 종류를 세다가 몰릴 때만 알린다.
 * 예외 처리기의 4xx 경고는 묶음 키(에러 코드 이름)가 실린 것만 넘긴다. 비밀번호 틀림·토큰 만료·지워진 글 조회 같은
 * 정상적인 사용자 상황은 예외 처리기가 키를 싣지 않는다(GlobalExceptionHandler.countsTowardSurge).
 */
public class ErrorLogAlertAppender extends AppenderBase<ILoggingEvent> {

    static final String APP_PACKAGE = "com.project.picngo.";
    // 알림 장치 자신의 로그는 다시 알림으로 보내지 않는다(무한 반복 방지).
    static final String ALERT_PACKAGE = "com.project.picngo.common.alert.";
    // 클라이언트 오류(4xx) 경고를 남기는 곳. 묶음 키가 실린 경고만 WARN 급증 집계에 넣는다.
    static final String CLIENT_ERROR_LOGGER = "com.project.picngo.common.exception.GlobalExceptionHandler";

    private final ServerErrorAlerter alerter;

    public ErrorLogAlertAppender(ServerErrorAlerter alerter) {
        this.alerter = alerter;
    }

    @Override
    protected void append(ILoggingEvent event) {
        boolean error = shouldAlert(event);
        boolean warn = !error && shouldCountWarn(event);
        if (!error && !warn) {
            return;
        }
        try {
            ErrorLogEvent errorLogEvent = toEvent(event);
            if (error) {
                alerter.alert(errorLogEvent);
            } else {
                alerter.warn(errorLogEvent);
            }
        } catch (Exception ignored) {
            // 로그를 찍다가 알림 때문에 예외가 나면 안 된다. 여기서 다시 로그를 찍으면 반복될 수 있어 조용히 넘긴다.
        }
    }

    private static ErrorLogEvent toEvent(ILoggingEvent event) {
        Map<String, String> mdc = mdcOf(event);
        return new ErrorLogEvent(
                event.getLoggerName(),
                event.getMessage(),
                event.getFormattedMessage(),
                throwableOf(event.getThrowableProxy()),
                mdc.get(AlertMdc.ALERT_KEY),
                mdc.get(AlertMdc.HTTP_METHOD),
                mdc.get(AlertMdc.HTTP_PATH),
                mdc.get(AlertMdc.HTTP_ROUTE)
        );
    }

    static boolean shouldCountWarn(ILoggingEvent event) {
        String loggerName = event.getLoggerName();
        return event.getLevel() == Level.WARN
                && loggerName != null
                && loggerName.startsWith(APP_PACKAGE)
                && !loggerName.startsWith(ALERT_PACKAGE)
                && (!loggerName.equals(CLIENT_ERROR_LOGGER) || mdcOf(event).get(AlertMdc.ALERT_KEY) != null);
    }

    static boolean shouldAlert(ILoggingEvent event) {
        String loggerName = event.getLoggerName();
        return event.getLevel() == Level.ERROR
                && loggerName != null
                && loggerName.startsWith(APP_PACKAGE)
                && !loggerName.startsWith(ALERT_PACKAGE);
    }

    // 요청 경로·묶음 키는 있으면 좋은 정보일 뿐이다. 못 읽어도 알림 자체는 보낸다.
    private static Map<String, String> mdcOf(ILoggingEvent event) {
        try {
            Map<String, String> mdc = event.getMDCPropertyMap();
            return mdc != null ? mdc : Map.of();
        } catch (RuntimeException e) {
            return Map.of();
        }
    }

    private static Throwable throwableOf(IThrowableProxy proxy) {
        return proxy instanceof ThrowableProxy throwableProxy ? throwableProxy.getThrowable() : null;
    }
}
