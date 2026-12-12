package com.payforge.settlement;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

public record SettlementRecord(UUID id, String reference, UUID paymentId, UUID merchantId, SettlementStatus status,
		Long expectedAmountPaise, Long fileAmountPaise, Long feePaise, Long netPaise, LocalDate dueDate, Instant createdAt,
		Instant updatedAt) {
}
