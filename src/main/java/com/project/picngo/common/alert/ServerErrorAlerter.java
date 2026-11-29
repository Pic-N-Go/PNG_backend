package com.project.picngo.common.alert;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;

/**
 * 우리 코드의 ERROR 로그를 디스코드로 알린다. 무엇이 어디서 실패했는지를 바로 보여줘서,
 * 서버 로그를 뒤지지 않고 원인 위치를 알 수 있게 하는 것이 목적이다.
 *
 * <ul>
 *   <li>같은 지문의 에러는 10분 동안 한 번만 보낸다. 장애 중 같은 에러가 수백 번 나도 채널이 덮이지 않게 한다.</li>
 *   <li>중복 확인은 메모리에서 한다. 로그를 찍는 순간 실행되므로 네트워크(Redis 등)를 기다리면
 *       요청·스케줄러 스레드까지 함께 멈출 수 있기 때문이다. 서버가 한 대라 메모리로 충분하다.</li>
 *   <li>전송은 별도 스레드에서 한다. 알림이 늦거나 실패해도 원래 작업은 바뀌지 않는다.</li>
 *   <li>웹훅 URL이 없으면(로컬·테스트) 아무것도 하지 않는다. 운영 프로필에서만 값이 들어간다.</li>
 * </ul>
 *
 * <p>WARN은 한 줄씩 알리지 않는다. 외부 API가 어쩌다 한 번 실패하는 것은 흔하고, 그때마다 알리면 아무도 안 본다.
 * 대신 같은 지문의 WARN이 10분 안에 {@value #WARN_SURGE_THRESHOLD}번 쌓이면 "경고 급증"으로 한 번 알린다.
 * 매번 실패하는 고장(예: 한글 검색어를 인코딩하지 않아 관광공사 API가 항상 400)은 WARN만 남고 대체 동작으로
 * 넘어가 두 달 넘게 묻혀 있었다. 이런 "조용한 고장"을 잡기 위한 것이다.
 */
@Slf4j
@Component
public class ServerErrorAlerter {

    static final Duration DEDUPE_WINDOW = Duration.ofMinutes(10);
    static final int MAX_MESSAGE_LENGTH = 300;
    // 기억하는 지문 수의 상한. 넘으면 10분이 지난 것부터 비운다.
    static final int MAX_TRACKED_FINGERPRINTS = 1_000;
    private static final int DISCORD_RED = 0xE5484D;
    private static final int DISCORD_YELLOW = 0xF5A524;
    /** 같은 지문의 WARN이 10분 안에 이만큼 쌓이면 알린다. 사용자가 적은 지금 기준으로 낮게 잡았다. */
    static final int WARN_SURGE_THRESHOLD = 5;

    private final String webhookUrl;
    private final String environment;
    // "이슈 만들기" 링크를 붙일 GitHub 저장소 (owner/repo). 비어 있으면 링크를 붙이지 않는다.
    private final String issueRepository;
    private final DiscordWebhookSender sender;
    private final Executor executor;
    private final Clock clock;
    private final Map<String, Instant> lastSentAt = new ConcurrentHashMap<>();
    private final Map<String, WarnWindow> warnWindows = new ConcurrentHashMap<>();

    /** WARN을 세는 10분 구간. 구간이 끝나면 처음부터 다시 센다. */
    private record WarnWindow(Instant start, int count) {
    }

    @Autowired
    public ServerErrorAlerter(
            @Value("${alert.discord.webhook-url:}") String webhookUrl,
            @Value("${spring.profiles.active:local}") String environment,
            @Value("${alert.github.issue-repository:}") String issueRepository,
            DiscordWebhookSender sender,
            @Qualifier("errorAlertExecutor") Executor executor
    ) {
        this(webhookUrl, environment, issueRepository, sender, executor, Clock.systemUTC());
    }

    ServerErrorAlerter(String webhookUrl, String environment, DiscordWebhookSender sender, Executor executor, Clock clock) {
        this(webhookUrl, environment, "", sender, executor, clock);
    }

    ServerErrorAlerter(String webhookUrl, String environment, String issueRepository,
                       DiscordWebhookSender sender, Executor executor, Clock clock) {
        this.webhookUrl = webhookUrl == null ? "" : webhookUrl.trim();
        this.environment = environment;
        this.issueRepository = issueRepository == null ? "" : issueRepository.trim();
        this.sender = sender;
        this.executor = executor;
        this.clock = clock;
    }

    public boolean isEnabled() {
        return !webhookUrl.isEmpty();
    }

    public void alert(ErrorLogEvent event) {
        if (!isEnabled()) {
            return;
        }
        try {
            ErrorFingerprint fingerprint = ErrorFingerprint.from(event);
            Instant now = clock.instant();
            if (!isFirstInWindow(fingerprint.hash(), now)) {
                return;
            }
            Map<String, Object> payload = buildPayload(event, fingerprint, now);
            executor.execute(() -> sender.send(webhookUrl, payload));
        } catch (Exception alertFailure) {
            // 알림은 부가 기능이다. 여기서 실패해도 원래 작업 흐름을 건드리지 않는다.
            // (이 로그는 WARN이고 알림 패키지에서 찍히므로 다시 알림으로 돌아오지 않는다.)
            log.warn("에러 알림 처리 실패 ({})", alertFailure.getClass().getSimpleName());
        }
    }

    /**
     * WARN을 센다. 같은 지문이 10분 안에 {@value #WARN_SURGE_THRESHOLD}번째가 되는 순간 한 번만 알린다.
     * 10분 구간이 끝나면 다시 센다. 계속 실패하면 10분에 한 번씩 알림이 간다.
     */
    public void warn(ErrorLogEvent event) {
        if (!isEnabled()) {
            return;
        }
        try {
            ErrorFingerprint fingerprint = ErrorFingerprint.from(event);
            Instant now = clock.instant();
            if (!reachesSurgeThreshold(fingerprint.hash(), now)) {
                return;
            }
            Map<String, Object> payload = buildPayload(event, fingerprint, now, WARN_SURGE_THRESHOLD);
            executor.execute(() -> sender.send(webhookUrl, payload));
        } catch (Exception alertFailure) {
            log.warn("경고 급증 알림 처리 실패 ({})", alertFailure.getClass().getSimpleName());
        }
    }

    private boolean reachesSurgeThreshold(String hash, Instant now) {
        Instant windowStart = now.minus(DEDUPE_WINDOW);
        if (warnWindows.size() >= MAX_TRACKED_FINGERPRINTS) {
            warnWindows.values().removeIf(window -> window.start().isBefore(windowStart));
        }
        WarnWindow updated = warnWindows.compute(hash, (key, window) -> {
            if (window == null || window.start().isBefore(windowStart)) {
                return new WarnWindow(now, 1);
            }
            return new WarnWindow(window.start(), window.count() + 1);
        });
        return updated.count() == WARN_SURGE_THRESHOLD;
    }

    private boolean isFirstInWindow(String hash, Instant now) {
        Instant windowStart = now.minus(DEDUPE_WINDOW);
        if (lastSentAt.size() >= MAX_TRACKED_FINGERPRINTS) {
            lastSentAt.values().removeIf(sentAt -> sentAt.isBefore(windowStart));
        }
        boolean[] first = {false};
        lastSentAt.compute(hash, (key, sentAt) -> {
            if (sentAt == null || sentAt.isBefore(windowStart)) {
                first[0] = true;
                return now;
            }
            return sentAt;
        });
        return first[0];
    }

    Map<String, Object> buildPayload(ErrorLogEvent event, ErrorFingerprint fingerprint, Instant occurredAt) {
        return buildPayload(event, fingerprint, occurredAt, null);
    }

    /** {@code surgeCount}가 있으면 WARN 급증 알림(노란색), 없으면 ERROR 알림(빨간색)이다. */
    Map<String, Object> buildPayload(ErrorLogEvent event, ErrorFingerprint fingerprint, Instant occurredAt, Integer surgeCount) {
        StringBuilder description = new StringBuilder()
                .append("**위치** `").append(fingerprint.location()).append("`\n");
        if (event.httpMethod() != null && event.httpPath() != null) {
            description.append("**요청** `").append(event.httpMethod()).append(' ').append(event.httpPath()).append("`\n");
        }
        description.append("**로그** ").append(summarize(event.message()));
        if (event.throwable() != null) {
            description.append("\n**예외 메시지** ").append(summarize(rootMessage(event.throwable())));
        }
        if (!fingerprint.appFrames().isEmpty()) {
            description.append("\n```\n").append(String.join("\n", fingerprint.appFrames())).append("\n```");
        }
        if (!issueRepository.isEmpty()) {
            description.append("\n[📝 GitHub 이슈 만들기](")
                    .append(GitHubIssueLink.build(issueRepository, event, fingerprint, environment, occurredAt))
                    .append(')');
        }

        List<Map<String, Object>> fields = new ArrayList<>();
        if (fingerprint.rootCauseType() != null && !fingerprint.rootCauseType().equals(fingerprint.title())) {
            fields.add(field("근본 원인", fingerprint.rootCauseType()));
        }
        if (surgeCount != null) {
            fields.add(field("횟수", DEDUPE_WINDOW.toMinutes() + "분 안에 " + surgeCount + "번"));
        }
        fields.add(field("지문", "`" + fingerprint.hash() + "`"));
        fields.add(field("환경", environment));

        Map<String, Object> embed = new LinkedHashMap<>();
        embed.put("title", (surgeCount == null ? "🔥 서버 에러 · " : "⚠️ 경고 급증 · ") + fingerprint.title());
        embed.put("description", description.toString());
        embed.put("color", surgeCount == null ? DISCORD_RED : DISCORD_YELLOW);
        embed.put("fields", fields);
        embed.put("footer", Map.of("text", surgeCount == null
                ? "같은 에러는 " + DEDUPE_WINDOW.toMinutes() + "분 동안 다시 보내지 않습니다"
                : "같은 경고가 " + DEDUPE_WINDOW.toMinutes() + "분 안에 " + surgeCount + "번 쌓이면 알립니다"));
        // 디스코드가 보는 사람의 시간대로 표시한다.
        embed.put("timestamp", occurredAt.toString());
        return Map.of("embeds", List.of(embed));
    }

    private static Map<String, Object> field(String name, String value) {
        Map<String, Object> field = new LinkedHashMap<>();
        field.put("name", name);
        field.put("value", value);
        field.put("inline", true);
        return field;
    }

    private static String rootMessage(Throwable e) {
        Throwable root = ErrorFingerprint.rootCause(e);
        return root.getMessage() != null ? root.getMessage() : e.getMessage();
    }

    // 메시지는 원인 파악에 필요하지만 입력값이 섞일 수 있어, 한 줄로 줄이고 길이를 제한한다.
    static String summarize(String message) {
        if (message == null || message.isBlank()) {
            return "(메시지 없음)";
        }
        String oneLine = message.replaceAll("\\s+", " ").trim();
        return oneLine.length() <= MAX_MESSAGE_LENGTH ? oneLine : oneLine.substring(0, MAX_MESSAGE_LENGTH) + "…";
    }
}
