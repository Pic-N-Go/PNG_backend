package com.project.picngo.common.alert;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

@ExtendWith(MockitoExtension.class)
class ServerErrorAlerterTest {

    private static final String WEBHOOK = "https://discord.example/api/webhooks/test";
    private static final String LOGGER = "com.project.picngo.course.service.CourseService";

    @Mock
    private DiscordWebhookSender sender;

    private final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-11-28T00:00:00Z"));
    private ServerErrorAlerter alerter;

    @BeforeEach
    void setUp() {
        Clock clock = new Clock() {
            @Override public ZoneOffset getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(java.time.ZoneId zone) { return this; }
            @Override public Instant instant() { return now.get(); }
        };
        // 테스트에서는 전송을 같은 스레드에서 바로 실행해 결과를 확인한다.
        alerter = new ServerErrorAlerter(WEBHOOK, "prod", sender, Runnable::run, clock);
    }

    @Test
    @DisplayName("웹훅 URL이 없으면 아무것도 보내지 않는다")
    void disabledWithoutWebhook() {
        ServerErrorAlerter disabled = new ServerErrorAlerter("  ", "local", sender, Runnable::run, Clock.systemUTC());

        disabled.alert(event(new IllegalStateException("boom"), null));

        assertThat(disabled.isEnabled()).isFalse();
        verifyNoInteractions(sender);
    }

    @Test
    @DisplayName("처음 보는 에러는 디스코드로 보낸다")
    void sendsFirstOccurrence() {
        alerter.alert(event(new IllegalStateException("boom"), null));

        verify(sender).send(eq(WEBHOOK), anyMap());
    }

    @Test
    @DisplayName("10분 안에 같은 지문의 에러가 다시 나면 보내지 않고, 10분이 지나면 다시 보낸다")
    void dedupesWithinWindow() {
        IllegalStateException e = new IllegalStateException("boom");

        alerter.alert(event(e, null));
        now.set(now.get().plus(Duration.ofMinutes(9)));
        alerter.alert(event(e, null));
        verify(sender, times(1)).send(anyString(), anyMap());

        now.set(now.get().plus(Duration.ofMinutes(2)));
        alerter.alert(event(e, null));
        verify(sender, times(2)).send(anyString(), anyMap());
    }

    @Test
    @DisplayName("묶음 키가 다르면 같은 문구라도 각각 보낸다")
    void differentAlertKeysAreSentSeparately() {
        alerter.alert(new ErrorLogEvent(LOGGER, "CustomException: {}", "a", null, "IMAGE_UPLOAD_FAILED", "POST", "/images", "/images"));
        alerter.alert(new ErrorLogEvent(LOGGER, "CustomException: {}", "b", null, "WEATHER_API_ERROR", "GET", "/weather", "/weather"));

        verify(sender, times(2)).send(anyString(), anyMap());
    }

    @Test
    @DisplayName("전송 쪽이 실패해도 예외를 밖으로 던지지 않는다")
    void failureIsSilent() {
        ServerErrorAlerter broken = new ServerErrorAlerter(WEBHOOK, "prod", sender, task -> {
            throw new IllegalStateException("queue full");
        }, Clock.systemUTC());

        assertThatCode(() -> broken.alert(event(new IllegalStateException("boom"), null)))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("메시지에는 위치·요청·로그 문구·지문이 들어가고, 웹훅 URL은 들어가지 않는다")
    @SuppressWarnings("unchecked")
    void payloadContents() {
        ArgumentCaptor<Map<String, Object>> payload = ArgumentCaptor.forClass(Map.class);

        alerter.alert(new ErrorLogEvent(LOGGER, "코스 {} 저장 실패", "코스 12 저장 실패",
                new IllegalStateException("boom"), null, "PATCH", "/courses/12", "/courses/{courseId}"));

        verify(sender).send(eq(WEBHOOK), payload.capture());
        Map<String, Object> embed = ((List<Map<String, Object>>) payload.getValue().get("embeds")).get(0);
        String description = (String) embed.get("description");
        assertThat((String) embed.get("title")).contains("IllegalStateException");
        assertThat(description)
                .contains("ServerErrorAlerterTest.")
                .contains("PATCH /courses/12")
                .contains("코스 12 저장 실패")
                .contains("boom");
        assertThat(payload.getValue().toString()).doesNotContain(WEBHOOK);
        // 저장소를 설정하지 않으면 이슈 링크도 없다.
        assertThat(description).doesNotContain("GitHub 이슈 만들기");
    }

    @Test
    @DisplayName("저장소가 설정돼 있으면 메시지 끝에 'GitHub 이슈 만들기' 링크를 붙인다")
    @SuppressWarnings("unchecked")
    void appendsIssueLinkWhenRepositorySet() {
        ServerErrorAlerter withRepo = new ServerErrorAlerter(WEBHOOK, "prod", "Pic-N-Go/PNG_backend",
                sender, Runnable::run, Clock.systemUTC());
        ArgumentCaptor<Map<String, Object>> payload = ArgumentCaptor.forClass(Map.class);

        withRepo.alert(event(new IllegalStateException("boom"), null));

        verify(sender).send(eq(WEBHOOK), payload.capture());
        Map<String, Object> embed = ((List<Map<String, Object>>) payload.getValue().get("embeds")).get(0);
        assertThat((String) embed.get("description"))
                .contains("[📝 GitHub 이슈 만들기](https://github.com/Pic-N-Go/PNG_backend/issues/new?title=");
    }

    @Test
    @DisplayName("요청 밖(스케줄러·컨슈머)의 에러는 요청 줄 없이 보낸다")
    @SuppressWarnings("unchecked")
    void payloadWithoutRequest() {
        ArgumentCaptor<Map<String, Object>> payload = ArgumentCaptor.forClass(Map.class);

        alerter.alert(new ErrorLogEvent(LOGGER, "스케줄러 실패", "스케줄러 실패", null, null, null, null, null));

        verify(sender).send(eq(WEBHOOK), payload.capture());
        Map<String, Object> embed = ((List<Map<String, Object>>) payload.getValue().get("embeds")).get(0);
        assertThat((String) embed.get("description")).doesNotContain("**요청**").contains("스케줄러 실패");
        assertThat((String) embed.get("title")).contains("CourseService");
    }

    @Test
    @DisplayName("긴 메시지는 한 줄로 줄이고 300자에서 자른다")
    void summarizesMessage() {
        String longMessage = "a\nb\t" + "x".repeat(400);

        String summary = ServerErrorAlerter.summarize(longMessage);

        assertThat(summary).doesNotContain("\n").startsWith("a b x").endsWith("…");
        assertThat(summary).hasSize(ServerErrorAlerter.MAX_MESSAGE_LENGTH + 1);
        assertThat(ServerErrorAlerter.summarize(null)).isEqualTo("(메시지 없음)");
    }

    @Test
    @DisplayName("WARN은 같은 종류가 10분 안에 5번째일 때 한 번만 알린다")
    void warnSurgeAlertsOnceAtThreshold() {
        for (int i = 1; i < ServerErrorAlerter.WARN_SURGE_THRESHOLD; i++) {
            alerter.warn(warnEvent("신방공원"));
        }
        verifyNoInteractions(sender);

        alerter.warn(warnEvent("경복궁"));          // 5번째: 값이 달라도 문구 틀이 같으면 같은 종류
        alerter.warn(warnEvent("해운대"));          // 6번째: 이미 알렸으므로 다시 보내지 않는다
        verify(sender, times(1)).send(eq(WEBHOOK), anyMap());
    }

    @Test
    @DisplayName("10분이 지나면 WARN을 다시 센다 (드문 실패는 알리지 않는다)")
    void warnSurgeWindowResets() {
        for (int i = 0; i < ServerErrorAlerter.WARN_SURGE_THRESHOLD - 1; i++) {
            alerter.warn(warnEvent("a"));
        }
        now.set(now.get().plus(Duration.ofMinutes(11)));
        alerter.warn(warnEvent("b"));               // 새 구간의 1번째

        verifyNoInteractions(sender);
    }

    @Test
    @DisplayName("WARN 급증 알림은 노란색 '경고 급증'으로, 횟수를 함께 보낸다")
    @SuppressWarnings("unchecked")
    void warnSurgePayload() {
        ArgumentCaptor<Map<String, Object>> payload = ArgumentCaptor.forClass(Map.class);

        for (int i = 0; i < ServerErrorAlerter.WARN_SURGE_THRESHOLD; i++) {
            alerter.warn(warnEvent("신방공원"));
        }

        verify(sender).send(eq(WEBHOOK), payload.capture());
        Map<String, Object> embed = ((List<Map<String, Object>>) payload.getValue().get("embeds")).get(0);
        assertThat((String) embed.get("title")).startsWith("⚠️ 경고 급증");
        assertThat(embed.get("fields").toString()).contains("10분 안에 5번");
    }

    private static ErrorLogEvent warnEvent(String keyword) {
        return new ErrorLogEvent("com.project.picngo.external.TarRlteTarApiClient",
                "[TarRlteTarApiClient] 연관 관광지 API 호출 실패 (비차단 폴백): keyword={}, error={}",
                "[TarRlteTarApiClient] 연관 관광지 API 호출 실패 (비차단 폴백): keyword=" + keyword + ", error=400 Bad Request",
                null, null, null, null, null);
    }

    private static ErrorLogEvent event(Throwable e, String alertKey) {
        return new ErrorLogEvent(LOGGER, "실패", "실패", e, alertKey, null, null, null);
    }
}
