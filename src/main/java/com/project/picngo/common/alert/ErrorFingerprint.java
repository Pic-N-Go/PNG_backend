package com.project.picngo.common.alert;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

/**
 * 에러의 "지문". 같은 원인으로 반복되는 에러를 하나로 묶기 위해 쓴다.
 *
 * <p>무엇으로 묶을지는 로그에 담긴 정보에 따라 다르다.
 * <ul>
 *   <li>묶음 키가 있으면: 로그를 찍은 클래스 + 키 (예: 에러 코드별로 따로 묶기)</li>
 *   <li>예외가 있으면: 예외 종류 + 근본 원인 종류 + 우리 코드에서 처음 만나는 위치</li>
 *   <li>둘 다 없으면: 로그를 찍은 클래스 + 값이 채워지기 전 문구</li>
 * </ul>
 * 값이 채워진 메시지는 넣지 않는다 - ID·입력값이 섞여 같은 버그가 다른 지문이 되기 때문이다.
 */
public record ErrorFingerprint(
        String hash,
        String title,
        String rootCauseType,
        String location,
        List<String> appFrames
) {

    static final String APP_PACKAGE = "com.project.picngo.";
    static final String UNKNOWN_LOCATION = "(우리 코드 밖에서 발생)";
    private static final int MAX_APP_FRAMES = 5;
    private static final int MAX_CAUSE_DEPTH = 20;

    public static ErrorFingerprint from(ErrorLogEvent event) {
        String loggerClass = simpleName(event.loggerName());
        Throwable throwable = event.throwable();
        String alertKey = event.alertKey();

        if (throwable != null) {
            ErrorFingerprint byThrowable = of(throwable);
            if (alertKey == null) {
                return byThrowable;
            }
            return new ErrorFingerprint(hash(event.loggerName() + "|" + alertKey), alertKey,
                    byThrowable.rootCauseType(), byThrowable.location(), byThrowable.appFrames());
        }

        String groupBy = alertKey != null ? alertKey : event.messageTemplate();
        String title = alertKey != null ? alertKey : loggerClass;
        return new ErrorFingerprint(hash(event.loggerName() + "|" + groupBy), title, null, loggerClass, List.of());
    }

    public static ErrorFingerprint of(Throwable e) {
        Throwable root = rootCause(e);
        // 근본 원인 쪽 스택이 실제로 터진 곳을 더 잘 가리킨다. 거기에 우리 코드가 없으면 바깥 예외에서 찾는다.
        List<String> frames = appFrames(root);
        if (frames.isEmpty()) {
            frames = appFrames(e);
        }
        String location = frames.isEmpty() ? UNKNOWN_LOCATION : frames.get(0);
        String hash = hash(e.getClass().getName() + "|" + root.getClass().getName() + "|" + location);
        return new ErrorFingerprint(hash, e.getClass().getSimpleName(), root.getClass().getSimpleName(), location, frames);
    }

    static Throwable rootCause(Throwable e) {
        Throwable current = e;
        // 원인 체인이 서로를 가리키는 경우(순환)에도 멈추도록 깊이를 제한한다.
        for (int depth = 0; depth < MAX_CAUSE_DEPTH && current.getCause() != null && current.getCause() != current; depth++) {
            current = current.getCause();
        }
        return current;
    }

    private static List<String> appFrames(Throwable e) {
        List<String> frames = new ArrayList<>();
        for (StackTraceElement element : e.getStackTrace()) {
            if (element.getClassName().startsWith(APP_PACKAGE)) {
                frames.add(format(element));
                if (frames.size() == MAX_APP_FRAMES) {
                    break;
                }
            }
        }
        return frames;
    }

    private static String format(StackTraceElement element) {
        return simpleName(element.getClassName()) + "." + element.getMethodName() + ":" + element.getLineNumber();
    }

    private static String simpleName(String className) {
        if (className == null) {
            return "(알 수 없음)";
        }
        // 스프링 프록시(CourseService$$SpringCGLIB$$0)는 원래 클래스 이름으로 묶는다.
        int proxy = className.indexOf("$$");
        String name = proxy > 0 ? className.substring(0, proxy) : className;
        return name.substring(name.lastIndexOf('.') + 1);
    }

    private static String hash(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest).substring(0, 12);
        } catch (NoSuchAlgorithmException e) {
            // 모든 JVM이 SHA-256을 제공해야 하므로 여기 올 일은 없다.
            throw new IllegalStateException(e);
        }
    }
}
