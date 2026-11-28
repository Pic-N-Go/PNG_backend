package com.project.picngo.common.alert;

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
}
