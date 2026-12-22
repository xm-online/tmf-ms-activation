package com.icthh.xm.tmf.ms.activation.service;

import com.icthh.xm.commons.lep.api.LepManagementService;
import com.icthh.xm.commons.tenant.TenantContextHolder;
import com.icthh.xm.commons.tenant.TenantContextUtils;
import com.icthh.xm.tmf.ms.activation.ActivationApp;
import com.icthh.xm.tmf.ms.activation.config.SecurityBeanOverrideConfiguration;
import com.icthh.xm.tmf.ms.activation.config.SelfInjectionConfiguration;
import com.icthh.xm.tmf.ms.activation.domain.SagaEvent;
import com.icthh.xm.tmf.ms.activation.domain.SagaTransaction;
import com.icthh.xm.tmf.ms.activation.domain.SagaTransactionState;
import com.icthh.xm.tmf.ms.activation.domain.spec.SagaTaskSpec;
import com.icthh.xm.tmf.ms.activation.events.EventsSender;
import com.icthh.xm.tmf.ms.activation.events.bindings.EventHandler;
import com.icthh.xm.tmf.ms.activation.repository.SagaEventRepository;
import com.icthh.xm.tmf.ms.activation.repository.SagaTransactionRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Lazy;
import org.springframework.context.annotation.Primary;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import static com.icthh.xm.tmf.ms.activation.domain.SagaTransactionState.FINISHED;
import static com.icthh.xm.tmf.ms.activation.domain.SagaTransactionState.NEW;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Tasks of one transaction are handled by different threads and finish at the same moment.
 */
@SpringBootTest(classes = {
    SagaParallelIntTest.ParallelConfiguration.class,
    ActivationApp.class,
    SecurityBeanOverrideConfiguration.class,
    SelfInjectionConfiguration.class
})
public class SagaParallelIntTest {

    private static final int SAGA_COUNT = 30;
    private static final String SPEC = """
        transactions:
        - key: LAST-TASKS
          retryOnFinish: true
          tasks: [{key: FIRST, next: [A, B]}, {key: A}, {key: B}]
        - key: DEPENDS
          checkDependsEventually: true
          tasks: [{key: FIRST, next: [A, B]}, {key: A}, {key: B}, {key: LAST, depends: [A, B]}]
        - key: ITERABLE
          tasks: [{key: FIRST, next: [LOOP]}, {key: LOOP, iterable: true, iterableJsonPath: $.items, next: [LAST]}, {key: LAST}]
        - key: REJECT
          checkDependsEventually: true
          dependsStrategy: ALL_EXECUTED_OR_REJECTED
          tasks: [{key: FIRST, next: [A, B]}, {key: A, next: [X, LAST]}, {key: B, next: [X, LAST]}, {key: X}, {key: LAST}, {key: D, depends: [X]}]
        - key: SUSPENDABLE
          retryOnFinish: true
          tasks: [{key: WAIT, isSuspendable: true}]
        """;

    private static final Map<String, CyclicBarrier> BARRIERS = new ConcurrentHashMap<>();
    private static final Map<String, AtomicInteger> EXECUTIONS = new ConcurrentHashMap<>();
    private static final AtomicInteger EVENTS_IN_PROGRESS = new AtomicInteger();
    private static volatile boolean nodeStopped;

    @Autowired
    private SagaService sagaService;
    @Autowired
    private RetryService retryService;
    @Autowired
    private SagaSpecService specService;
    @Autowired
    private SagaTransactionRepository transactionRepository;
    @Autowired
    private SagaEventRepository eventRepository;
    @Autowired
    private TenantContextHolder tenantContextHolder;
    @Autowired
    private LepManagementService lepManager;

    @BeforeEach
    public void before() {
        initContext();
        specService.onRefresh("/config/tenants/TEST_TENANT/activation/activation-spec.yml", SPEC);
        BARRIERS.clear();
        EXECUTIONS.clear();
        nodeStopped = false;
    }

    @AfterEach
    public void after() {
        lepManager.endThreadContext();
        tenantContextHolder.getPrivilegedContext().destroyCurrentContext();
    }

    @Test
    public void transactionIsFinishedOnceWhenLastTasksFinishTogether() {
        runAndCheck("LAST-TASKS", "A", "B", "onFinish");
    }

    @Test
    public void dependentTaskIsExecutedWhenDependsFinishTogether() {
        runAndCheck("DEPENDS", "LAST", "onFinish");
    }

    @Test
    public void loopIsFinishedOnceWhenIterationsFinishTogether() {
        runAndCheck("ITERABLE", "LAST", "onFinish");
    }

    @Test
    public void taskIsRejectedWhenAllBranchesRejectItTogether() {
        runAndCheck("REJECT", "LAST", "D", "onFinish");
    }

    @Test
    public void transactionIsFinishedAfterRestartWhenNodeStoppedAfterCommitOfLastTask() {
        SagaTransaction saga = createSaga("SUSPENDABLE");
        waitForEvents();
        String eventId = eventRepository.findByTransactionId(saga.getId()).get(0).getId();

        nodeStopped = true;
        assertThrows(NodeStoppedError.class, () -> sagaService.continueTask(eventId, new HashMap<>()));
        assertEquals(NEW, getState(saga));

        nodeStopped = false;
        retryService.rescheduleAllEvents();
        waitForEvents();
        assertEquals(FINISHED, getState(saga));
        assertEquals(1, countExecutions(saga, "WAIT"));
        assertEquals(1, countExecutions(saga, "onFinish"));
    }

    private void runAndCheck(String typeKey, String... executedOnce) {
        List<SagaTransaction> sagas = new ArrayList<>();
        for (int i = 0; i < SAGA_COUNT; i++) {
            sagas.add(createSaga(typeKey));
        }
        waitForEvents();

        assertEquals(0, sagas.stream().filter(it -> getState(it) != FINISHED).count(), "not finished transactions");
        for (SagaTransaction saga : sagas) {
            for (String key : executedOnce) {
                assertEquals(1, countExecutions(saga, key), key);
            }
            assertEquals(List.of(), eventRepository.findByTransactionId(saga.getId()));
        }
    }

    private SagaTransaction createSaga(String typeKey) {
        return sagaService.createNewSaga(new SagaTransaction().setTypeKey(typeKey).setContext(new HashMap<>()));
    }

    private SagaTransactionState getState(SagaTransaction saga) {
        return transactionRepository.findById(saga.getId()).orElseThrow().getSagaTransactionState();
    }

    private static int countExecutions(SagaTransaction saga, String key) {
        return EXECUTIONS.getOrDefault(saga.getId() + key, new AtomicInteger()).get();
    }

    private static void addExecution(SagaTransaction saga, String key) {
        EXECUTIONS.computeIfAbsent(saga.getId() + key, it -> new AtomicInteger()).incrementAndGet();
    }

    private void waitForEvents() {
        try {
            // next event is always sent before the current one is completed
            while (EVENTS_IN_PROGRESS.get() > 0) {
                Thread.sleep(10);
            }
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
        initContext();
    }

    private void initContext() {
        TenantContextUtils.setTenant(tenantContextHolder, "TEST_TENANT");
        lepManager.beginThreadContext();
    }

    private static class NodeStoppedError extends Error {
    }

    public static class ParallelConfiguration {

        @Bean(destroyMethod = "shutdownNow")
        public ExecutorService sagaPartitions() {
            return Executors.newFixedThreadPool(8);
        }

        @Primary
        @Bean
        public EventsSender eventsSender(@Lazy EventHandler eventHandler, ExecutorService sagaPartitions) {
            return new EventsSender() {
                @Override
                public void sendEvent(String typeKey, SagaEvent sagaEvent) {
                    EVENTS_IN_PROGRESS.incrementAndGet();
                    sagaPartitions.submit(() -> {
                        try {
                            eventHandler.onEvent(sagaEvent, "TEST_TENANT");
                        } finally {
                            EVENTS_IN_PROGRESS.decrementAndGet();
                        }
                    });
                }

                @Override
                public void resendEvent(SagaEvent sagaEvent) {
                    throw new IllegalStateException("Unexpected resend of " + sagaEvent);
                }
            };
        }

        @Primary
        @Bean
        public SagaTaskExecutor sagaTaskExecutor() {
            return new SagaTaskExecutor() {
                @Override
                public Map<String, Object> executeTask(SagaTaskSpec task, SagaEvent sagaEvent, SagaTransaction saga, Continuation continuation) {
                    addExecution(saga, task.getKey());
                    if (task.getNext().contains("X")) {
                        task.setNext(new ArrayList<>(List.of("LAST")));
                    }
                    if (List.of("A", "B").contains(task.getKey())) {
                        waitForOthers(saga, 2);
                    } else if ("LOOP".equals(task.getKey())) {
                        waitForOthers(saga, 4);
                    }
                    return new HashMap<>(Map.of("items", List.of(1, 2, 3, 4)));
                }

                @Override
                public void onFinish(SagaTransaction saga, Map<String, Object> taskContext) {
                    if (nodeStopped) {
                        throw new NodeStoppedError();
                    }
                    addExecution(saga, "onFinish");
                }

                @Override
                public boolean onCheckWaitCondition(SagaTaskSpec task, SagaEvent sagaEvent, SagaTransaction saga) {
                    return true;
                }

                @Override
                public boolean continueIterableLoopCondition(SagaTaskSpec task, SagaEvent sagaEvent, SagaTransaction saga) {
                    return false;
                }
            };
        }

        private static void waitForOthers(SagaTransaction saga, int count) {
            try {
                BARRIERS.computeIfAbsent(saga.getId(), it -> new CyclicBarrier(count)).await(1, TimeUnit.SECONDS);
            } catch (TimeoutException | BrokenBarrierException e) {
                // other tasks have no free thread now, the scenario is checked by other transactions
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        }
    }
}
