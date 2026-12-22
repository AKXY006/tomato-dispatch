package com.tomato.dispatch.support;

public enum DelayReason {
    NONE,
    PAYMENT_PENDING,
    PAYMENT_FAILED,
    PREP_DELAY,
    NO_RIDER_AVAILABLE,
    RIDER_DELAY,
    CANCELLED,
    NOT_FOUND
}
