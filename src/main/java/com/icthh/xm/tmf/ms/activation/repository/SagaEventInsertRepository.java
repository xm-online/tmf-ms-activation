package com.icthh.xm.tmf.ms.activation.repository;

import com.icthh.xm.tmf.ms.activation.domain.SagaEvent;

public interface SagaEventInsertRepository {

    /**
     * Only inserts. Unlike save(), fails when a parallel task has already created the event with the same id,
     * instead of overwriting it.
     */
    SagaEvent insert(SagaEvent sagaEvent);
}
