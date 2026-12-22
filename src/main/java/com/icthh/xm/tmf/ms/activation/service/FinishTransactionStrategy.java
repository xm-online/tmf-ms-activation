package com.icthh.xm.tmf.ms.activation.service;

import com.icthh.xm.tmf.ms.activation.domain.SagaEvent;
import com.icthh.xm.tmf.ms.activation.domain.SagaTransaction;
import com.icthh.xm.tmf.ms.activation.domain.spec.SagaTaskSpec;
import com.icthh.xm.tmf.ms.activation.domain.spec.SagaTransactionSpec;
import com.icthh.xm.tmf.ms.activation.repository.SagaLogRepository;
import com.icthh.xm.tmf.ms.activation.repository.SagaTransactionRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.icthh.xm.tmf.ms.activation.domain.SagaTransactionState.NEW;
import static com.icthh.xm.tmf.ms.activation.domain.SagaTransactionState.FINISHED;
import static java.lang.Boolean.TRUE;
import static java.util.stream.Collectors.toList;

@Slf4j
@RequiredArgsConstructor
public class FinishTransactionStrategy implements TransactionStatusStrategy {

    private final SagaTaskExecutor taskExecutor;
    private final SagaTransactionRepository transactionRepository;
    private final SagaLogRepository logRepository;
    private final TxFinishEventPublisher txFinishEventPublisher;

    public void updateTransactionStatus(SagaTransaction transaction, SagaTransactionSpec transactionSpec,
                                        Map<String, Object> taskContext) {
        if (isAllTaskFinished(transaction, transactionSpec)) {
            if (TRUE.equals(transactionSpec.getRetryOnFinish())) {
                runOnFinishBeforeTransactionMarkedAsFinished(transaction, taskContext);
            } else {
                runOnFinishAfterTransactionMarkedAsFinished(transaction, taskContext);
            }
        }
    }

    @Override
    public void updateTransactionStatus(SagaEvent finishedEvent, SagaTransaction transaction,
                                        SagaTransactionSpec transactionSpec, Map<String, Object> taskContext) {
        if (!isAllTaskFinished(transaction, transactionSpec)) {
            return;
        }
        // parallel tasks can see here together that everything is finished, only one of them continues
        if (transactionRepository.chooseFinishEvent(transaction.getId(), finishedEvent.getId()) == 0) {
            log.info("Transaction {} is finished by another event or not active", transaction.getId());
            return;
        }
        if (TRUE.equals(transactionSpec.getRetryOnFinish())) {
            onFinish(transaction, taskContext);
            transactionRepository.changeState(transaction.getId(), NEW, FINISHED);
            transaction.setSagaTransactionState(FINISHED);
        } else if (transactionRepository.changeState(transaction.getId(), NEW, FINISHED) == 1) {
            transaction.setSagaTransactionState(FINISHED);
            onFinish(transaction, taskContext);
        }
    }

    @Override
    public void repeatInterruptedFinish(SagaEvent finishedEvent, SagaTransaction transaction,
                                        SagaTransactionSpec transactionSpec, Map<String, Object> taskContext) {
        // with retryOnFinish the state is changed after onFinish, so there is nothing to repeat
        if (!TRUE.equals(transactionSpec.getRetryOnFinish())
            && transactionRepository.countByFinishEvent(transaction.getId(), finishedEvent.getId()) > 0) {
            onFinish(transaction, taskContext);
        }
    }

    private void onFinish(SagaTransaction transaction, Map<String, Object> taskContext) {
        taskExecutor.onFinish(transaction, taskContext);
        txFinishEventPublisher.emitEvent(transaction, taskContext);
    }

    private void runOnFinishAfterTransactionMarkedAsFinished(SagaTransaction transaction, Map<String, Object> taskContext) {
        transactionRepository.save(transaction.setSagaTransactionState(FINISHED));
        taskExecutor.onFinish(transaction, taskContext);
        txFinishEventPublisher.emitEvent(transaction, taskContext);
    }

    private void runOnFinishBeforeTransactionMarkedAsFinished(SagaTransaction transaction, Map<String, Object> taskContext) {
        taskExecutor.onFinish(transaction, taskContext);
        txFinishEventPublisher.emitEvent(transaction, taskContext);
        transactionRepository.save(transaction.setSagaTransactionState(FINISHED));
    }

    protected boolean isAllTaskFinished(SagaTransaction transaction, SagaTransactionSpec transactionSpec) {
        List<String> txTasks = transactionSpec.getTasks().stream().map(SagaTaskSpec::getKey).collect(toList());
        List<String> finished = logRepository.getFinishLogsTypeKeys(transaction.getId(), txTasks);
        log.debug("Finished tasks {} by keys {}", finished, txTasks);
        Set<String> finishedTasks = new HashSet<>(finished);
        return finishedTasks.containsAll(txTasks);
    }
}
