package com.icthh.xm.tmf.ms.activation.repository;

import com.icthh.xm.tmf.ms.activation.domain.SagaEvent;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

public class SagaEventCustomRepositoryImpl implements SagaEventCustomRepository {

    @PersistenceContext
    private EntityManager entityManager;

    @Override
    @Transactional
    public void insertAll(List<SagaEvent> newEvents) {
        newEvents.forEach(entityManager::persist);
    }

    @Override
    @Transactional
    public int deleteEventById(String id) {
        int deleted = entityManager.createQuery("DELETE FROM SagaEvent se WHERE se.id = :id")
            .setParameter("id", id)
            .executeUpdate();
        // the event may be loaded in the current transaction, without detach hibernate tries to update the deleted row
        entityManager.detach(entityManager.getReference(SagaEvent.class, id));
        return deleted;
    }
}
