package com.agafari.com.dto.response;

import java.time.Instant;
import java.util.List;

/** AGF-S2-67: one page of a restaurant's owner history, newest first. */
public record OwnerActivityPage(List<Item> items, int page, int size, long total) {

    public record Item(String id, Instant occurredAt, String actorLabel, String action, String targetType, String targetId,
                       String targetName, String oldValue, String newValue) {
    }
}
