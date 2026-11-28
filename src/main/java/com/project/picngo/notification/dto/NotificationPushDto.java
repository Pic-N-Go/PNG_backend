package com.project.picngo.notification.dto;

import com.project.picngo.notification.domain.Notification;

import java.io.Serializable;

/**
 * RabbitMQ 큐에 던질 데이터의 형태
 */
public record NotificationPushDto(
        Long userId,
        String type,
        String title,
        String content,
        String deepLink,
        Long spotId,
        String dedupeKey
) implements Serializable {

    /** 알림함에 저장할 이력. */
    public Notification toNotification() {
        return Notification.builder()
                .userId(userId)
                .type(type)
                .title(title)
                .content(content)
                .deepLink(deepLink)
                .spotId(spotId)
                .dedupeKey(dedupeKey)
                .build();
    }
}
