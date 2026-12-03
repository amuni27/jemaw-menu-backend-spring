package com.agafari.com.billing.port;

/** AGF SUB-R5-07 (S-B): a re-fetched refund's outcome. {@code PENDING} is unresolved, never a failure. */
public enum ProviderRefundStatus { SUCCEEDED, FAILED, PENDING }
