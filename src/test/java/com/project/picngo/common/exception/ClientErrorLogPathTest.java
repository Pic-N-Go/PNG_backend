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
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 4xx WARN 로그에 요청 메서드와 경로가 남는지 고정한다.
 *
 * <p>옛 관리자 앱이 지워진 {@code POST /admin/contests/theme-image}를 불러 405가 났는데,
 * 로그에 메서드만 있고 경로가 없어 어느 API인지 찾는 데 오래 걸렸다.
 */
class ClientErrorLogPathTest {

    private final MockMvc mockMvc = MockMvcBuilders
            .standaloneSetup(new ContestLikeController())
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
    @DisplayName("405 로그에 요청 메서드와 경로, 지원 메서드가 남는다")
    void methodNotAllowedLogHasPath() throws Exception {
        mockMvc.perform(post("/admin/contests/theme-image")).andExpect(status().isMethodNotAllowed());

        assertThat(warnMessages())
                .anySatisfy(message -> assertThat(message)
                        .contains("POST /admin/contests/theme-image")
                        .contains("PATCH"));
    }

    @Test
    @DisplayName("400(파라미터 형식 오류) 로그에도 요청 경로가 남는다")
    void badRequestLogHasPath() throws Exception {
        mockMvc.perform(get("/admin/contests/abc")).andExpect(status().isBadRequest());

        assertThat(warnMessages()).anySatisfy(message -> assertThat(message).contains("GET /admin/contests/abc"));
    }

    private java.util.List<String> warnMessages() {
        return appender.list.stream()
                .filter(event -> event.getLevel() == Level.WARN)
                .map(ILoggingEvent::getFormattedMessage)
                .toList();
    }

    @RestController
    static class ContestLikeController {
        @GetMapping("/admin/contests/{contestId}")
        String get(@PathVariable Long contestId) {
            return "ok";
        }

        @PatchMapping("/admin/contests/{contestId}")
        String patch(@PathVariable Long contestId) {
            return "ok";
        }
    }
}
