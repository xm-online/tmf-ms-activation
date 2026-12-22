package com.icthh.xm.tmf.ms.activation.repository;

import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;
import com.icthh.xm.tmf.ms.activation.domain.SagaTransaction;
import com.icthh.xm.tmf.ms.activation.domain.SagaTransactionState;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

public interface SagaTransactionRepository extends JpaRepository<SagaTransaction, String> {

    Page<SagaTransaction> findAllBySagaTransactionState(SagaTransactionState sagaTransactionState, Pageable pageable);

    long countByCreateDateBeforeAndSagaTransactionState(Instant date, SagaTransactionState state);

    /** Returns 1 only for the caller that has really changed the state. */
    @Transactional
    @Modifying
    @Query("UPDATE SagaTransaction t SET t.sagaTransactionState = :to WHERE t.id = :id AND t.sagaTransactionState = :from")
    int changeState(@Param("id") String id, @Param("from") SagaTransactionState from, @Param("to") SagaTransactionState to);

    /**
     * Chooses one event that finishes the transaction. The same event can do it again after an error or restart.
     * Column finish_event_id is not mapped, so save() of the entity never overwrites it.
     */
    @Transactional
    @Modifying
    @Query(nativeQuery = true, value = "UPDATE saga_transaction SET finish_event_id = :eventId " +
        "WHERE id = :id AND saga_transaction_state = 'NEW' AND (finish_event_id IS NULL OR finish_event_id = :eventId)")
    int chooseFinishEvent(@Param("id") String id, @Param("eventId") String eventId);

    @Query(nativeQuery = true, value = "SELECT COUNT(*) FROM saga_transaction WHERE id = :id AND finish_event_id = :eventId")
    long countByFinishEvent(@Param("id") String id, @Param("eventId") String eventId);

    Optional<SagaTransaction> findByKey(String key);

    Optional<SagaTransaction> findOneById(String id);

    List<SagaTransaction> findByParentTxId(String parentTxId);

    List<SagaTransaction> findByParentEventId(String parentEventId);
}
