package com.payforge.payment;

/**
 * The "data" part of an outbox event: the payment as it is now and, for refund events, the refund.
 * Nothing secret is in here (cards appear as brand + last 4), so it can safely leave the system in webhooks.
 */
record PaymentEventData(PaymentResponse payment, RefundResponse refund) {
}
