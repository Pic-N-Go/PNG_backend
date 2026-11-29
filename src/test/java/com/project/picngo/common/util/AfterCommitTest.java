package com.project.picngo.common.util;

import com.project.picngo.support.NoOpTransactionManager;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class AfterCommitTest {

    private final TransactionTemplate transactionTemplate = new TransactionTemplate(new NoOpTransactionManager());

    @Test
    @DisplayName("트랜잭션 안에서 등록하면 커밋이 끝난 뒤에 실행한다")
    void runsAfterCommit() {
        List<String> calls = new ArrayList<>();

        transactionTemplate.executeWithoutResult(status -> {
            AfterCommit.run(() -> calls.add("삭제"));
            calls.add("DB 작업");
        });

        assertThat(calls).containsExactly("DB 작업", "삭제");
    }

    @Test
    @DisplayName("롤백되면 실행하지 않는다 (사진만 사라지는 일이 없다)")
    void skipsOnRollback() {
        List<String> calls = new ArrayList<>();

        transactionTemplate.executeWithoutResult(status -> {
            AfterCommit.run(() -> calls.add("삭제"));
            status.setRollbackOnly();
        });

        assertThat(calls).isEmpty();
    }

    @Test
    @DisplayName("트랜잭션이 없으면 바로 실행한다")
    void runsImmediatelyWithoutTransaction() {
        List<String> calls = new ArrayList<>();

        AfterCommit.run(() -> calls.add("삭제"));

        assertThat(calls).containsExactly("삭제");
    }
}
