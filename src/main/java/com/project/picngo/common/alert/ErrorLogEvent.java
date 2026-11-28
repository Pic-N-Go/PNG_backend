package com.project.picngo.common.alert;

/**
 * 디스코드로 알릴 ERROR 로그 한 건.
 *
 * @param loggerName      로그를 찍은 클래스
 * @param messageTemplate 값이 채워지기 전 문구 (예: "유저 {} 의 출사알림 체크 중 오류 발생")
 * @param message         값이 채워진 문구
 * @param throwable       함께 찍힌 예외 (없으면 null)
 * @param alertKey        같은 문구를 나눠 묶을 키 (없으면 null)
 * @param httpMethod      요청 중에 난 에러면 HTTP 메서드 (없으면 null)
 * @param httpPath        요청 중에 난 에러면 실제 경로 (예: /courses/12, 없으면 null)
 * @param httpRoute       요청 중에 난 에러면 경로 틀 (예: /courses/{courseId}, 없으면 null)
 */
public record ErrorLogEvent(
        String loggerName,
        String messageTemplate,
        String message,
        Throwable throwable,
        String alertKey,
        String httpMethod,
        String httpPath,
        String httpRoute
) {
}
