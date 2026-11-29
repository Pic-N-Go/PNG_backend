package com.project.picngo.common.alert;

import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.MDC;
import org.springframework.web.servlet.HandlerMapping;

/**
 * ERROR 로그에 알림용 정보를 함께 실어 보내는 MDC 키.
 * 로그를 찍는 쪽이 잠시 넣어두면, ErrorLogAlertAppender가 꺼내서 디스코드 메시지에 쓴다.
 */
public final class AlertMdc {

    /** 같은 문구의 로그를 서로 다른 에러로 나눠 묶을 때 쓰는 키 (예: 에러 코드 이름). */
    public static final String ALERT_KEY = "alert.key";
    public static final String HTTP_METHOD = "http.method";
    public static final String HTTP_PATH = "http.path";
    /** 값이 채워지기 전 경로 틀 (예: /courses/{courseId}). 공개 저장소 이슈에는 실제 경로 대신 이것을 쓴다. */
    public static final String HTTP_ROUTE = "http.route";

    private AlertMdc() {
    }

    /**
     * 로그를 찍는 동안만 요청 정보와 묶음 키를 MDC에 넣어둔다. 알림이 메시지에 요청 경로를 쓸 수 있게 하기 위해서다.
     * 요청이 없으면(단위 테스트 등) 그냥 찍는다.
     *
     * @param alertKey 같은 문구의 로그를 나눠 묶을 키. 4xx 경고는 이 키가 있을 때만 경고 급증 집계에 들어간다.
     */
    public static void runWithRequest(HttpServletRequest request, String alertKey, Runnable logging) {
        if (request == null) {
            logging.run();
            return;
        }
        try {
            MDC.put(HTTP_METHOD, request.getMethod());
            MDC.put(HTTP_PATH, request.getRequestURI());
            // 경로 틀(/courses/{courseId})은 컨트롤러 매핑이 끝난 요청에만 있다. 공개 이슈에는 실제 경로 대신 이것을 쓴다.
            if (request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE) instanceof String route) {
                MDC.put(HTTP_ROUTE, route);
            }
            if (alertKey != null) {
                MDC.put(ALERT_KEY, alertKey);
            }
            logging.run();
        } finally {
            MDC.remove(HTTP_METHOD);
            MDC.remove(HTTP_PATH);
            MDC.remove(HTTP_ROUTE);
            MDC.remove(ALERT_KEY);
        }
    }
}
