package com.project.picngo.common.exception;

// Boot 4의 기본 JSON 매퍼는 Jackson 3(tools.jackson)이다. jackson 2 클래스로 잡으면 분기가 죽는다.
import tools.jackson.databind.exc.InvalidFormatException;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.support.MissingServletRequestPartException;
import org.springframework.dao.DataIntegrityViolationException;

import java.sql.SQLException;
import java.util.Set;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import org.springframework.orm.ObjectOptimisticLockingFailureException;

import com.project.picngo.common.alert.AlertMdc;
import com.project.picngo.common.exception.code.CommonErrorCode;
import com.project.picngo.common.exception.code.CourseErrorCode;

import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@RestControllerAdvice
public class GlobalExceptionHandler {

    @ExceptionHandler(CustomException.class)
    public ResponseEntity<ErrorResponse> handleCustomException(CustomException e, HttpServletRequest request) {
        BaseErrorCode errorCode = e.getErrorCode();

        // CustomException에는 스택트레이스를 남기지 않는다.
        // 이 예외는 우리가 원인을 알고 직접 던지는 것이라, 스택이 알려주는 "어디서 던졌나"를
        // 이미 에러코드와 메시지가 말해준다. 실제로 스택 96줄 중 우리 코드는 1~2줄이고
        // 나머지는 매 요청 동일한 Spring Security 필터 체인이다.
        // 외부 API 장애처럼 초당 수백 건이 쏟아지면 이 한 줄이 분당 수십 MB를 만든다
        // (부하테스트 실측: 예외 1건당 96줄·13KB, 50초에 약 59MB).
        //
        // 심각도는 상태코드로 구분한다. 5xx는 서버 문제이므로 ERROR,
        // 4xx는 정상적인 클라이언트 오류라 WARN이다.
        // 예상 못 한 예외(NPE 등)의 스택은 아래 handleException이 그대로 남긴다.
        //
        // 5xx ERROR 로그는 디스코드 알림으로 간다. 문구가 모든 에러 코드에서 같아서,
        // 에러 코드를 묶음 키로 함께 넘겨 IMAGE_UPLOAD_FAILED·WEATHER_API_ERROR 등이 따로 묶이게 한다.
        if (errorCode.getStatus().is5xxServerError()) {
            logWithRequest(request, errorCode.name(), () -> log.error("CustomException: {}", e.getMessage()));
        } else {
            warnClientError(request, countsTowardSurge(errorCode) ? errorCode.name() : null,
                    () -> log.warn("CustomException: {} [{}]", e.getMessage(), requestLine(request)));
        }

        return ResponseEntity
                .status(errorCode.getStatus())
                .body(ErrorResponse.of(errorCode));
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ErrorResponse> handleMethodArgumentNotValidException(MethodArgumentNotValidException e, HttpServletRequest request) {
        warnClientError(request, e.getClass().getSimpleName(), () -> log.warn(
                "요청 값 검증 실패: object={}, errorCount={} [{}]",
                e.getBindingResult().getObjectName(),
                e.getBindingResult().getErrorCount(),
                requestLine(request)
        ));

        String errorMessage = e.getBindingResult().getAllErrors().stream()
                .findFirst()
                .map(error -> error.getDefaultMessage())
                .orElse(CommonErrorCode.INVALID_INPUT_VALUE.getMessage());

        return ResponseEntity
                .status(CommonErrorCode.INVALID_INPUT_VALUE.getStatus())
                .body(ErrorResponse.of(CommonErrorCode.INVALID_INPUT_VALUE, errorMessage));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ErrorResponse> handleHttpMessageNotReadable(HttpMessageNotReadableException e, HttpServletRequest request) {
        warnClientError(request, e.getClass().getSimpleName(),
                () -> log.warn("HttpMessageNotReadableException: {} [{}]", e.getMessage(), requestLine(request)));
        String detail = (e.getCause() instanceof InvalidFormatException ife)
                ? "허용되지 않는 값: " + ife.getValue()
                : CommonErrorCode.INVALID_INPUT_VALUE.getMessage();
        return ResponseEntity
                .status(CommonErrorCode.INVALID_INPUT_VALUE.getStatus())
                .body(ErrorResponse.of(CommonErrorCode.INVALID_INPUT_VALUE, detail));
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<ErrorResponse> handleTypeMismatch(MethodArgumentTypeMismatchException e, HttpServletRequest request) {
        warnClientError(request, e.getClass().getSimpleName(),
                () -> log.warn("MethodArgumentTypeMismatchException: {} [{}]", e.getMessage(), requestLine(request)));
        String detail = "잘못된 파라미터 형식: " + e.getName();
        return ResponseEntity
                .status(CommonErrorCode.INVALID_INPUT_VALUE.getStatus())
                .body(ErrorResponse.of(CommonErrorCode.INVALID_INPUT_VALUE, detail));
    }

    @ExceptionHandler(MissingServletRequestParameterException.class)
    public ResponseEntity<ErrorResponse> handleMissingRequestParameter(MissingServletRequestParameterException e, HttpServletRequest request) {
        warnClientError(request, e.getClass().getSimpleName(),
                () -> log.warn("MissingServletRequestParameterException: {} [{}]", e.getMessage(), requestLine(request)));
        String detail = "필수 파라미터 누락: " + e.getParameterName();
        return ResponseEntity
                .status(CommonErrorCode.INVALID_INPUT_VALUE.getStatus())
                .body(ErrorResponse.of(CommonErrorCode.INVALID_INPUT_VALUE, detail));
    }

    // multipart 파트 이름이 틀리거나 빠지면 아래 Exception 핸들러에 걸려 500이 된다. 클라이언트 오류라 400으로 내린다.
    @ExceptionHandler(MissingServletRequestPartException.class)
    public ResponseEntity<ErrorResponse> handleMissingRequestPart(MissingServletRequestPartException e, HttpServletRequest request) {
        warnClientError(request, e.getClass().getSimpleName(),
                () -> log.warn("MissingServletRequestPartException: {} [{}]", e.getMessage(), requestLine(request)));
        String detail = "필수 파트 누락: " + e.getRequestPartName();
        return ResponseEntity
                .status(CommonErrorCode.INVALID_INPUT_VALUE.getStatus())
                .body(ErrorResponse.of(CommonErrorCode.INVALID_INPUT_VALUE, detail));
    }

    // 업로드 용량 초과도 클라이언트 오류다. 전역 Exception 핸들러에 걸리면 500이 된다.
    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ResponseEntity<ErrorResponse> handleMaxUploadSize(MaxUploadSizeExceededException e, HttpServletRequest request) {
        warnClientError(request, e.getClass().getSimpleName(),
                () -> log.warn("MaxUploadSizeExceededException: {} [{}]", e.getMessage(), requestLine(request)));
        return ResponseEntity
                .status(CommonErrorCode.INVALID_INPUT_VALUE.getStatus())
                .body(ErrorResponse.of(CommonErrorCode.INVALID_INPUT_VALUE, "업로드 용량이 허용 범위를 초과했습니다."));
    }

    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    public ResponseEntity<ErrorResponse> handleMediaType(HttpMediaTypeNotSupportedException e, HttpServletRequest request) {
        warnClientError(request, e.getClass().getSimpleName(),
                () -> log.warn("HttpMediaTypeNotSupportedException: {} [{}]", e.getMessage(), requestLine(request)));
        return ResponseEntity
                .status(CommonErrorCode.UNSUPPORTED_MEDIA_TYPE.getStatus())
                .body(ErrorResponse.of(CommonErrorCode.UNSUPPORTED_MEDIA_TYPE));
    }

    /** MySQL duplicate entry. 이 값만 사용자가 고쳐서 해결할 수 있는 오류다. */
    private static final int MYSQL_DUPLICATE_ENTRY = 1062;

    /**
     * 유니크 제약 위반. 닉네임처럼 "검사 후 저장" 구조인 값은 검사와 INSERT 사이에 다른 요청이
     * 같은 값을 넣으면 여기로 온다(동시 가입 경합). 전역 Exception 핸들러에 걸리면 500이 되는데,
     * 사용자 입장에서는 다른 값을 고르면 되는 400이다.
     *
     * 중복 키만 400으로 내린다. FK·NOT NULL 위반은 사용자가 고칠 수 없는 서버 버그인데,
     * 같이 400으로 삼키면 스택트레이스까지 사라져 조사할 단서가 없어진다.
     */
    @ExceptionHandler(DataIntegrityViolationException.class)
    public ResponseEntity<ErrorResponse> handleDataIntegrityViolation(DataIntegrityViolationException e, HttpServletRequest request) {
        Throwable cause = e.getMostSpecificCause();
        boolean duplicateEntry = cause instanceof SQLException sqlException
                && sqlException.getErrorCode() == MYSQL_DUPLICATE_ENTRY;
        if (!duplicateEntry) {
            // 서버 버그이므로 디스코드 알림 대상이기도 하다.
            return handleException(e, request);
        }

        // 메시지는 찍지 않는다 — MySQL 1062 메시지에는 충돌한 값이 그대로 들어 있어
        // (Duplicate entry 'a@b.com' for key ...) 이메일 같은 개인정보가 로그에 남는다.
        warnClientError(request, "DUPLICATE_ENTRY",
                () -> log.warn("DataIntegrityViolationException(duplicate): errorCode={} [{}]", MYSQL_DUPLICATE_ENTRY, requestLine(request)));
        return ResponseEntity
                .status(CommonErrorCode.INVALID_INPUT_VALUE.getStatus())
                .body(ErrorResponse.of(CommonErrorCode.INVALID_INPUT_VALUE, "이미 사용 중인 값입니다. 다시 시도해 주세요."));
    }

    /**
     * 낙관적 락 충돌(같은 코스를 거의 동시에 두 번 저장).
     *
     * <p>이 예외는 커밋 시점에 터지므로 서비스 메서드 안에서는 잡을 수 없다.
     * 여기서 받지 않으면 아래 Exception 핸들러로 떨어져 500이 나가는데,
     * 서버가 고장난 게 아니라 요청이 낡은 것이므로 409가 맞다.
     *
     * <p>스택트레이스는 남기지 않는다. 원인과 대응이 명확한 예외이고, 저장 버튼을
     * 연타하면 짧은 시간에 반복해서 발생할 수 있어 로그만 비대해진다.
     */
    @ExceptionHandler(ObjectOptimisticLockingFailureException.class)
    public ResponseEntity<ErrorResponse> handleOptimisticLock(ObjectOptimisticLockingFailureException e, HttpServletRequest request) {
        warnClientError(request, CourseErrorCode.COURSE_MODIFIED_CONCURRENTLY.name(),
                () -> log.warn("낙관적 락 충돌 - 동시 저장으로 요청을 거부했다: {} [{}]", e.getMessage(), requestLine(request)));
        return ResponseEntity
                .status(CourseErrorCode.COURSE_MODIFIED_CONCURRENTLY.getStatus())
                .body(ErrorResponse.of(CourseErrorCode.COURSE_MODIFIED_CONCURRENTLY));
    }

    /**
     * 매핑된 컨트롤러가 없는 경로. 전역 Exception 핸들러에 걸리면 500이 나가는데,
     * 서버가 고장난 게 아니라 클라이언트가 없는 주소를 부른 것이므로 404가 맞다.
     * (프론트에서 오타 URL을 서버 장애로 오인하던 문제)
     *
     * 스택트레이스는 남기지 않는다 - 스캐너·크롤러가 없는 경로를 계속 두드리면 로그만 비대해진다.
     */
    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<ErrorResponse> handleNoResourceFound(NoResourceFoundException e, HttpServletRequest request) {
        log.warn("NoResourceFoundException: [{}]", requestLine(request));
        return ResponseEntity
                .status(CommonErrorCode.ENDPOINT_NOT_FOUND.getStatus())
                .body(ErrorResponse.of(CommonErrorCode.ENDPOINT_NOT_FOUND));
    }

    /**
     * 경로는 있지만 메서드가 다른 요청(POST 전용 경로에 GET 등). 전역 Exception 핸들러에 걸리면
     * 500과 장애 알림이 나가는데, 클라이언트가 메서드를 잘못 고른 것이므로 405가 맞다.
     *
     * 스택트레이스는 남기지 않는다 - 404와 같은 이유다.
     */
    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<ErrorResponse> handleMethodNotSupported(HttpRequestMethodNotSupportedException e, HttpServletRequest request) {
        warnClientError(request, CommonErrorCode.METHOD_NOT_ALLOWED.name(),
                () -> log.warn("HttpRequestMethodNotSupportedException: 지원 메서드={} [{}]", e.getSupportedHttpMethods(), requestLine(request)));
        return ResponseEntity
                .status(CommonErrorCode.METHOD_NOT_ALLOWED.getStatus())
                .body(ErrorResponse.of(CommonErrorCode.METHOD_NOT_ALLOWED));
    }

    /**
     * 응답을 쓰는 도중 클라이언트가 연결을 끊은 경우(모니터링 수집기의 타임아웃 등).
     * 서버 장애가 아니므로 ERROR 알림으로 올리지 않는다.
     *
     * <p>연결이 이미 끊겨 응답 본문을 쓸 수 없으므로 아무것도 반환하지 않는다.
     */
    @ExceptionHandler(AsyncRequestNotUsableException.class)
    public void handleClientDisconnected(AsyncRequestNotUsableException e, HttpServletRequest request) {
        log.warn("클라이언트 연결 끊김으로 응답을 쓰지 못했다: {} [{}]", e.getClass().getSimpleName(), requestLine(request));
    }

    // 예상하지 못한 예외(NPE, 쿼리 오류 등). ERROR 로그가 디스코드 알림으로 간다.
    // 예외 종류와 코드 위치로 묶이므로 묶음 키는 넘기지 않는다.
    @ExceptionHandler(Exception.class)
    public ResponseEntity<ErrorResponse> handleException(Exception e, HttpServletRequest request) {
        logWithRequest(request, null, () -> log.error("Exception: {}", e.getMessage(), e));
        return ResponseEntity
                .status(CommonErrorCode.INTERNAL_SERVER_ERROR.getStatus())
                .body(ErrorResponse.of(CommonErrorCode.INTERNAL_SERVER_ERROR));
    }

    // 4xx WARN 로그에 붙이는 "메서드 경로". 어느 API에서 났는지 모르면 원인을 찾을 수 없다
    // (예: 지워진 주소를 옛 앱이 불러 405가 났는데 경로가 없어 추적이 늦었다).
    // 쿼리 문자열은 넣지 않는다 - 토큰 같은 값이 섞일 수 있다.
    static String requestLine(HttpServletRequest request) {
        return request == null ? "-" : request.getMethod() + " " + request.getRequestURI();
    }

    // 디스코드 알림(ErrorLogAlertAppender)이 요청 경로와 묶음 키를 메시지에 쓸 수 있도록 MDC에 잠시 싣는다.
    private static void logWithRequest(HttpServletRequest request, String alertKey, Runnable logging) {
        AlertMdc.runWithRequest(request, alertKey, logging);
    }

    /*
     * 4xx 경고와 경고 급증 알림
     *
     * 앱 전용 서비스라 요청은 거의 우리 앱이 보낸다. 그래서 4xx가 몰리면 앱이나 서버 쪽 문제일 가능성이 크다
     * (예: 옛 관리자 앱이 지워진 API를 불러 405가 계속 났지만 알림이 없었다).
     * 4xx 경고에 묶음 키(에러 코드 이름)를 실으면, 같은 키가 10분에 5번 쌓일 때 디스코드로 "경고 급증"이 간다.
     * 정상적인 사용자 상황(비밀번호 틀림, 토큰 만료, 지워진 글 조회 등)은 키를 싣지 않아 세지 않는다.
     */

    // 세지 않는 4xx: 사용자의 정상적인 상황이라 몰려도 장애가 아니다.
    private static final Set<String> NORMAL_CLIENT_ERRORS = Set.of(
            "INVALID_LOGIN", "INVALID_CURRENT_PASSWORD",   // 비밀번호 틀림
            "ACCOUNT_WITHDRAWN", "RESTORE_PERIOD_EXPIRED"  // 탈퇴 계정 로그인, 복구 기간 지남
    );
    // 401 중 세는 것: 토큰 위조·형식 오류(서버 키가 바뀌었거나 공격). 만료·로그인 필요는 정상이다.
    private static final Set<String> SUSPICIOUS_UNAUTHORIZED = Set.of("ACCESS_TOKEN_INVALID", "APPLE_IDENTITY_TOKEN_INVALID");

    /** 이 4xx를 경고 급증 집계에 넣을지. 404는 지워진 글 조회처럼 정상이거나 봇이 없는 주소를 찔러 보는 것이라 뺀다. */
    static boolean countsTowardSurge(BaseErrorCode errorCode) {
        int status = errorCode.getStatus().value();
        if (status == 404) {
            return false;
        }
        if (status == 401) {
            return SUSPICIOUS_UNAUTHORIZED.contains(errorCode.name());
        }
        return !NORMAL_CLIENT_ERRORS.contains(errorCode.name());
    }

    // 4xx 경고를 찍는다. groupKey가 있으면 경고 급증 집계에 들어가고, null이면 로그만 남는다.
    private static void warnClientError(HttpServletRequest request, String groupKey, Runnable logging) {
        AlertMdc.runWithRequest(request, groupKey, logging);
    }
}
