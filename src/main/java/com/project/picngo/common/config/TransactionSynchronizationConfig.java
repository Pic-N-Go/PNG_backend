package com.project.picngo.common.config;

import org.springframework.boot.transaction.autoconfigure.TransactionManagerCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;

/**
 * 트랜잭션 동기화를 실제 트랜잭션이 있을 때만 켠다.
 *
 * <p>외부 API를 기다리는 동안 DB 커넥션을 쥐지 않으려고 일부 메서드에
 * {@code @Transactional(propagation = NOT_SUPPORTED)}를 붙였다. 스프링 기본값(SYNCHRONIZATION_ALWAYS)은
 * 이런 "트랜잭션 없는 구간"에도 동기화를 켠다. 그러면 그 구간에서 저장소를 처음 부를 때만 OSIV 세션을 쓰고,
 * 두 번째부터는 호출마다 새 세션을 열었다가 바로 닫는다. 그렇게 읽은 엔티티는 바로 분리돼서
 * 지연 로딩(예: 스팟 카테고리)에서 LazyInitializationException이 난다.
 *
 * <p>SYNCHRONIZATION_ON_ACTUAL_TRANSACTION이면 트랜잭션 없는 구간에서는 동기화를 켜지 않는다.
 * 저장소 호출마다 OSIV 세션을 그대로 써서 요청이 끝날 때까지 지연 로딩이 된다.
 * 실제 트랜잭션(@Transactional, TransactionTemplate) 안의 동작은 바뀌지 않는다.
 * 확인: NotSupportedLazyLoadingTest.
 */
@Configuration
public class TransactionSynchronizationConfig {

    @Bean
    TransactionManagerCustomizer<AbstractPlatformTransactionManager> synchronizationOnActualTransaction() {
        return transactionManager -> transactionManager.setTransactionSynchronization(
                AbstractPlatformTransactionManager.SYNCHRONIZATION_ON_ACTUAL_TRANSACTION);
    }
}
