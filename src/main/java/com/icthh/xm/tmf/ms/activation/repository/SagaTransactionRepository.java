package com.icthh.xm.tmf.ms.activation.repository;

import com.icthh.xm.tmf.ms.activation.domain.SagaTransaction;
import com.icthh.xm.tmf.ms.activation.domain.SagaTransactionState;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

public interface SagaTransactionRepository extends JpaRepository<SagaTransaction, String> {

    Page<SagaTransaction> findAllBySagaTransactionState(SagaTransactionState sagaTransactionState, Pageable pageable);

    long countByCreateDateBeforeAndSagaTransactionState(Instant date, SagaTransactionState state);

    @Transactional
    @Modifying
    @Query("UPDATE SagaTransaction t SET t.sagaTransactionState = 'FINISHED' WHERE t.id = :id AND t.sagaTransactionState = 'NEW'")
    int markAsFinished(@Param("id") String id);

    Optional<SagaTransaction> findByKey(String key);

    Optional<SagaTransaction> findOneById(String id);

    List<SagaTransaction> findByParentTxId(String parentTxId);

    List<SagaTransaction> findByParentEventId(String parentEventId);
}
