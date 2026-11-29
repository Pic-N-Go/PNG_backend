package com.project.picngo.common.alert;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Arrays;
import java.util.Map;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

class GitHubIssueLinkTest {

    private static final String REPO = "Pic-N-Go/PNG_backend";
    private static final Instant AT = Instant.parse("2026-11-28T00:00:00Z");

    @Test
    @DisplayName("이슈 작성 화면 링크에 제목과 본문이 채워진다")
    void buildsPrefilledLink() {
        ErrorLogEvent event = courseFailure();
        String link = GitHubIssueLink.build(REPO, event, ErrorFingerprint.from(event), "prod", AT);

        assertThat(link).startsWith("https://github.com/Pic-N-Go/PNG_backend/issues/new?");
        Map<String, String> query = query(link);
        assertThat(query.get("title")).startsWith("[장애] IllegalStateException @ GitHubIssueLinkTest.");
        assertThat(query.get("body"))
                .contains("`PATCH /courses/{courseId}`")
                .contains("`코스 {} 저장 실패`")
                .contains("- [ ] 수정 전 코드에서 실패하는 재현 테스트 작성")
                .contains("prod");
    }

    @Test
    @DisplayName("ai-fix 라벨을 미리 붙여, 제출하면 AI 수정 작업이 가져가게 한다")
    void prefillsAiFixLabel() {
        ErrorLogEvent event = courseFailure();
        String link = GitHubIssueLink.build(REPO, event, ErrorFingerprint.from(event), "prod", AT);

        assertThat(query(link).get("labels")).isEqualTo("ai-fix");
    }

    @Test
    @DisplayName("공개 저장소라 예외 메시지·채워진 로그 문구·실제 경로는 넣지 않는다")
    void excludesValues() {
        ErrorLogEvent event = courseFailure();
        String link = GitHubIssueLink.build(REPO, event, ErrorFingerprint.from(event), "prod", AT);

        String decoded = URLDecoder.decode(link, StandardCharsets.UTF_8);
        assertThat(decoded)
                .doesNotContain("secret-user@example.com")   // 예외 메시지
                .doesNotContain("코스 12 저장 실패")          // 값이 채워진 로그 문구
                .doesNotContain("/courses/12");              // 실제 경로
    }

    @Test
    @DisplayName("공백은 +가 아니라 %20으로 인코딩한다")
    void encodesSpacesAsPercent20() {
        ErrorLogEvent event = courseFailure();
        String link = GitHubIssueLink.build(REPO, event, ErrorFingerprint.from(event), "prod", AT);

        assertThat(link).doesNotContain("+").contains("%20");
    }

    @Test
    @DisplayName("요청 밖(스케줄러) 에러는 요청 줄 없이 만든다")
    void withoutRequest() {
        ErrorLogEvent event = new ErrorLogEvent("com.project.picngo.user.service.UserPurgeScheduler",
                "탈퇴 계정 파기 실패", "탈퇴 계정 파기 실패", null, null, null, null, null);
        String link = GitHubIssueLink.build(REPO, event, ErrorFingerprint.from(event), "prod", AT);

        assertThat(query(link).get("body")).doesNotContain("- 요청:").contains("`탈퇴 계정 파기 실패`");
    }

    private static ErrorLogEvent courseFailure() {
        return new ErrorLogEvent("com.project.picngo.course.service.CourseService",
                "코스 {} 저장 실패", "코스 12 저장 실패",
                new IllegalStateException("secret-user@example.com 처리 중 실패"),
                null, "PATCH", "/courses/12", "/courses/{courseId}");
    }

    private static Map<String, String> query(String link) {
        return Arrays.stream(URI.create(link).getRawQuery().split("&"))
                .map(pair -> pair.split("=", 2))
                .collect(Collectors.toMap(p -> p[0], p -> URLDecoder.decode(p[1], StandardCharsets.UTF_8)));
    }
}
