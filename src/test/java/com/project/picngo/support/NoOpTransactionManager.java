package com.project.picngo.support;

import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;

/**
 * 단위 테스트용 트랜잭션 관리자. 아무것도 하지 않지만 TransactionTemplate 콜백 안에서는 "트랜잭션 중"으로 보이고,
 * 커밋 뒤 작업(afterCommit)도 실제처럼 돈다.
 */
public class NoOpTransactionManager extends AbstractPlatformTransactionManager {
    @Override protected Object doGetTransaction() { return new Object(); }
    @Override protected void doBegin(Object transaction, TransactionDefinition definition) { }
    @Override protected void doCommit(DefaultTransactionStatus status) { }
    @Override protected void doRollback(DefaultTransactionStatus status) { }
}
