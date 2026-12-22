package com.icthh.xm.tmf.ms.activation.service;

import org.springframework.transaction.annotation.Propagation;
import org.hibernate.exception.ConstraintViolationException;
import org.springframework.dao.DataIntegrityViolationException;
import java.util.function.Supplier;
import com.icthh.xm.commons.exceptions.BusinessException;
import com.icthh.xm.commons.exceptions.EntityNotFoundException;
import com.icthh.xm.commons.lep.LogicExtensionPoint;
import com.icthh.xm.commons.lep.spring.LepService;
import com.icthh.xm.commons.logging.aop.IgnoreLogginAspect;
import com.icthh.xm.tmf.ms.activation.domain.SagaEvent;
import com.icthh.xm.tmf.ms.activation.domain.SagaEventError;
import com.icthh.xm.tmf.ms.activation.domain.SagaLog;
import com.icthh.xm.tmf.ms.activation.domain.SagaLogType;
import com.icthh.xm.tmf.ms.activation.domain.SagaTransaction;
import com.icthh.xm.tmf.ms.activation.domain.spec.SagaTaskSpec;
import com.icthh.xm.tmf.ms.activation.domain.spec.SagaTransactionSpec;
import com.icthh.xm.tmf.ms.activation.events.EventsSender;
import com.icthh.xm.tmf.ms.activation.repository.SagaEventRepository;
import com.icthh.xm.tmf.ms.activation.repository.SagaLogRepository;
import com.icthh.xm.tmf.ms.activation.repository.SagaTransactionRepository;
import com.icthh.xm.tmf.ms.activation.resolver.TaskTypeKeyResolver;
import com.icthh.xm.tmf.ms.activation.resolver.TransactionTypeKeyResolver;
import com.icthh.xm.tmf.ms.activation.service.SagaSpecService.InvalidSagaSpecificationException;
import com.icthh.xm.tmf.ms.activation.utils.JsonPathUtil;
import com.icthh.xm.tmf.ms.activation.utils.LazyObjectProvider;
import com.icthh.xm.tmf.ms.activation.utils.TenantUtils;
import com.icthh.xm.tmf.ms.activation.utils.TransactionUtils;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections.CollectionUtils;
import org.apache.commons.lang3.NotImplementedException;
import org.apache.commons.lang3.time.StopWatch;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Clock;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiFunction;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.stream.Collectors.toSet;
import static com.icthh.xm.tmf.ms.activation.domain.SagaTransactionState.FINISHED;
import static com.icthh.xm.tmf.ms.activation.config.Constants.GENERAL_ERROR_CODE;
import static com.icthh.xm.tmf.ms.activation.domain.SagaEvent.SagaEventStatus.INVALID_SPECIFICATION;
import static com.icthh.xm.tmf.ms.activation.domain.SagaEvent.SagaEventStatus.IN_QUEUE;
import static com.icthh.xm.tmf.ms.activation.domain.SagaEvent.SagaEventStatus.SUSPENDED;
import static com.icthh.xm.tmf.ms.activation.domain.SagaEvent.SagaEventStatus.WAIT_DEPENDS_TASK;
import static com.icthh.xm.tmf.ms.activation.domain.SagaLogType.EVENT_END;
import static com.icthh.xm.tmf.ms.activation.domain.SagaLogType.EVENT_START;
import static com.icthh.xm.tmf.ms.activation.domain.SagaLogType.REJECTED_BY_CONDITION;
import static com.icthh.xm.tmf.ms.activation.domain.SagaTransactionState.CANCELED;
import static com.icthh.xm.tmf.ms.activation.domain.SagaTransactionState.NEW;
import static com.icthh.xm.tmf.ms.activation.domain.spec.DependsStrategy.ALL_EXECUTED_OR_REJECTED;
import static com.icthh.xm.tmf.ms.activation.domain.spec.DependsStrategy.AT_LEAST_ONE_EXECUTED;
import static com.icthh.xm.tmf.ms.activation.domain.spec.RetryPolicy.RETRY;
import static com.icthh.xm.tmf.ms.activation.domain.spec.RetryPolicy.ROLLBACK;
import static java.lang.Boolean.FALSE;
import static java.lang.Boolean.TRUE;
import static java.util.Collections.emptyMap;
import static java.util.Collections.emptySet;
import static java.util.Collections.singletonList;
import static java.util.Objects.isNull;
import static java.util.function.Predicate.not;
import static java.util.stream.Collectors.toList;
import static java.util.stream.IntStream.range;
import static org.apache.commons.lang3.ObjectUtils.firstNonNull;
import static org.apache.commons.lang3.StringUtils.isEmpty;
import static org.apache.commons.lang3.StringUtils.isNoneBlank;

/**
 * Without transaction! Important!
 * Each write to database is atomic operation and should be commited.
 * For example start log should not rollback if execute task failed.
 */
@Slf4j
@LepService(group = "service.saga")
@Service
@RequiredArgsConstructor
public class SagaServiceImpl implements SagaService {

    public static final String LOOP_RESULT_CONTEXTS = "contexts";
    private final SagaLogRepository logRepository;
    private final SagaTransactionRepository transactionRepository;
    private final SagaSpecService specService;
    private final EventsSender eventsManager;
    private final TenantUtils tenantUtils;
    private final SagaTaskExecutor taskExecutor;
    private final RetryService retryService;
    private final SagaEventRepository sagaEventRepository;
    private final TransactionStatusStrategy updateTransactionStrategy;
    private Clock clock = Clock.systemUTC();
    private final Map<String, Boolean> executingTask = new ConcurrentHashMap<>();

    private final LazyObjectProvider<SagaServiceImpl> sagaServiceProvider;

    @LogicExtensionPoint(value = "CreateNewSaga", resolver = TransactionTypeKeyResolver.class)
    @Override
    public SagaTransaction createNewSaga(SagaTransaction sagaTransaction) {
        if (isEmpty(sagaTransaction.getKey())) {
            sagaTransaction.setKey(UUID.randomUUID().toString());
        }

        Optional<SagaTransaction> existsTransaction = transactionRepository.findByKey(sagaTransaction.getKey());
        if (existsTransaction.isPresent()) {
            log.warn("Saga transaction with key {} already created", sagaTransaction.getKey());
            return existsTransaction.get();
        }

        SagaTransactionSpec transactionSpec = specService.getTransactionSpec(sagaTransaction);// check type key is exists in specification
        sagaTransaction.setId(null);
        sagaTransaction.setSagaTransactionState(NEW);
        sagaTransaction.setCreateDate(Instant.now(clock));
        sagaTransaction.setSpecificationVersion(transactionSpec.getVersion());
        SagaTransaction saved = transactionRepository.save(sagaTransaction);
        log.info("Saga transaction created {} with context {}", sagaTransaction, sagaTransaction.getContext());
        generateFirstEvents(saved, transactionSpec);
        return saved;
    }

    @Override
    @IgnoreLogginAspect
    public void onSagaEvent(SagaEvent sagaEvent) {
        try {
            handleSagaEvent(sagaEvent);
        } catch (Exception e) {
            log.error("Error handle saga event", e);
            // For avoid stop partition, in some crazy situation, send to end of the queue.
            self().resendEvent(sagaEvent);
        }
    }

    private void handleSagaEvent(SagaEvent sagaEvent) {
        DraftContext draftContext = initContext(sagaEvent);
        if (isTransactionFinished(draftContext)) {
            repeatInterruptedFinish(sagaEvent, draftContext.createContext());
            return;
        }
        if (!isAllConditionalsValid(draftContext, sagaEvent,
                this::isTransactionExists,
                this::isTransactionInCorrectState,
                this::isValidSpec)) {
            return;
        }

        Context context = draftContext.createContext();

        if (isTaskFinished(sagaEvent.getTypeKey(), context.getTxId(), sagaEvent.getIteration())) {
            log.warn("Task is already finished. Event {} skipped. Transaction {}.", sagaEvent, context.getTransaction());
            sagaEventRepository.findById(sagaEvent.getId()).ifPresent(event -> repeatCheckNextTasks(event, context));
            return;
        }

        if (!isAllConditionalsValid(context, sagaEvent,
            this::isAllDependsTaskFinished,
            this::isCurrentTaskNotWaitForCondition,
            this::isTaskNotSuspended)) {
            return;
        }

        /*
         This check avoid duplication executing event.
         As example after resend events marked as in queue {@link #resendEventsByStateInQueue()}
         This check valid in multi node environment, because transaction id used as partition key in kafka.
         Case with cluster rebalance known and acceptable.
         */
        if (TRUE.equals(executingTask.putIfAbsent(sagaEvent.getId(), true))) {
            log.warn("Message already executing: {}", sagaEvent);
            return;
        }
        try {
            doTask(sagaEvent, context);
        } finally {
            executingTask.remove(sagaEvent.getId());
        }
    }

    private void doTask(SagaEvent sagaEvent, Context context) {
        SagaTransaction transaction = context.getTransaction();
        SagaTransactionSpec transactionSpec = context.getTransactionSpec();
        SagaTaskSpec taskSpec = context.getTaskSpec();

        writeLog(sagaEvent, transaction, EVENT_START, taskSpec, sagaEvent.getTaskContext(), sagaEvent.getIteration());

        try {
            if (needRejectByDependedTasks(transaction.getId(), taskSpec)) {
                log.info("Task by event {} rejected by depended tasks. Transaction: {}", sagaEvent, transaction);
                rejectTask(transaction.getId(), sagaEvent.getTypeKey(), sagaEvent.getTypeKey(), context);
                checkNextTasks(sagaEvent, transaction, transactionSpec, sagaEvent.getTaskContext(), Set.of());
                deleteFinishedTaskEvent(sagaEvent);
                return;
            }

            if (!TRUE.equals(self().checkCondition(taskSpec, sagaEvent, transaction))) {
                log.info("Task by event {} rejected by condition. Transaction: {}", sagaEvent, transaction);
                rejectTask(transaction.getId(), sagaEvent.getTypeKey(), sagaEvent.getTypeKey(), context);
                checkNextTasks(sagaEvent, transaction, transactionSpec, sagaEvent.getTaskContext(), Set.of());
                deleteFinishedTaskEvent(sagaEvent);
                return;
            }

            if (taskSpec.isIterable() && sagaEvent.getIteration() == null) {
                int countOfIteration = generateIterableEvents(transaction, sagaEvent.getTypeKey(), taskSpec, sagaEvent.getTaskContext());
                sagaEvent.setIterationsCount(countOfIteration);
                if (countOfIteration <= 0) {
                    checkLoop(sagaEvent, transaction, transactionSpec, taskSpec);
                }
                return;
            }

            StopWatch stopWatch = StopWatch.createStarted();
            log.info("Start execute task by event {} transaction {}", sagaEvent, transaction);
            Continuation continuation = new Continuation(taskSpec.getIsSuspendable());
            Set<String> nextTasks = new HashSet<>(taskSpec.getNext());

            Map<String, Object> taskContext = taskExecutor.executeTask(taskSpec, sagaEvent, transaction, continuation);

            taskSpec.getNext().forEach(nextTasks::remove);
            nextTasks.forEach(task -> executeWithRepeat(() -> rejectTask(transaction.getId(), taskSpec.getKey(), task, context)));

            runChildTransaction(taskSpec, sagaEvent, taskContext, continuation);
            if (!continuation.isContinuationFlag()) {
                log.info("Task by event {} suspended. Transaction: {}. Time: {}ms", sagaEvent, transaction, stopWatch.getTime());
                if (sagaEventRepository.existsById(sagaEvent.getId())) { // else the task has already been continued
                    sagaEventRepository.save(sagaEvent.setStatus(SUSPENDED));
                }
            } else {
                log.info("Finish execute task by event {}. Transaction: {}. Time: {}ms", sagaEvent, transaction, stopWatch.getTime());
                continuation(sagaEvent, transaction, transactionSpec, taskSpec, taskContext);
            }
        } catch (Exception e) {
            log.error("Error execute task.", e);
            failHandler(transaction, sagaEvent, taskSpec, e);
        }
    }

    private void runChildTransaction(SagaTaskSpec taskSpec, SagaEvent sagaEvent, Map<String, Object> taskContext, Continuation continuation) {
        if (isNoneBlank(taskSpec.getChildTransactionKey())) {
            continuation.suspend();
            createNewSaga(new SagaTransaction()
                .setKey(sagaEvent.getId())
                .setTypeKey(taskSpec.getChildTransactionKey())
                .setContext(taskContext)
                .setParentTxId(sagaEvent.getTransactionId())
                .setParentEventId(sagaEvent.getId()));
        }
    }

    @LogicExtensionPoint(value = "Condition", resolver = TaskTypeKeyResolver.class)
    public Boolean checkCondition(SagaTaskSpec task, SagaEvent sagaEvent, SagaTransaction sagaTransaction) {
        return true;
    }

    private boolean needRejectByDependedTasks(String sagaTxId, SagaTaskSpec taskSpec) {
        List<String> dependsTasks = taskSpec.getDepends();
        if (dependsTasks.isEmpty()) {
            return false;
        }
        if (ALL_EXECUTED_OR_REJECTED.equals(taskSpec.getDependsStrategy())) {
            return false;
        }

        List<SagaLog> finished = logRepository.getFinishLogs(sagaTxId, dependsTasks);
        log.debug("Finished dependent tasks {} by keys {}", finished, dependsTasks);
        long countRejected = finished.stream().filter(it -> REJECTED_BY_CONDITION.equals(it.getLogType())).count();
        if (countRejected == 0) {
            return false;
        }
        if (dependsTasks.size() == countRejected) {
            return true;
        }
        if (AT_LEAST_ONE_EXECUTED.equals(taskSpec.getDependsStrategy())) {
            return false;
        }
        return true; // here countRejected > 0 and ALL_EXECUTED strategy or null
    }

    private boolean rejectTask(String transactionId, final String currentTaskKey, String rejectKey, Context context) {
        if (canTaskBeExecutedLater(currentTaskKey, rejectKey, context) || isTaskFinished(rejectKey, context.getTxId())) {
            return false;
        }
        markAsRejectedByCondition(rejectKey, context);
        if (!currentTaskKey.equals(rejectKey)) { // own event is deleted after the check of next tasks
            findEvents(transactionId, rejectKey).forEach(this::deleteSagaEvent);
        }
        SagaTaskSpec currentTask = context.getTransactionSpec().getTask(rejectKey);
        currentTask.getNext().forEach(nextTask -> rejectTask(transactionId, rejectKey, nextTask, context));
        resendEventsForDependentTasks(context.getTransactionSpec(), transactionId,
            getFinishedTasks(context.getTransactionSpec(), transactionId));
        return true;
    }

    private List<SagaEvent> findEvents(String transactionId, String typeKey) { // iterable task has many events
        return sagaEventRepository.findByTransactionIdAndTypeKeyIn(transactionId, List.of(typeKey));
    }

    private boolean canTaskBeExecutedLater(final String currentTaskKey, String rejectKey, Context context) {
        // rejected task in own execution context have to be rejected
        if (currentTaskKey.equals(rejectKey)) {
            return false;
        }

        // task can be already in progress or in queue by another branch, or just in another branch that will be executed
        List<SagaEvent> events = findEvents(context.transaction.getId(), rejectKey);
        events.forEach(e -> log.info("Found event {}", e));
        boolean isInProgress = !events.isEmpty();
        return isInProgress || isPresentInOtherNotFinishedTasks(currentTaskKey, rejectKey, context);
    }

    private boolean isPresentInOtherNotFinishedTasks(final String currentTaskKey, String rejectKey, Context context) {
        List<SagaTaskSpec> tasksWithoutCurrent = context.getTransactionSpec().getTasks().stream()
            .filter(task -> !task.getKey().equals(currentTaskKey)).collect(toList());
        List<String> keys = tasksWithoutCurrent.stream().map(SagaTaskSpec::getKey).collect(toList());
        Set<String> notFinishedTasks = getNotFinishedTasks(context.transaction.getId(), keys);
        log.info("Not finished tasks: {}", notFinishedTasks);
        tasksWithoutCurrent = tasksWithoutCurrent.stream().filter(task -> notFinishedTasks.contains(task.getKey())).collect(toList());
        return tasksWithoutCurrent.stream().anyMatch(task -> task.getNext().contains(rejectKey));
    }

    private void markAsRejectedByCondition(String taskKey, Context context) {
        final SagaEvent sagaEvent = new SagaEvent().setTypeKey(taskKey);
        writeLog(sagaEvent, context.getTransaction(), REJECTED_BY_CONDITION, context.getTaskSpec(), Map.of(), sagaEvent.getIteration());
    }

    @LogicExtensionPoint("ContinueTask")
    @Override
    public void continueTask(String taskId, Map<String, Object> taskContext) {
        SagaEvent sagaEvent = sagaEventRepository.findById(taskId)
            .orElseThrow(
                () -> entityNotFound("Task with id " + taskId + " not found"));
        DraftContext draftContext = initContext(sagaEvent);

        if (!draftContext.isValidSpec()) {
            log.error("Can not continue task, specification is invalid. Context: {}", draftContext);
            throw new InvalidSagaSpecificationException("Can not continue task, specification is invalid");
        }

        Context context = draftContext.createContext();
        sagaEvent.getTaskContext().putAll(firstNonNull(taskContext, Map.of()));

        self().internalContinueTask(context.getTransaction(), sagaEvent, context.getTaskSpec(), context);
    }

    @LogicExtensionPoint(value = "ContinueTask", resolver = TaskTypeKeyResolver.class)
    public void internalContinueTask(SagaTransaction sagaTransaction, SagaEvent sagaEvent, SagaTaskSpec task, Context context) {
        continuation(sagaEvent,
            sagaTransaction,
            context.getTransactionSpec(),
            task,
            sagaEvent.getTaskContext());
    }

    private boolean isValidSpec(SagaEvent sagaEvent, DraftContext context) {
        if (!context.isValidSpec()) {
            log.warn("Specification for event {} not found or invalid.", sagaEvent);
            sagaEventRepository.save(sagaEvent.setStatus(INVALID_SPECIFICATION));
            return false;
        }
        return true;
    }

    /**
     * The task is already finished here and the saga transaction may be finished too, so failed deletion
     * must not be handled as an error of the task: it would retry the task or mark the transaction as failed.
     */
    private void deleteFinishedTaskEvent(SagaEvent sagaEvent) {
        try {
            deleteSagaEvent(sagaEvent);
        } catch (Exception e) {
            log.error("Task is finished, but its event {} was not deleted", sagaEvent, e);
        }
    }

    private void deleteSagaEvent(SagaEvent sagaEvent) {
        if (sagaEventRepository.existsById(sagaEvent.getId())) {
            log.info("Delete saga event by id {}", sagaEvent.getId());
            sagaEventRepository.deleteById(sagaEvent.getId());
        } else {
            log.warn("Saga event with id {} not present in db", sagaEvent.getId());
        }
    }

    /**
     * Finish of a task has two steps. First: the finish log and next events are saved and committed. Second: by committed
     * data we decide what to do with the rest of the transaction. The last of parallel tasks sees logs of all others,
     * so nobody can be missed. The event is deleted after the second step: while it exists, the step can be repeated.
     */
    private void continuation(SagaEvent sagaEvent, SagaTransaction transaction, SagaTransactionSpec transactionSpec,
                              SagaTaskSpec taskSpec, Map<String, Object> taskContext) {
        if (taskSpec.isIterable()) {
            executeWithRepeat(() -> self().finishIterableTask(sagaEvent, transaction, taskSpec, taskContext));
            afterCommit(sagaEvent, transaction, taskSpec, () -> {
                checkLoop(sagaEvent, transaction, transactionSpec, taskSpec);
                deleteFinishedTaskEvent(sagaEvent);
            });
        } else {
            Set<String> nextTasks = executeWithRepeat(() -> self().finishTask(sagaEvent, transaction, transactionSpec, taskSpec, taskContext));
            afterCommit(sagaEvent, transaction, taskSpec, () -> {
                checkNextTasks(sagaEvent, transaction, transactionSpec, taskContext, nextTasks);
                deleteFinishedTaskEvent(sagaEvent);
            });
        }
    }

    /** Repeats the step when a parallel task has saved the same log or event first: the second time it is visible. */
    private <T> T executeWithRepeat(Supplier<T> step) {
        try {
            return step.get();
        } catch (DataIntegrityViolationException | ConstraintViolationException e) {
            if (TransactionSynchronizationManager.isActualTransactionActive()) {
                throw e; // transaction of the caller is already marked for rollback
            }
            log.info("Already saved by a parallel task: {}", e.getMessage());
            return step.get();
        }
    }

    private void afterCommit(SagaEvent sagaEvent, SagaTransaction transaction, SagaTaskSpec taskSpec, Runnable step) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            step.run();
            return;
        }
        TransactionUtils.executeIfCommited(() -> {
            try {
                self().executeWithoutTransaction(step);
            } catch (Exception e) { // nobody receives the error after commit
                log.error("Error check next tasks.", e);
                failHandler(transaction, sagaEvent, taskSpec, e);
            }
        }, () -> log.warn("Task was not finished, transaction is rolled back. Event: {}", sagaEvent));
    }

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void executeWithoutTransaction(Runnable step) {
        step.run();
    }

    /** Saves the result of the task. Returns keys of created next tasks. */
    @Transactional
    public Set<String> finishTask(SagaEvent sagaEvent, SagaTransaction transaction, SagaTransactionSpec transactionSpec,
                                  SagaTaskSpec taskSpec, Map<String, Object> taskContext) {
        if (!writeLog(sagaEvent, transaction, EVENT_END, taskSpec, taskContext, sagaEvent.getIteration())) {
            return Set.of();
        }
        List<SagaTaskSpec> nextTasks = taskSpec.getNext().stream().map(transactionSpec::getTask).collect(toList());
        Set<String> created = generateEvents(transaction, sagaEvent.getTypeKey(), nextTasks, taskContext);
        if (created.isEmpty()) {
            // it can be the last task: its result is the context of onFinish, also when the check is repeated
            sagaEventRepository.save(sagaEvent.setTaskContext(taskContext));
        }
        return created;
    }

    @Transactional
    public boolean finishIterableTask(SagaEvent sagaEvent, SagaTransaction transaction, SagaTaskSpec taskSpec,
                                      Map<String, Object> taskContext) {
        return sagaEvent.getIteration() != null
            && writeLog(sagaEvent, transaction, EVENT_END, taskSpec, taskContext, sagaEvent.getIteration());
    }

    @Transactional
    public boolean writeRejectLog(SagaTransaction transaction, SagaTaskSpec taskSpec) {
        return !isTaskFinished(taskSpec.getKey(), transaction.getId())
            && writeLog(new SagaEvent().setTypeKey(taskSpec.getKey()), transaction, REJECTED_BY_CONDITION, taskSpec, Map.of(), null);
    }

    private void checkLoop(SagaEvent sagaEvent, SagaTransaction transaction, SagaTransactionSpec transactionSpec, SagaTaskSpec taskSpec) {
        Integer iterationCount = firstNonNull(sagaEvent.getIterationsCount(), 0);
        Integer countEndLogs = logRepository.countByIterableLogs(transaction.getId(), sagaEvent.getTypeKey());
        log.info("Finished {} from {} tasks of {}", countEndLogs, sagaEvent.getIterationsCount(), sagaEvent.getTypeKey());
        if (countEndLogs < iterationCount) {
            return;
        }
        if (isTaskFinished(sagaEvent.getTypeKey(), transaction.getId())) {
            repeatFinishLoop(sagaEvent, transaction, transactionSpec);
            return;
        }
        SagaEvent iterableEvent = createIterableEvent(
            sagaEvent.getTransactionId(),
            sagaEvent.getParentTypeKey(),
            taskSpec,
            sagaEvent.getTaskContext(),
            countEndLogs,
            iterationCount
        );
        if (taskExecutor.continueIterableLoopCondition(taskSpec, iterableEvent, transaction)) {
            saveAndSendEvent(transaction.getTypeKey(), iterableEvent);
        } else {
            finishLoop(sagaEvent, transaction, transactionSpec, taskSpec);
        }
    }

    private void finishLoop(SagaEvent sagaEvent, SagaTransaction transaction,
                            SagaTransactionSpec transactionSpec, SagaTaskSpec taskSpec) {
        SagaEvent loopEvent = findLoopEvent(sagaEvent, transaction);
        if (loopEvent == null) { // parallel iteration has just finished the loop
            repeatFinishLoop(sagaEvent, transaction, transactionSpec);
            return;
        }
        Map<String, Object> resultTaskContext = new HashMap<>();
        if (TRUE.equals(taskSpec.getSaveTaskContext())) {
            List<Map<String, Object>> taskContexts = logRepository.getResultTaskContexts(sagaEvent.getTypeKey(), transaction.getId());
            resultTaskContext.put(LOOP_RESULT_CONTEXTS, taskContexts);
        }
        Set<String> nextTasks = executeWithRepeat(() -> self().finishTask(loopEvent, transaction, transactionSpec, taskSpec, resultTaskContext));
        checkNextTasks(sagaEvent, transaction, transactionSpec, resultTaskContext, nextTasks);
        deleteFinishedTaskEvent(loopEvent);
    }

    private void repeatFinishLoop(SagaEvent sagaEvent, SagaTransaction transaction, SagaTransactionSpec transactionSpec) {
        SagaEvent loopEvent = findLoopEvent(sagaEvent, transaction);
        Map<String, Object> context = loopEvent != null ? loopEvent.getTaskContext() :
            logRepository.getFinishLogs(transaction.getId(), List.of(sagaEvent.getTypeKey())).stream()
                .findFirst().map(SagaLog::getTaskContext).orElse(Map.of());
        checkNextTasks(sagaEvent, transaction, transactionSpec, context, Set.of());
        if (loopEvent != null) {
            deleteFinishedTaskEvent(loopEvent);
        }
    }

    private SagaEvent findLoopEvent(SagaEvent sagaEvent, SagaTransaction transaction) {
        return sagaEventRepository.findByTransactionIdAndTypeKeyAndIterationIsNull(transaction.getId(), sagaEvent.getTypeKey());
    }

    /**
     * Decides what to do next only by committed data, so it must be called without a transaction. Can be repeated.
     *
     * @param nextTasks tasks that were created by the finished task
     */
    private void checkNextTasks(SagaEvent finishedEvent, SagaTransaction transaction, SagaTransactionSpec transactionSpec,
                                Map<String, Object> taskContext, Set<String> nextTasks) {
        Set<String> finishedTasks = getFinishedTasks(transactionSpec, transaction.getId());
        rejectNotSelectedTasks(transaction, transactionSpec, finishedTasks, nextTasks);
        resendEventsForDependentTasks(transactionSpec, transaction.getId(), finishedTasks);
        if (nextTasks.isEmpty()) { // otherwise the transaction has at least one not finished task
            updateTransactionStrategy.updateTransactionStatus(finishedEvent, transaction, transactionSpec, taskContext);
        }
    }

    /**
     * All tasks that lead to this one are finished and none of them has created its event, so nobody selected it.
     * Parallel tasks can not reject it themselves: each of them sees that the other one is not finished yet.
     */
    private void rejectNotSelectedTasks(SagaTransaction transaction, SagaTransactionSpec transactionSpec,
                                        Set<String> finishedTasks, Set<String> nextTasks) {
        List<SagaTaskSpec> tasks = transactionSpec.getTasks();
        List<SagaTaskSpec> candidates = findTasksWithFinishedPrevious(tasks, finishedTasks, nextTasks);
        while (!candidates.isEmpty()) {
            // events are read after logs: finished task has already committed its next events
            Set<String> tasksWithEvents = new HashSet<>(sagaEventRepository.findTypeKeysByTransactionId(transaction.getId()));
            candidates.removeIf(it -> tasksWithEvents.contains(it.getKey()));
            for (SagaTaskSpec task : candidates) {
                executeWithRepeat(() -> self().writeRejectLog(transaction, task));
                finishedTasks.add(task.getKey());
            }
            candidates = candidates.isEmpty() ? candidates : findTasksWithFinishedPrevious(tasks, finishedTasks, nextTasks);
        }
    }

    private List<SagaTaskSpec> findTasksWithFinishedPrevious(List<SagaTaskSpec> tasks, Set<String> finishedTasks, Set<String> nextTasks) {
        return tasks.stream()
            .filter(task -> !finishedTasks.contains(task.getKey()) && !nextTasks.contains(task.getKey()))
            .filter(task -> {
                List<String> previous = tasks.stream()
                    .filter(it -> it.getNext().contains(task.getKey()))
                    .map(SagaTaskSpec::getKey)
                    .collect(toList());
                return !previous.isEmpty() && finishedTasks.containsAll(previous);
            })
            .collect(toList());
    }

    private Set<String> getFinishedTasks(SagaTransactionSpec transactionSpec, String transactionId) {
        List<String> keys = transactionSpec.getTasks().stream().map(SagaTaskSpec::getKey).collect(toList());
        return new HashSet<>(logRepository.getFinishLogsTypeKeys(transactionId, keys));
    }

    private void resendEventsForDependentTasks(SagaTransactionSpec transactionSpec, String transactionId, Set<String> finishedTasks) {
        if (!TRUE.equals(transactionSpec.getCheckDependsEventually())) {
            return;
        }
        List<String> readyTasks = transactionSpec.getTasks().stream()
            .filter(it -> !it.getDepends().isEmpty())
            .filter(it -> !finishedTasks.contains(it.getKey()) && finishedTasks.containsAll(it.getDepends()))
            .map(SagaTaskSpec::getKey)
            .collect(toList());
        if (readyTasks.isEmpty()) {
            return;
        }
        sagaEventRepository.findByTransactionIdAndTypeKeyIn(transactionId, readyTasks).stream()
            .filter(it -> it.getStatus() == WAIT_DEPENDS_TASK)
            .filter(it -> sagaEventRepository.changeStatus(it.getId(), WAIT_DEPENDS_TASK, IN_QUEUE) == 1)
            .forEach(it -> {
                it.markAsInQueue();
                eventsManager.sendEvent(transactionSpec.getKey(), it);
            });
    }

    @LogicExtensionPoint(value = "OnResendEvent")
    public void resendEvent(SagaEvent sagaEvent) {
        eventsManager.resendEvent(sagaEvent);
    }

    private DraftContext initContext(SagaEvent sagaEvent) {
        var transaction = transactionRepository.findById(sagaEvent.getTransactionId());
        var transactionSpec = transaction.flatMap(specService::findTransactionSpec);
        var taskSpec = transactionSpec.map(it -> it.getTask(sagaEvent.getTypeKey()));

        return new DraftContext(transaction, transactionSpec, taskSpec);
    }

    @SafeVarargs
    private <T> boolean isAllConditionalsValid(T context, SagaEvent sagaEvent,
                                               BiFunction<SagaEvent, T, Boolean> ...conditionals) {
        for (var condition : conditionals) {
            if (!condition.apply(sagaEvent, context)) {
                return false;
            }
        }
        return true;
    }

    private boolean isTransactionExists(SagaEvent sagaEvent, DraftContext context) {
        if (context.getTransaction().isEmpty()) {
            log.error("Transaction with id {} not found.", sagaEvent.getTransactionId());
            self().resendEvent(sagaEvent);
            return false;
        }
        return true;
    }

    private boolean isTransactionInCorrectState(SagaEvent sagaEvent, DraftContext context) {
        boolean isNew = context.getTransaction()
                .map(SagaTransaction::getSagaTransactionState)
                .map(NEW::equals).orElse(false);
        if (!isNew) {
            log.warn("Transaction in context {} in incorrect state. Event {} skipped.", context, sagaEvent);
            return false;
        }
        return true;
    }

    private boolean isCurrentTaskNotWaitForCondition(SagaEvent sagaEvent, Context context) {
        SagaTaskSpec taskSpec = context.getTaskSpec();
        SagaTransaction transaction = context.getTransaction();
        String txId = context.getTxId();

        try {
            boolean taskExecutionAllowed = taskExecutor.onCheckWaitCondition(taskSpec, sagaEvent, transaction);
            if (!taskExecutionAllowed) {
                log.info("Task will not executed. Wait condition not happened yet. Transaction id {}.", txId);
                retryService.retryForTaskWaitCondition(sagaEvent, transaction, context.getTaskSpec());
                return false;
            }
        } catch (Throwable t) {
            log.error("Task will not executed. Error during condition check. Transaction id {}.", txId);
            retryService.retry(sagaEvent, transaction, context.getTaskSpec());
            return false;
        }
        return true;
    }

    private boolean isAllDependsTaskFinished(SagaEvent sagaEvent, Context context) {
        SagaTaskSpec taskSpec = context.getTaskSpec();
        SagaTransactionSpec transactionSpec = context.getTransactionSpec();
        SagaTransaction sagaTransaction = context.getTransaction();
        String txId = context.getTxId();
        Collection<String> notFinishedTasks = getNotFinishedTasks(txId, taskSpec.getDepends());
        if (!notFinishedTasks.isEmpty()) {
            log.warn("Task will not execute. Depends tasks {} not finished. Transaction id {}.", notFinishedTasks,
                txId);
            if (TRUE.equals(transactionSpec.getCheckDependsEventually())) {
                log.debug("Depends tasks will be checked eventually after finish \"depends\" tasks. Transaction id {}.", txId);
                sagaEvent.setStatus(WAIT_DEPENDS_TASK);
                sagaEventRepository.save(sagaEvent);
                // the last of "depends" tasks could finish before the event was saved, then nobody else sends it
                if (getNotFinishedTasks(txId, taskSpec.getDepends()).isEmpty()
                    && sagaEventRepository.changeStatus(sagaEvent.getId(), WAIT_DEPENDS_TASK, IN_QUEUE) == 1) {
                    sagaEvent.markAsInQueue();
                    return true;
                }
            } else {
                retryService.retryForWaitDependsTask(sagaEvent, sagaTransaction, context.getTaskSpec());
            }
            return false;
        }
        return true;
    }

    private boolean isTaskNotSuspended(SagaEvent sagaEvent, Context context) {
        var isTaskSuspended = sagaEventRepository.findById(sagaEvent.getId()).map(SagaEvent::isSuspended).orElse(FALSE);
        return !isTaskSuspended;
    }

    private boolean isTransactionFinished(DraftContext context) {
        return context.isValidSpec()
            && context.getTransaction().map(SagaTransaction::getSagaTransactionState).filter(FINISHED::equals).isPresent();
    }

    /** The event exists after the finish of its task only when the check of next tasks was interrupted. */
    private void repeatCheckNextTasks(SagaEvent sagaEvent, Context context) {
        if (sagaEvent.getIteration() != null) {
            checkLoop(sagaEvent, context.getTransaction(), context.getTransactionSpec(), context.getTaskSpec());
        } else {
            checkNextTasks(sagaEvent, context.getTransaction(), context.getTransactionSpec(), sagaEvent.getTaskContext(), Set.of());
        }
        deleteFinishedTaskEvent(sagaEvent);
    }

    private void repeatInterruptedFinish(SagaEvent sagaEvent, Context context) {
        if (!isTaskFinished(sagaEvent.getTypeKey(), context.getTxId(), sagaEvent.getIteration())) {
            log.warn("Transaction {} is finished. Event {} skipped.", context.getTransaction(), sagaEvent);
            return;
        }
        sagaEventRepository.findById(sagaEvent.getId()).ifPresent(event -> {
            updateTransactionStrategy.repeatInterruptedFinish(event, context.getTransaction(), context.getTransactionSpec(), event.getTaskContext());
            deleteFinishedTaskEvent(event);
        });
    }

    private boolean isTaskFinished(String eventTypeKey, String txId, Integer iteration) {
        return logRepository.findFinishLogTypeKeyAndIteration(txId, eventTypeKey, iteration).isPresent();
    }

    private boolean isTaskFinished(String eventTypeKey, String txId) {
        return getNotFinishedTasks(txId, singletonList(eventTypeKey)).isEmpty();
    }

    @Override
    public void cancelSagaTransaction(String sagaTxKey) {
        SagaTransaction sagaTransaction = getById(sagaTxKey);
        sagaTransaction.setSagaTransactionState(CANCELED);
        transactionRepository.save(sagaTransaction);
    }

    @Override
    public Page<SagaTransaction> getAllNewTransaction(Pageable pageable) {
        return transactionRepository.findAllBySagaTransactionState(NEW, pageable);
    }

    @Override
    public void retrySagaEvent(String txid, String eventId) {
        SagaEvent sagaEvent = sagaEventRepository.findById(eventId)
            .orElseThrow(
                () -> entityNotFound("Event by id " + eventId + " not found"));
        // events that came while the transaction was failed were skipped
        List<SagaEvent> skippedEvents = sagaEventRepository.findByTransactionId(sagaEvent.getTransactionId()).stream()
            .filter(it -> it.isInQueue() && !it.getId().equals(eventId))
            .collect(toList());
        retryService.doResend(sagaEvent);
        skippedEvents.forEach(retryService::doResendInQueueEvent);
    }

    @Override
    public List<SagaEvent> getEventsByTransaction(String txId) {
        return sagaEventRepository.findByTransactionId(txId);
    }

    @Override
    public Optional<SagaEvent> getEventById(String eventId) {
        return sagaEventRepository.findById(eventId);
    }

    @Override
    public List<SagaLog> getLogsByTransaction(String txId) {
        return logRepository.findBySagaTransactionId(txId);
    }

    @Override
    public SagaLog getLogsByTransactionEventTypeAndLogType(String txId, String eventType, SagaLogType logType) {
        return logRepository.findBySagaTransactionIdAndEventTypeKeyAndLogTypeAndIterationIsNull(txId, eventType, logType);
    }

    @Override
    public Page<SagaTransaction> getAllTransaction(Pageable pageable) {
        return transactionRepository.findAll(pageable);
    }

    @Transactional(readOnly = true)
    @LogicExtensionPoint("FindTransactionById")
    @Override
    public Optional<SagaTransaction> findTransactionById(String id) {
        return transactionRepository.findOneById(id);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public void resendEventsByStateInQueue() {
        sagaEventRepository.findByStatus(IN_QUEUE).forEach(retryService::doResendInQueueEvent);
    }

    @Override
    public SagaTransaction getByKey(String key) {
        return transactionRepository.findByKey(key).orElseThrow(
            () -> entityNotFound("Transaction with key " + key + " not found"));
    }

    @LogicExtensionPoint("UpdateTaskContext")
    @Override
    @Transactional
    public void updateEventContext(String eventId, Map<String, Object> context) {
        sagaEventRepository.findById(eventId)
            .map(it -> it.setTaskContext(context))
            .ifPresentOrElse(sagaEventRepository::save, () -> eventNotFound(eventId));
    }

    @LogicExtensionPoint("UpdateTransactionContext")
    @Override
    @Transactional
    public void updateTransactionContext(String txId, Map<String, Object> context) {
        transactionRepository.findById(txId)
            .map(it -> it.setContext(context))
            .ifPresentOrElse(transactionRepository::save,
                () -> entityNotFound("Transaction with id " + txId + " not found"));
    }

    private void eventNotFound(String eventId) {
        log.warn("Event with id {} not found. No context will be updated.", eventId);
    }

    private void generateFirstEvents(SagaTransaction sagaTransaction, SagaTransactionSpec spec) {
        Map<String, Object> context = TRUE.equals(spec.getPropagateTransactionContextToFirstTasks()) ? sagaTransaction.getContext() : emptyMap();
        generateEvents(sagaTransaction, null, spec.getFirstTasks(), context);
    }

    private Set<String> generateEvents(SagaTransaction sagaTransaction, String parentTypeKey, List<SagaTaskSpec> sagaTaskSpecs,
                                Map<String, Object> taskContext) {
        return sagaTaskSpecs.stream()
            .map(task -> createEvent(sagaTransaction.getId(), parentTypeKey, task, taskContext))
            .filter(it -> this.saveAndSendEvent(sagaTransaction.getTypeKey(), it))
            .map(SagaEvent::getTypeKey)
            .collect(toSet());
    }

    private int generateIterableEvents(SagaTransaction sagaTransaction, String parentTypeKey, SagaTaskSpec task,
                                       Map<String, Object> taskContext) {
        String iterablePath = task.getIterableJsonPath();
        Object iterable = JsonPathUtil.getByPath(taskContext, iterablePath, task);
        Integer countOfIteration = calculateCountOfIteration(iterable, task);
        if (countOfIteration <= 0) {
            log.warn("Iterable by path {} is {}. Task {} will not be created.", iterablePath, iterable, task.getKey());
        }
        range(0, countOfIteration).forEach(iteration ->
                generateIterableEvent(sagaTransaction, parentTypeKey, task, taskContext, iteration, countOfIteration)
            );
        return countOfIteration;
    }

    private void generateIterableEvent(SagaTransaction sagaTransaction, String parentTypeKey, SagaTaskSpec task,
                                       Map<String, Object> taskContext, Integer iteration, Integer countOfIteration) {
        SagaEvent sagaEvent = createIterableEvent(sagaTransaction.getId(), parentTypeKey, task, taskContext, iteration, countOfIteration);
        saveAndSendEvent(sagaTransaction.getTypeKey(), sagaEvent);
    }

    /** Returns false when the event has already been created by a parallel or repeated step. */
    private boolean saveAndSendEvent(String txTypeKey, SagaEvent sagaEvent) {
        sagaEvent.setId(createEventId(sagaEvent));
        sagaEvent.markAsInQueue();
        boolean created = executeWithRepeat(() -> {
            if (sagaEventRepository.existsById(sagaEvent.getId())) {
                return false;
            }
            sagaEventRepository.insert(sagaEvent);
            return true;
        });
        if (created) {
            sendEventOnCommitted(txTypeKey, sagaEvent);
        }
        return created;
    }

    /** One task (or iteration) of the transaction always has the same event id, so it can not be created twice. */
    private String createEventId(SagaEvent sagaEvent) {
        return UUID.nameUUIDFromBytes(createTaskKey(sagaEvent.getTransactionId(), sagaEvent.getTypeKey(), sagaEvent.getIteration())
            .getBytes(UTF_8)).toString();
    }

    private String createTaskKey(String transactionId, String typeKey, Integer iteration) {
        return transactionId + ":" + typeKey + (iteration == null ? "" : ":" + iteration);
    }

    private SagaEvent createIterableEvent(String sagaTransactionId, String parentTypeKey, SagaTaskSpec task,
                                          Map<String, Object> taskContext, Integer iteration, Integer countOfIteration) {
        return createEvent(sagaTransactionId, parentTypeKey, task, taskContext)
            .setIteration(iteration)
            .setIterationsCount(countOfIteration);
    }


    private SagaEvent createEvent(String sagaTransactionId, String parentTypeKey, SagaTaskSpec task, Map<String, Object> taskContext) {
        String tenantKey = tenantUtils.getTenantKey();
        return new SagaEvent().setTypeKey(task.getKey())
            .setParentTypeKey(parentTypeKey)
            .setTenantKey(tenantKey)
            .setCreateDate(Instant.now(clock))
            .setTaskContext(taskContext)
            .setTransactionId(sagaTransactionId);
    }

    private Integer calculateCountOfIteration(Object iterable, SagaTaskSpec task) {
        if (isNull(iterable)) {
            Integer defaultIterationsCount = task.getDefaultIterationsCount();
            return defaultIterationsCount == null ? 0 : defaultIterationsCount;
        } else if (iterable instanceof Number) {
            return ((Number) iterable).intValue();
        } else if (iterable instanceof Collection) {
            return ((Collection<?>) iterable).size();
        } else {
            log.error("Iterable should be Number or Collection. But it is {}", iterable.getClass());
            throw new IllegalArgumentException("Iterable should be Number or Collection");
        }
    }

    private void failHandler(SagaTransaction transaction, SagaEvent sagaEvent, SagaTaskSpec taskSpec, Exception e) {
        exceptionFailHandler(sagaEvent, e);

        if (taskSpec.getRetryPolicy() == RETRY) {
            log.info("Using retry strategy.");
            retryService.retry(sagaEvent, transaction, taskSpec);
        } else if (taskSpec.getRetryPolicy() == ROLLBACK) {
            log.info("Using rollback strategy.");
            // TODO implement rollback strategy
            throw new NotImplementedException("Rollback strategy unimplemented now.");
        }
    }

    private void exceptionFailHandler(SagaEvent sagaEvent, Exception e) {
        SagaEventError error = new SagaEventError().setDescription(e.getMessage());
        if (e instanceof BusinessException) {
            BusinessException be = (BusinessException) e;
            error.setCode(be.getCode());
        } else {
            error.setCode(GENERAL_ERROR_CODE);
        }
        sagaEvent.setError(error);
        sagaEventRepository.save(sagaEvent);
    }

    private Set<String> getNotFinishedTasks(String sagaTxId, List<String> taskKeys) {
        if (taskKeys.isEmpty()) {
            return emptySet();
        }

        Set<String> finished = new HashSet<>(logRepository.getFinishLogsTypeKeys(sagaTxId, taskKeys));
        log.debug("Finished tasks {} by keys {}", finished, taskKeys);
        Set<String> depends = new HashSet<>(taskKeys);
        depends.removeAll(finished);
        return depends;
    }

    /** Returns false when the same log already exists. */
    private boolean writeLog(SagaEvent sagaEvent,
                          SagaTransaction transaction,
                          SagaLogType eventType,
                          SagaTaskSpec taskSpec,
                          Map<String, Object> taskContext,
                          Integer iteration) {
        SagaLog sagaLog = new SagaLog().setLogType(eventType)
            .setCreateDate(Instant.now(clock))
            .setEventTypeKey(sagaEvent.getTypeKey())
            .setIteration(iteration)
            .setIterationsCount(sagaEvent.getIterationsCount())
            .setSagaTransaction(transaction);

        if (eventType != EVENT_START) {
            sagaLog.setFinishKey(createTaskKey(transaction.getId(), sagaEvent.getTypeKey(), iteration));
        }

        if (TRUE.equals(taskSpec.getSaveTaskContext())) {
            sagaLog.setTaskContext(taskContext);
        }

        List<SagaLog> logs = logRepository.findLogs(eventType, transaction, sagaEvent.getTypeKey(), iteration);
        if (logs.isEmpty()) {
            logRepository.save(sagaLog);
            log.info("Write saga log {}", sagaLog);
        } else {
            log.warn("Saga logs already exist: {}", logs);
        }
        return logs.isEmpty();
    }

    private SagaTransaction getById(String sagaTxKey) {
        return transactionRepository.findById(sagaTxKey)
            .orElseThrow(() -> entityNotFound("Transaction by id " + sagaTxKey + " not found"));
    }

    private EntityNotFoundException entityNotFound(String message) {
        return new EntityNotFoundException(message);
    }

    public void setClock(Clock clock) {
        this.clock = clock;
    }

    private void sendEventOnCommitted(String txTypeKey, SagaEvent event) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            TransactionUtils.executeIfCommited(
                () -> eventsManager.sendEvent(txTypeKey, event),
                () -> log.warn("Event was not sent due to the parent task's failed completion. Event: {}", event)
            );
        } else {
            log.warn("Send event without transaction synchronization. ID: {}", event.getId());
            eventsManager.sendEvent(txTypeKey, event);
        }
    }

    private SagaServiceImpl self() {
        return sagaServiceProvider.get();
    }

    @Data
    @AllArgsConstructor
    public static class Context {
        private SagaTransaction transaction;
        private SagaTransactionSpec transactionSpec;
        private SagaTaskSpec taskSpec;

        public String getTxId() {
            return transaction.getId();
        }
    }

    @Data
    @AllArgsConstructor
    private static class DraftContext {
        private Optional<SagaTransaction> transaction;
        private Optional<SagaTransactionSpec> transactionSpec;
        private Optional<SagaTaskSpec> taskSpec;

        public boolean isValidSpec() {
            return transactionSpec.isPresent() && taskSpec.isPresent();
        }

        public Context createContext() {
            return new Context(transaction.get(), transactionSpec.get(), taskSpec.get());
        }
    }

}
