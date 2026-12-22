package com.icthh.xm.tmf.ms.activation.repository;

import com.icthh.xm.tmf.ms.activation.domain.SagaEvent;

import java.util.List;

public interface SagaEventCustomRepository {

    /**
     * Inserts new events in one transaction. Unlike save() does not select each event before insert.
     */
    void insertAll(List<SagaEvent> newEvents);

    /**
     * Deletes the event by one query. Unlike deleteById() does not select the event before delete.
     *
     * @return count of deleted events
     */
    int deleteEventById(String id);
}
