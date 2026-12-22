package com.icthh.xm.tmf.ms.activation.repository;

import org.springframework.data.jpa.repository.Modifying;
import org.springframework.transaction.annotation.Transactional;
import com.icthh.xm.tmf.ms.activation.domain.SagaEvent;
import com.icthh.xm.tmf.ms.activation.domain.SagaEvent.SagaEventStatus;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface SagaEventRepository extends JpaRepository<SagaEvent, String>, JpaSpecificationExecutor<SagaEvent>,
    SagaEventInsertRepository {
    List<SagaEvent> findByStatus(SagaEventStatus status);

    List<SagaEvent> findByTransactionId(String txId);

    @Query("SELECT se.typeKey FROM SagaEvent se WHERE se.transactionId = :transactionId")
    List<String> findTypeKeysByTransactionId(@Param("transactionId") String transactionId);

    Optional<SagaEvent> findByTransactionIdAndTypeKey(String transactionId, String typeKey);

    SagaEvent findByTransactionIdAndTypeKeyAndIterationIsNull(String transactionId, String typeKey);

    /** Returns 1 only for the caller that has really changed the status. */
    @Transactional
    @Modifying
    @Query("UPDATE SagaEvent e SET e.status = :to WHERE e.id = :id AND e.status = :from")
    int changeStatus(@Param("id") String id, @Param("from") SagaEventStatus from, @Param("to") SagaEventStatus to);

    /** The task is finished, but the node stopped before it checked what to do next. */
    @Query("SELECT e FROM SagaEvent e WHERE e.status IN :statuses AND EXISTS (SELECT l.id FROM SagaLog l " +
        "WHERE l.sagaTransaction.id = e.transactionId AND l.eventTypeKey = e.typeKey " +
        "AND (l.logType = 'REJECTED_BY_CONDITION' OR l.logType = 'EVENT_END') " +
        "AND (l.iteration = e.iteration OR (l.iteration IS NULL AND e.iteration IS NULL)))")
    List<SagaEvent> findEventsOfFinishedTasks(@Param("statuses") Collection<SagaEventStatus> statuses);

    long countByStatus(SagaEventStatus status);

    long countByStatusAndCreateDateBefore(SagaEventStatus status, Instant date);

    List<SagaEvent> findByTransactionIdAndTypeKeyIn(String transactionId, Collection<String> dependentTasks);
}
