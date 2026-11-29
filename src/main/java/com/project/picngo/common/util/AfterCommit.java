package com.project.picngo.common.util;

import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * 트랜잭션이 커밋된 뒤에 할 일(주로 S3 사진 삭제)을 등록한다.
 *
 * <p>트랜잭션 안에서 S3를 바로 지우면 두 가지가 문제다.
 * <ul>
 *   <li>지우는 동안 DB 커넥션을 쥐고 있다.</li>
 *   <li>사진을 먼저 지웠는데 DB 삭제가 롤백되면, 글은 남고 사진만 사라진다.</li>
 * </ul>
 * 커밋 뒤에 실행하면 둘 다 피한다. 커밋 뒤 콜백은 커넥션을 반납한 다음에 돈다(측정으로 확인).
 * 대신 지우기에 실패하면 S3에 사진이 남는다. 그래서 할 일 안에서 실패를 잡아 경고로 남겨야 한다.
 */
public final class AfterCommit {

    private AfterCommit() {
    }

    /** 커밋 뒤에 {@code task}를 실행한다. 트랜잭션이 없으면 바로 실행하고, 롤백되면 실행하지 않는다. */
    public static void run(Runnable task) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            task.run();
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                task.run();
            }
        });
    }
}
