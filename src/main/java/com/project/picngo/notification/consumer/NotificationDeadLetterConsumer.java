package com.project.picngo.notification.consumer;

import com.project.picngo.notification.config.RabbitMQConfig;
import com.project.picngo.notification.dto.NotificationPushDto;
import com.project.picngo.notification.repository.NotificationRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Component;

/**
 * 재시도까지 실패한 푸시를 받아 ERROR 로그를 남긴다. 이 로그가 디스코드 알림으로 간다.
 *
 * <p>원본은 보관용 DLQ에 따로 남아 있다. 여기서는 다시 보내지 않는다.
 * 골든아워·날씨 알림은 늦게 가면 의미가 없고, 같은 원인이면 다시 실패하기 때문이다.
 *
 * <p>대신 알림함에는 남긴다. 발송 실패 때 컨슈머가 이력을 지웠기 때문이다(재시도용 선점 해제).
 * 푸시는 못 받아도 앱을 열면 볼 수 있다.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class NotificationDeadLetterConsumer {

    private final NotificationRepository notificationRepository;

    @RabbitListener(queues = RabbitMQConfig.DEAD_LETTER_ALERT_QUEUE_NAME)
    public void consumeDeadLetter(NotificationPushDto dto) {
        // 메시지 틀이 같으면 알림 하나로 묶인다(10분). 장애로 수백 건이 실패해도 디스코드에는 한 번 온다.
        log.error("❌ [푸시 최종 실패] 재시도 후에도 보내지 못해 DLQ에 보관했습니다 (userId: {}, type: {}, dedupeKey: {})",
                dto.userId(), dto.type(), dto.dedupeKey());
        keepInInbox(dto);
    }

    private void keepInInbox(NotificationPushDto dto) {
        try {
            notificationRepository.saveAndFlush(dto.toNotification());
        } catch (DataIntegrityViolationException e) {
            // 선점 해제가 실패해 이력이 이미 남아 있는 경우다.
        } catch (RuntimeException e) {
            // 여기서 던지면 이 메시지를 다시 꺼내 알림이 반복된다. 원본은 보관용 DLQ에 있다.
            log.warn("알림함 저장 실패 (userId: {}, type: {})", dto.userId(), dto.type(), e);
        }
    }
}
