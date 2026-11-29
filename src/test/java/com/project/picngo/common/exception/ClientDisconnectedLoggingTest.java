package com.project.picngo.common.exception;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;

import java.io.IOException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * 응답을 쓰는 도중 클라이언트가 연결을 끊으면 AsyncRequestNotUsableException이 난다.
 * 서버 장애가 아니므로 ERROR(디스코드 알림)로 올리지 않는지 고정한다(#162).
 */
class ClientDisconnectedLoggingTest {

    private final MockMvc mockMvc = MockMvcBuilders
            .standaloneSetup(new DisconnectingController())
            .setControllerAdvice(new GlobalExceptionHandler())
            .build();

    private final Logger handlerLogger = (Logger) LoggerFactory.getLogger(GlobalExceptionHandler.class);
    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();

    @BeforeEach
    void setUp() {
        appender.start();
        handlerLogger.addAppender(appender);
    }

    @AfterEach
    void tearDown() {
        handlerLogger.detachAppender(appender);
        appender.stop();
    }

    @Test
    @DisplayName("클라이언트가 연결을 끊은 예외는 ERROR 로그를 남기지 않는다")
    void clientDisconnectIsNotError() throws Exception {
        mockMvc.perform(get("/disconnect"));

        assertThat(appender.list)
                .extracting(ILoggingEvent::getLevel)
                .doesNotContain(Level.ERROR);
    }

    @RestController
    static class DisconnectingController {
        @GetMapping("/disconnect")
        String disconnect() throws AsyncRequestNotUsableException {
            throw new AsyncRequestNotUsableException("ServletOutputStream failed to write", new IOException("Broken pipe"));
        }
    }
}
