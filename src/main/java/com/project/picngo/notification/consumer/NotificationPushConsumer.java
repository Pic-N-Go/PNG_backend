package com.project.picngo.notification.consumer;

import com.project.picngo.common.exception.CustomException;
import com.project.picngo.common.exception.code.NotificationErrorCode;
import com.project.picngo.notification.config.RabbitMQConfig;
import com.project.picngo.notification.domain.Notification;
import com.project.picngo.notification.domain.NotificationSetting;
import com.project.picngo.notification.dto.NotificationPushDto;
import com.project.picngo.notification.repository.NotificationRepository;
import com.project.picngo.notification.repository.NotificationSettingRepository;
import com.project.picngo.notification.service.FcmService;
import com.project.picngo.notification.service.NotificationService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Component;

/**
 * 푸시 알림 발송.
 *
 * <p>실패를 두 종류로 나눈다.
 * <ul>
 *   <li>다시 해도 같은 실패: 받을 기기가 없음, 무효 토큰. 재시도하지 않고 끝낸다.</li>
 *   <li>그 외(FCM 일시 장애, DB 오류 등): 예외를 밖으로 던진다.
 *       스프링이 한 번 더 시도하고, 그래도 실패하면 DLQ로 보낸다(application.yaml의 retry 설정).</li>
 * </ul>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class NotificationPushConsumer {

    private final FcmService fcmService;
    private final NotificationService notificationService;
    private final NotificationRepository notificationRepository;
    private final NotificationSettingRepository notificationSettingRepository;

    // 재시도 전 1초를 기다리는 동안 그 컨슈머는 다음 메시지를 못 꺼낸다.
    // 컨슈머가 1개면 일시 장애 때 뒤의 알림까지 밀린다(50건 측정: 1개 51.6초 → 5개 10.9초).
    @RabbitListener(queues = {RabbitMQConfig.QUEUE_NAME, RabbitMQConfig.LEGACY_QUEUE_NAME}, concurrency = "5")
    public void consumePushEvent(NotificationPushDto dto) {
        log.info("[RabbitMQ Consumer] Received async push event (userId: {}, type: {})", dto.userId(), dto.type());

        // 1) 멱등성 선점: 알림 이력을 먼저 저장해 중복을 선점한다.
        //    같은 dedupeKey가 이미 있으면 유니크 제약 위반 → 중복으로 간주하고 스킵(FCM 재발송도 하지 않음).
        //    dedupeKey가 null이면(TEST 등) 유니크 제약 대상이 아니라 항상 저장된다.
        //    그 외 DB 오류는 그대로 던져 재시도한다(아직 저장된 것이 없다).
        Notification notification = dto.toNotification();
        try {
            notificationRepository.saveAndFlush(notification);
        } catch (DataIntegrityViolationException e) {
            log.info("♻️ [중복 알림 스킵] 이미 처리된 알림입니다 (dedupeKey: {}, userId: {})", dto.dedupeKey(), dto.userId());
            return;
        }

        // 2) 최초 처리인 경우에만 FCM 발송
        try {
            sendPush(dto);
        } catch (RuntimeException e) {
            // 선점을 풀어야 재시도 때 중복으로 오인해 건너뛰지 않는다.
            releaseClaim(notification);
            log.warn("❌ [FCM 발송 실패 → 재시도, 그래도 실패하면 DLQ] userId: {}, type: {}", dto.userId(), dto.type(), e);
            throw e;
        }
    }

    private void sendPush(NotificationPushDto dto) {
        NotificationSetting setting = notificationSettingRepository.findByUserId(dto.userId()).orElse(null);
        if (setting == null || setting.getFcmToken() == null || setting.getFcmToken().isBlank()) {
            // 받을 기기가 없다. 알림함에는 남았고, 재시도해도 결과가 같다.
            return;
        }

        String token = setting.getFcmToken();
        try {
            fcmService.sendMessage(token, dto.title(), dto.content(), dto.deepLink(), dto.spotId());
        } catch (CustomException e) {
            if (e.getErrorCode() != NotificationErrorCode.FCM_TOKEN_INVALID) {
                throw e;
            }
            // 만료/무효 토큰 → 정리해서 이후 발송 대상에서 뺀다. 재시도해도 같으므로 여기서 끝낸다.
            // 발송에 쓴 토큰을 함께 넘겨, 그 사이 토큰이 갱신됐으면 정리를 건너뛰게 한다.
            cleanupInvalidToken(dto.userId(), token);
        }
    }

    private void cleanupInvalidToken(Long userId, String token) {
        try {
            notificationService.handleInvalidToken(userId, token);
        } catch (RuntimeException e) {
            // 정리는 다음 발송 때 다시 시도된다. 이 알림을 재시도할 이유는 아니다.
            log.warn("무효 토큰 정리 실패 (userId: {})", userId, e);
        }
    }

    private void releaseClaim(Notification notification) {
        try {
            notificationRepository.delete(notification);
        } catch (RuntimeException e) {
            // 지우지 못하면 재시도가 중복으로 보고 건너뛴다. 알림함에는 남아 있다.
            log.warn("알림 선점 해제 실패 - 재시도가 건너뛰어질 수 있습니다 (id: {})", notification.getId(), e);
        }
    }
}
