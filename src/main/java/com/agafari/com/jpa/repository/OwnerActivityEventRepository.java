package com.agafari.com.jpa.repository;

import com.agafari.com.jpa.entity.OwnerActivityEvent;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;

import java.util.Collection;

/** AGF-S2-67: insert, read, and the 12-month cleanup only. */
public interface OwnerActivityEventRepository extends Repository<OwnerActivityEvent, String> {

    OwnerActivityEvent save(OwnerActivityEvent event);

    Page<OwnerActivityEvent> findByBusinessIdOrderByOccurredAtDescIdDesc(String businessId, Pageable pageable);

    Page<OwnerActivityEvent> findByBusinessIdAndActionInOrderByOccurredAtDescIdDesc(String businessId, Collection<String> actions, Pageable pageable);

    /** The same limit and clock as the database rule in V27. */
    @Modifying
    @Query(value = "delete from owner_activity_event where occurred_at < now() - interval '12 months'", nativeQuery = true)
    int deleteOlderThan12Months();
}
