package com.project.picngo.common.exception;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 지원하지 않는 HTTP 메서드로 부르면 500이 아니라 405로 응답하는지 고정한다.
 *
 * <p>매핑이 빠지면 {@code @ExceptionHandler(Exception.class)}로 떨어져 500이 되고,
 * 클라이언트 실수가 ERROR 로그와 디스코드 장애 알림으로 올라간다(#158).
 */
class MethodNotAllowedResponseTest {

    private final MockMvc mockMvc = MockMvcBuilders
            .standaloneSetup(new PostOnlyController())
            .setControllerAdvice(new GlobalExceptionHandler())
            .build();

    @Test
    @DisplayName("POST 전용 경로를 GET으로 부르면 405로 응답한다")
    void unsupportedMethodBecomesMethodNotAllowed() throws Exception {
        mockMvc.perform(get("/post-only"))
                .andExpect(status().isMethodNotAllowed())
                .andExpect(jsonPath("$.status").value(405))
                .andExpect(jsonPath("$.code").value("METHOD_NOT_ALLOWED"));
    }

    @RestController
    static class PostOnlyController {
        @PostMapping("/post-only")
        String postOnly() {
            return "ok";
        }
    }
}
