package com.agafari.com.subscription;

/**
 * AGF SUB-R5-04-B (AD-13): after a configuration change, every provider subscription whose model the change discontinued
 * (or re-enabled) is brought in line with the provider. Requested inside the change's own transaction, so it is durable.
 */
public interface DiscontinuedRenewalSweep {

    void request(int configVersion);
}
