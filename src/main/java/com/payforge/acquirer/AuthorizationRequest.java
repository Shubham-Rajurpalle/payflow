package com.payforge.acquirer;

/**
 * @param reference our idempotency reference for this authorization (see AcquirerClient)
 * @param amountPaise the amount to reserve, in paise
 * @param currency ISO 4217 code
 */
public record AuthorizationRequest(String reference, long amountPaise, String currency, CardDetails card) {
}
