package com.project.picngo.notification.config;

import org.springframework.amqp.core.*;
import org.springframework.amqp.support.converter.Jackson2JsonMessageConverter;
import org.springframework.amqp.support.converter.MessageConverter;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;

/**
 * 푸시 알림 큐.
 *
 * <p>재시도까지 실패한 메시지는 DLX를 거쳐 두 큐로 복사된다.
 * <ul>
 *   <li>{@link #DEAD_LETTER_QUEUE_NAME}: 보관용. 아무도 꺼내지 않아 원인을 볼 수 있게 남는다(7일 뒤 삭제).</li>
 *   <li>{@link #DEAD_LETTER_ALERT_QUEUE_NAME}: 알림용. 컨슈머가 꺼내 ERROR 로그를 남긴다 → 디스코드 알림.</li>
 * </ul>
 * 자동 재발송은 하지 않는다. 골든아워·날씨 알림은 늦게 가면 의미가 없기 때문이다.
 *
 * <p>큐의 인자(DLX 등)는 만든 뒤 바꿀 수 없어서 v2 큐를 새로 만들었다.
 */
@Configuration
public class RabbitMQConfig {

    public static final String QUEUE_NAME = "notification.push.v2.queue";
    public static final String EXCHANGE_NAME = "notification.push.v2.exchange";
    public static final String ROUTING_KEY = "notification.push.v2.key";

    public static final String DEAD_LETTER_EXCHANGE_NAME = "notification.push.v2.dlx";
    public static final String DEAD_LETTER_ROUTING_KEY = "notification.push.v2.dead";
    public static final String DEAD_LETTER_QUEUE_NAME = "notification.push.v2.dlq";
    public static final String DEAD_LETTER_ALERT_QUEUE_NAME = "notification.push.v2.dlq.alert";

    /**
     * 이전 큐. 배포 직전에 쌓인 메시지를 마저 처리하려고 한 릴리스 동안만 남긴다.
     * 새 메시지는 v2로만 간다. 다음 릴리스에서 지운다.
     */
    public static final String LEGACY_QUEUE_NAME = "notification.push.queue";

    private static final Duration DEAD_LETTER_RETENTION = Duration.ofDays(7);

    @Bean
    public Queue notificationQueue() {
        return QueueBuilder.durable(QUEUE_NAME)
                .deadLetterExchange(DEAD_LETTER_EXCHANGE_NAME)
                .deadLetterRoutingKey(DEAD_LETTER_ROUTING_KEY)
                .build();
    }

    @Bean
    public DirectExchange notificationExchange() {
        return new DirectExchange(EXCHANGE_NAME);
    }

    @Bean
    public Binding notificationBinding(Queue notificationQueue, DirectExchange notificationExchange) {
        return BindingBuilder.bind(notificationQueue).to(notificationExchange).with(ROUTING_KEY);
    }

    @Bean
    public DirectExchange notificationDeadLetterExchange() {
        return new DirectExchange(DEAD_LETTER_EXCHANGE_NAME);
    }

    @Bean
    public Queue notificationDeadLetterQueue() {
        return QueueBuilder.durable(DEAD_LETTER_QUEUE_NAME)
                .ttl((int) DEAD_LETTER_RETENTION.toMillis())
                .build();
    }

    @Bean
    public Queue notificationDeadLetterAlertQueue() {
        return QueueBuilder.durable(DEAD_LETTER_ALERT_QUEUE_NAME).build();
    }

    @Bean
    public Binding notificationDeadLetterBinding(Queue notificationDeadLetterQueue,
                                                 DirectExchange notificationDeadLetterExchange) {
        return BindingBuilder.bind(notificationDeadLetterQueue)
                .to(notificationDeadLetterExchange).with(DEAD_LETTER_ROUTING_KEY);
    }

    @Bean
    public Binding notificationDeadLetterAlertBinding(Queue notificationDeadLetterAlertQueue,
                                                      DirectExchange notificationDeadLetterExchange) {
        return BindingBuilder.bind(notificationDeadLetterAlertQueue)
                .to(notificationDeadLetterExchange).with(DEAD_LETTER_ROUTING_KEY);
    }

    @Bean
    public Queue legacyNotificationQueue() {
        return QueueBuilder.durable(LEGACY_QUEUE_NAME).build();
    }

    @Bean
    public MessageConverter jsonMessageConverter() {
        return new Jackson2JsonMessageConverter();
    }
}
