package com.payforge.payment;

import java.time.Instant;
import java.util.UUID;

import org.hibernate.annotations.Immutable;
import org.hibernate.annotations.UuidGenerator;
import org.springframework.data.annotation.CreatedDate;
import org.springframework.data.jpa.domain.support.AuditingEntityListener;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EntityListeners;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

/**
 * One row per status change of a payment: an audit trail that answers "when did
 * this become CAPTURED, and what was it before?".
 *
 * It does not extend BaseEntity because it is append-only: a row is written once
 * and never changed, so it needs no updated_at and no version.
 */
@Entity
@Table(name = "payment_status_history")
// Tells Hibernate these rows never change: it skips change detection for them
// and refuses any UPDATE.
@Immutable
@EntityListeners(AuditingEntityListener.class)
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class PaymentStatusHistory {

	@Id
	@UuidGenerator(style = UuidGenerator.Style.VERSION_7)
	@Column(nullable = false, updatable = false)
	private UUID id;

	@ManyToOne(fetch = FetchType.LAZY, optional = false)
	@JoinColumn(name = "payment_id", nullable = false, updatable = false)
	private Payment payment;

	/** Null only on the first row, written when the payment is created. */
	@Enumerated(EnumType.STRING)
	@Column(name = "from_status", updatable = false, length = 32)
	private PaymentStatus fromStatus;

	@Enumerated(EnumType.STRING)
	@Column(name = "to_status", nullable = false, updatable = false, length = 32)
	private PaymentStatus toStatus;

	@Column(updatable = false, length = 255)
	private String reason;

	@CreatedDate
	@Column(name = "created_at", nullable = false, updatable = false)
	private Instant createdAt;

	// Package-private: only Payment (same package) can create history rows, and it
	// does so only from inside a checked transition.
	PaymentStatusHistory(Payment payment, PaymentStatus fromStatus, PaymentStatus toStatus, String reason) {
		this.payment = payment;
		this.fromStatus = fromStatus;
		this.toStatus = toStatus;
		this.reason = reason;
	}

}
