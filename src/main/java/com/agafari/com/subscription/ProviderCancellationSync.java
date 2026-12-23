package com.agafari.com.subscription;

/**
 * AGF SUB-R5-04-A: what the scheduling service needs from billing to keep a PROVIDER subscription's scheduled end at the
 * provider in step with the owner's cancellation, without depending on billing classes.
 */
public interface ProviderCancellationSync {

    /**
     * Inside the caller's transaction, under its restaurant lock: durably asks for the provider's scheduled end of {@code
     * subscriptionId} to follow the local intent (an open {@code CANCEL} change or none), read again when the request runs.
     * Does nothing for a row that isn't a provider subscription.
     */
    void request(String subscriptionId);
}
