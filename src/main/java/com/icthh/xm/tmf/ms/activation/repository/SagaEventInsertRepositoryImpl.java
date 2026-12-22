package com.icthh.xm.tmf.ms.activation.repository;

import com.icthh.xm.tmf.ms.activation.domain.SagaEvent;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.springframework.transaction.annotation.Transactional;

public class SagaEventInsertRepositoryImpl implements SagaEventInsertRepository {

    @PersistenceContext
    private EntityManager entityManager;

    @Override
    @Transactional
    public SagaEvent insert(SagaEvent sagaEvent) {
        entityManager.persist(sagaEvent);
        entityManager.flush();
        return sagaEvent;
    }
}
