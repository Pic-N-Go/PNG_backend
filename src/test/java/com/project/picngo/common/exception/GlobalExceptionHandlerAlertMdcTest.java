package com.project.picngo.common.exception;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import com.project.picngo.common.alert.AlertMdc;
import com.project.picngo.common.exception.code.CommonErrorCode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.servlet.HandlerMapping;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 디스코드 알림이 요청 경로·에러 코드를 쓸 수 있도록, 500 로그를 찍는 순간 MDC에 값이 들어가고
 * 찍은 뒤에는 지워지는지 확인한다.
 */
class GlobalExceptionHandlerAlertMdcTest {

    private final GlobalExceptionHandler handler = new GlobalExceptionHandler();
    private final Logger handlerLogger = (Logger) LoggerFactory.getLogger(GlobalExceptionHandler.class);
    private final MdcCapturingAppender appender = new MdcCapturingAppender();

    @BeforeEach
    void setUp() {
        appender.setContext(handlerLogger.getLoggerContext());
        appender.start();
        handlerLogger.addAppender(appender);
    }

    @AfterEach
    void tearDown() {
        handlerLogger.detachAppender(appender);
        appender.stop();
    }

    @Test
    @DisplayName("5xx CustomException은 에러 코드를 묶음 키로, 요청 경로와 함께 남긴다")
    void customException5xxCarriesAlertKey() {
        handler.handleCustomException(new CustomException(CommonErrorCode.INTERNAL_SERVER_ERROR), request("POST", "/images"));

        Map<String, String> mdc = appender.lastErrorMdc();
        assertThat(mdc).containsEntry(AlertMdc.ALERT_KEY, "INTERNAL_SERVER_ERROR")
                .containsEntry(AlertMdc.HTTP_METHOD, "POST")
                .containsEntry(AlertMdc.HTTP_PATH, "/images");
        assertThat(MDC.get(AlertMdc.ALERT_KEY)).isNull();
        assertThat(MDC.get(AlertMdc.HTTP_PATH)).isNull();
    }

    @Test
    @DisplayName("예상 못 한 예외는 묶음 키 없이 요청 경로만 남긴다")
    void unexpectedExceptionCarriesRequestOnly() {
        handler.handleException(new IllegalStateException("boom"), request("PATCH", "/courses/12"));

        Map<String, String> mdc = appender.lastErrorMdc();
        assertThat(mdc).doesNotContainKey(AlertMdc.ALERT_KEY)
                .containsEntry(AlertMdc.HTTP_METHOD, "PATCH")
                .containsEntry(AlertMdc.HTTP_PATH, "/courses/12");
        assertThat(MDC.get(AlertMdc.HTTP_METHOD)).isNull();
    }

    @Test
    @DisplayName("컨트롤러 매핑이 끝난 요청이면 경로 틀(/courses/{courseId})도 함께 남기고, 찍은 뒤 지운다")
    void carriesRouteTemplate() {
        MockHttpServletRequest request = request("PATCH", "/courses/12");
        request.setAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, "/courses/{courseId}");

        handler.handleException(new IllegalStateException("boom"), request);

        assertThat(appender.lastErrorMdc()).containsEntry(AlertMdc.HTTP_ROUTE, "/courses/{courseId}");
        assertThat(MDC.get(AlertMdc.HTTP_ROUTE)).isNull();
    }

    private static MockHttpServletRequest request(String method, String path) {
        return new MockHttpServletRequest(method, path);
    }

    // 로그가 찍히는 순간의 MDC를 복사해 둔다 (찍은 뒤에는 핸들러가 지우므로).
    private static class MdcCapturingAppender extends AppenderBase<ILoggingEvent> {
        private final List<Map<String, String>> errorMdcs = new ArrayList<>();

        @Override
        protected void append(ILoggingEvent event) {
            if (event.getLevel() == ch.qos.logback.classic.Level.ERROR) {
                errorMdcs.add(Map.copyOf(event.getMDCPropertyMap()));
            }
        }

        Map<String, String> lastErrorMdc() {
            assertThat(errorMdcs).isNotEmpty();
            return errorMdcs.get(errorMdcs.size() - 1);
        }
    }
}
