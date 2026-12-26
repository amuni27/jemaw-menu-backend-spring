package com.agafari.com.service;

import com.agafari.com.jpa.repository.OwnerActivityEventRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * AGF-S2-67: deletes owner history older than 12 months. Daily (03:20 UTC by default, {@code app.owner-activity.cleanup-cron};
 * "-" disables it), whether or not the billing jobs are on. Safe to run twice or on several servers.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class OwnerActivityCleanup {

    private final OwnerActivityEventRepository events;

    @Scheduled(cron = "${app.owner-activity.cleanup-cron:0 20 3 * * *}", zone = "UTC")
    @Transactional
    public void run() {
        int deleted = events.deleteOlderThan12Months();
        if (deleted > 0) log.info("event=owner_activity.cleanup deleted={}", deleted);
    }
}
