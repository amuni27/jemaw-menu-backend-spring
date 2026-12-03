package com.agafari.com.billing.port;

import java.util.List;

/**
 * AGF SUB-R5-06: a provider listing that couldn't cover its whole window, because it hit the record ceiling, a page came back
 * inconsistent, or an entry couldn't be read. {@link #partial()} holds what was found, which is still discovery only. The gap
 * must be recorded and surfaced: an incomplete listing is never a successful reconciliation, and never proof of missing money.
 */
public final class ListingIncompleteException extends RuntimeException {

    private final transient List<ProviderRecord> partial;

    public ListingIncompleteException(String reason, List<ProviderRecord> partial) {
        super(reason);
        this.partial = List.copyOf(partial);
    }

    public List<ProviderRecord> partial() {
        return partial;
    }
}
