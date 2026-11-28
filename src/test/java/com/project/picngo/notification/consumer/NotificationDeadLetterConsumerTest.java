package com.project.picngo.notification.consumer;

import com.project.picngo.notification.domain.Notification;
import com.project.picngo.notification.dto.NotificationPushDto;
import com.project.picngo.notification.repository.NotificationRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataIntegrityViolationException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class NotificationDeadLetterConsumerTest {

    @Mock
    private NotificationRepository notificationRepository;

    @InjectMocks
    private NotificationDeadLetterConsumer consumer;

    private final NotificationPushDto dto = new NotificationPushDto(1L, "GOLDEN_HOUR", "🌅 골든아워",
            "곧 골든아워입니다", "/spots/10", 10L, "GOLDEN_HOUR:1:10:20260728");

    @Test
    @DisplayName("최종 실패한 푸시는 다시 보내지 않고 알림함에만 남긴다")
    void keepsInInbox() {
        consumer.consumeDeadLetter(dto);

        ArgumentCaptor<Notification> saved = ArgumentCaptor.forClass(Notification.class);
        verify(notificationRepository).saveAndFlush(saved.capture());
        assertThat(saved.getValue().getDedupeKey()).isEqualTo("GOLDEN_HOUR:1:10:20260728");
    }

    @Test
    @DisplayName("이력이 이미 있거나 저장이 실패해도 예외를 던지지 않는다 (던지면 알림이 반복된다)")
    void neverThrows() {
        when(notificationRepository.saveAndFlush(any(Notification.class)))
                .thenThrow(new DataIntegrityViolationException("dup"))
                .thenThrow(new RuntimeException("db down"));

        assertThatCode(() -> consumer.consumeDeadLetter(dto)).doesNotThrowAnyException();
        assertThatCode(() -> consumer.consumeDeadLetter(dto)).doesNotThrowAnyException();
    }
}
