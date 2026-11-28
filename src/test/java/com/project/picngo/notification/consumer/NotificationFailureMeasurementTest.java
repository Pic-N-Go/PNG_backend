package com.project.picngo.notification.consumer;

import com.project.picngo.common.exception.CustomException;
import com.project.picngo.common.exception.code.NotificationErrorCode;
import com.project.picngo.notification.domain.Notification;
import com.project.picngo.notification.domain.NotificationSetting;
import com.project.picngo.notification.dto.NotificationPushDto;
import com.project.picngo.notification.producer.NotificationPushProducer;
import com.project.picngo.notification.repository.NotificationRepository;
import com.project.picngo.notification.repository.NotificationSettingRepository;
import com.project.picngo.notification.service.FcmService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.amqp.core.QueueInformation;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntPredicate;
import java.util.stream.Collectors;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;

/**
 * 장애 주입 측정. FCM이 실패하도록 만들고 실제 RabbitMQ로 푸시를 보내, 몇 건이 어떻게 끝나는지 센다.
 *
 * <p>로컬 RabbitMQ가 떠 있어야 하고, 이 테스트 하나만 실행해야 한다.
 * 다른 테스트의 스프링 컨텍스트가 같이 떠 있으면 그쪽 컨슈머가 메시지를 가져가 숫자가 틀어진다.
 * <pre>
 * $env:NOTIFICATION_FAILURE_MEASURE="true"; ./gradlew test --tests "*NotificationFailureMeasurementTest"
 * </pre>
 *
 * <p>큐 이름을 문자열로 쓴 것은 DLQ가 없는 이전 코드에서도 같은 측정을 돌리기 위해서다.
 */
@SpringBootTest
@ActiveProfiles("test")
@EnabledIfEnvironmentVariable(named = "NOTIFICATION_FAILURE_MEASURE", matches = "true")
class NotificationFailureMeasurementTest {

    private static final int N = 50;
    private static final long BASE_USER_ID = 880_000L;
    private static final String DLQ = "notification.push.v2.dlq";

    @Autowired NotificationPushProducer producer;
    @Autowired NotificationRepository notificationRepository;
    @Autowired NotificationSettingRepository settingRepository;
    @Autowired AmqpAdmin amqpAdmin;

    @MockitoBean FcmService fcmService;

    /** 토큰별 시도 횟수와 성공 횟수. */
    private final Map<String, AtomicInteger> attempts = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> delivered = new ConcurrentHashMap<>();

    @BeforeEach
    void setUp() {
        cleanUp();
        for (int i = 0; i < N; i++) {
            settingRepository.save(NotificationSetting.builder().userId(BASE_USER_ID + i).fcmToken(token(i)).build());
        }
    }

    @AfterEach
    void cleanUp() {
        purgeDlq();
        notificationRepository.deleteAll(measured());
        settingRepository.findAll().stream()
                .filter(s -> s.getUserId() >= BASE_USER_ID && s.getUserId() < BASE_USER_ID + N)
                .forEach(settingRepository::delete);
        attempts.clear();
        delivered.clear();
    }

    @Test
    void 전부_실패_FCM_장애() throws Exception {
        // 모든 시도가 실패: FCM이 내려간 상황
        run("A. FCM 장애 (모든 시도 실패)", attempt -> false);
    }

    @Test
    void 한번만_실패_일시_장애() throws Exception {
        // 첫 시도만 실패하고 다음 시도는 성공: 순간적인 네트워크 오류
        run("B. 일시 장애 (첫 시도만 실패)", attempt -> attempt >= 2);
    }

    @Test
    void 일부만_계속_실패() throws Exception {
        // 10명 중 1명은 계속 실패, 나머지는 성공: 부분 장애
        run("C. 부분 장애 (10%만 계속 실패)", null);
    }

    private void run(String scenario, IntPredicate succeedsOnAttempt) throws Exception {
        doAnswer(invocation -> {
            String token = invocation.getArgument(0);
            int attempt = attempts.computeIfAbsent(token, t -> new AtomicInteger()).incrementAndGet();
            boolean ok = succeedsOnAttempt != null
                    ? succeedsOnAttempt.test(attempt)
                    : indexOf(token) % 10 != 0;
            if (!ok) {
                throw new CustomException(NotificationErrorCode.FCM_SEND_FAILED);
            }
            delivered.computeIfAbsent(token, t -> new AtomicInteger()).incrementAndGet();
            return null;
        }).when(fcmService).sendMessage(anyString(), anyString(), anyString(), any(), any());

        long start = System.currentTimeMillis();
        for (int i = 0; i < N; i++) {
            producer.sendPushEvent(new NotificationPushDto(BASE_USER_ID + i, "GOLDEN_HOUR", "측정", "장애 주입 측정",
                    "/spots/1", 1L, "MEASURE:" + scenario.charAt(0) + ":" + i + ":" + start));
        }

        long finishedAt = awaitSettled(start);

        int deliveredUsers = delivered.size();
        int duplicateDeliveries = (int) delivered.values().stream().filter(c -> c.get() > 1).count();
        int fcmCalls = attempts.values().stream().mapToInt(AtomicInteger::get).sum();
        int dlq = dlqCount();
        int inbox = measured().size();
        int lost = N - deliveredUsers - dlq;

        System.out.printf("""

                ===== %s =====
                보낸 알림          %d
                전달 성공          %d
                DLQ 보관           %d
                조용히 사라짐      %d   (전달도 DLQ도 아님)
                중복 전달          %d
                알림함 이력        %d
                FCM 호출 수        %d
                처리 완료까지      %.1f초
                """, scenario, N, deliveredUsers, dlq, lost, duplicateDeliveries, inbox, fcmCalls,
                (finishedAt - start) / 1000.0);
    }

    /** 결과가 3초 동안 바뀌지 않으면 끝난 것으로 본다. 마지막으로 바뀐 시각을 돌려준다. */
    private long awaitSettled(long start) throws InterruptedException {
        String last = "";
        long lastChange = start;
        while (System.currentTimeMillis() - lastChange < 3_000) {
            if (System.currentTimeMillis() - start > 300_000) {
                throw new IllegalStateException("5분 안에 끝나지 않았습니다");
            }
            int calls = attempts.values().stream().mapToInt(AtomicInteger::get).sum();
            String now = calls + "/" + delivered.size() + "/" + dlqCount() + "/" + measured().size();
            if (!now.equals(last)) {
                last = now;
                lastChange = System.currentTimeMillis();
            }
            Thread.sleep(200);
        }
        return lastChange;
    }

    private Set<Notification> measured() {
        return notificationRepository.findAll().stream()
                .filter(n -> n.getDedupeKey() != null && n.getDedupeKey().startsWith("MEASURE:"))
                .collect(Collectors.toSet());
    }

    private int dlqCount() {
        QueueInformation info = amqpAdmin.getQueueInfo(DLQ);
        return info == null ? 0 : (int) info.getMessageCount();
    }

    private void purgeDlq() {
        if (amqpAdmin.getQueueInfo(DLQ) != null) {
            amqpAdmin.purgeQueue(DLQ, false);
        }
    }

    private static String token(int i) {
        return "measure-token-" + i;
    }

    private static int indexOf(String token) {
        return Integer.parseInt(token.substring("measure-token-".length()));
    }
}
