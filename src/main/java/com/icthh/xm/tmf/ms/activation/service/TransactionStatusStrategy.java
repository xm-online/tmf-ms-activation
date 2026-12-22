package com.icthh.xm.tmf.ms.activation.service;

import com.icthh.xm.tmf.ms.activation.domain.SagaEvent;
import com.icthh.xm.tmf.ms.activation.domain.SagaTransaction;
import com.icthh.xm.tmf.ms.activation.domain.spec.SagaTransactionSpec;

import java.util.Map;

public interface TransactionStatusStrategy {
    void updateTransactionStatus(SagaTransaction transaction, SagaTransactionSpec transactionSpec,
                                 Map<String, Object> taskContext);

    /**
     * Same check, called after the finished task is committed. It can be called in parallel by several finished tasks
     * and repeated for the same event.
     */
    default void updateTransactionStatus(SagaEvent finishedEvent, SagaTransaction transaction,
                                         SagaTransactionSpec transactionSpec, Map<String, Object> taskContext) {
        updateTransactionStatus(transaction, transactionSpec, taskContext);
    }

    /**
     * Called when the transaction is already finished, but the event of its finished task still exists.
     */
    default void repeatInterruptedFinish(SagaEvent finishedEvent, SagaTransaction transaction,
                                         SagaTransactionSpec transactionSpec, Map<String, Object> taskContext) {
    }
}
