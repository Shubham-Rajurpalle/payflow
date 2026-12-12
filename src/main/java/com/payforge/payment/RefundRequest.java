package com.payforge.payment;

import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

/**
 * Body of POST /api/v1/payments/{id}/refunds.
 *
 * @param amountPaise how much to return; leave it out to refund everything that is left
 * @param reason optional note for the merchant's own records
 */
record RefundRequest(@Positive Long amountPaise, @Size(max = 255) String reason) {
}
