package com.project.picngo.common.alert;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;

/**
 * 디스코드 알림에 붙일 "GitHub 이슈 만들기" 링크를 만든다.
 *
 * <p>링크를 누르면 제목·본문이 채워진 이슈 작성 화면이 열린다. 사람이 확인하고 제출해야 이슈가 생기므로,
 * 고칠 가치가 있는 에러만 이슈로 남는다(자동 생성으로 이슈가 쌓이는 것을 막는다).
 *
 * <p>저장소가 공개라서 본문에는 값을 넣지 않는다.
 * 예외 메시지와 값이 채워진 로그 문구 대신, 값이 채워지기 전 문구 틀과 경로 틀만 넣는다.
 *
 * <p>{@code ai-fix} 라벨도 미리 붙인다. 제출하면 로컬 AI 수정 작업이 가져간다.
 * 맡기기 싫으면 제출 화면에서 라벨을 빼면 된다. 쓰기 권한이 없는 사람에게는 GitHub이 라벨을 무시한다.
 */
final class GitHubIssueLink {

    private static final String TITLE_PREFIX = "[장애] ";
    static final String AI_FIX_LABEL = "ai-fix";

    private GitHubIssueLink() {
    }

    static String build(String repository, ErrorLogEvent event, ErrorFingerprint fingerprint,
                        String environment, Instant occurredAt) {
        String title = TITLE_PREFIX + fingerprint.title() + " @ " + fingerprint.location();
        return "https://github.com/" + repository + "/issues/new"
                + "?title=" + encode(title)
                + "&body=" + encode(body(event, fingerprint, environment, occurredAt))
                + "&labels=" + encode(AI_FIX_LABEL);
    }

    private static String body(ErrorLogEvent event, ErrorFingerprint fingerprint, String environment, Instant occurredAt) {
        StringBuilder body = new StringBuilder()
                .append("## 장애 정보\n")
                .append("- 지문: `").append(fingerprint.hash()).append("`\n")
                .append("- 종류: ").append(fingerprint.title());
        if (fingerprint.rootCauseType() != null && !fingerprint.rootCauseType().equals(fingerprint.title())) {
            body.append(" (근본 원인: ").append(fingerprint.rootCauseType()).append(')');
        }
        body.append('\n')
                .append("- 위치: `").append(fingerprint.location()).append("`\n");
        if (event.httpMethod() != null && event.httpRoute() != null) {
            body.append("- 요청: `").append(event.httpMethod()).append(' ').append(event.httpRoute()).append("`\n");
        }
        body.append("- 로그 문구: `").append(event.messageTemplate()).append("`\n")
                .append("- 최초 알림: ").append(occurredAt).append(" (").append(environment).append(")\n");

        if (!fingerprint.appFrames().isEmpty()) {
            body.append("\n## 코드 위치\n```\n")
                    .append(String.join("\n", fingerprint.appFrames()))
                    .append("\n```\n");
        }

        body.append("\n## 할 일\n")
                .append("- [ ] 수정 전 코드에서 실패하는 재현 테스트 작성\n")
                .append("- [ ] 원인 수정 (기존 테스트는 고치지 않기)\n")
                .append("- [ ] 전체 테스트 통과\n")
                .append("\n> 공개 저장소라 예외 메시지와 요청 값은 넣지 않았습니다. 상세 내용은 디스코드 알림을 확인하세요.\n");
        return body.toString();
    }

    // URLEncoder는 공백을 +로 바꾸는데, 이슈 화면에서 +가 그대로 보일 수 있어 %20으로 맞춘다.
    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }
}
