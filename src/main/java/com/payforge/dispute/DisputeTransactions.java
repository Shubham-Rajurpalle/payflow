package com.payforge.dispute;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.payforge.common.error.ConflictException;
import com.payforge.common.error.NotFoundException;
import com.payforge.common.error.ValidationException;
import com.payforge.payment.PaymentService;
import com.payforge.payment.PaymentService.DisputedPayment;

import lombok.RequiredArgsConstructor;

/**
 * The transactional steps of a dispute's life. Each method is one short transaction that moves the dispute AND the
 * payment together: there is never a DISPUTED payment without a dispute, nor a dispute whose payment did not move.
 *
 * Lock order is always dispute row, then payment row. (Opening takes only the payment row: nobody else can hold the
 * dispute row of a dispute that does not exist yet.) A fixed order is what keeps two transactions from waiting on each
 * other forever.
 */
@Service
@RequiredArgsConstructor
class DisputeTransactions {

	static final RowMapper<Dispute> MAPPER = (rs, n) -> new Dispute(rs.getObject("id", UUID.class),
			rs.getString("external_id"), rs.getObject("payment_id", UUID.class), rs.getObject("merchant_id", UUID.class),
			rs.getLong("amount_paise"), DisputeReason.valueOf(rs.getString("reason")),
			DisputeStatus.valueOf(rs.getString("status")), rs.getTimestamp("respond_by").toInstant(),
			rs.getString("evidence"), rs.getTimestamp("evidence_at") == null ? null : rs.getTimestamp("evidence_at").toInstant(),
			rs.getTimestamp("decided_at") == null ? null : rs.getTimestamp("decided_at").toInstant(),
			rs.getTimestamp("created_at").toInstant());

	private final JdbcTemplate jdbc;

	private final PaymentService payments;

	private final Clock clock;

	private final DisputeProperties properties;

	private OffsetDateTime now() {
		return OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
	}

	/**
	 * @param merchantScope when not null, the payment must belong to this merchant (the dev simulator acts for the
	 * logged-in merchant only); the real bank channel passes null
	 */
	@Transactional
	Dispute open(DisputeNotification n, UUID merchantScope) {
		// Claim the bank's id FIRST. Two copies of one notification racing: the second INSERT waits for the first to
		// finish, then does nothing (ON CONFLICT) and we return the dispute that already exists. A new row is built
		// straight from the payment, so merchant and default amount cannot be wrong. The ownership test is IN the
		// SELECT: someone else's payment looks exactly like a missing one (404), before any state or conflict can leak.
		Optional<UUID> created = jdbc.query("""
				INSERT INTO disputes (external_id, payment_id, merchant_id, amount_paise, reason, status, respond_by)
				SELECT ?, p.id, p.merchant_id, COALESCE(?, p.amount_paise), ?, 'OPEN', ?
				FROM payments p WHERE p.id = ? AND (?::uuid IS NULL OR p.merchant_id = ?::uuid)
				ON CONFLICT (external_id) DO NOTHING
				RETURNING id
				""", (rs, i) -> rs.getObject("id", UUID.class), n.externalId(), n.amountPaise(), n.reason().name(),
				now().plus(properties.respondWithin()), n.paymentId(), merchantScope, merchantScope).stream().findFirst();
		if (created.isEmpty()) {
			Dispute existing = jdbc.query("SELECT * FROM disputes WHERE external_id = ?", MAPPER, n.externalId())
				.stream()
				.findFirst()
				.orElseThrow(() -> new NotFoundException("Payment")); // no row inserted and none existing: no such payment
			if (merchantScope != null && !merchantScope.equals(existing.merchantId())) {
				throw new NotFoundException("Payment");
			}
			return existing;
		}
		// Moves the payment to DISPUTED (409 when it is not paid yet or is already disputed): an exception here
		// rolls the INSERT above back too.
		DisputedPayment payment = payments.dispute(n.paymentId());
		if (merchantScope != null && !merchantScope.equals(payment.merchantId())) {
			throw new NotFoundException("Payment");
		}
		if (n.amountPaise() != null && n.amountPaise() > payment.amountPaise()) {
			throw new ValidationException("dispute_amount_too_high", "The disputed amount is more than the payment");
		}
		return load(created.get());
	}

	@Transactional
	Dispute submitEvidence(UUID merchantId, UUID disputeId, String evidence) {
		Dispute d = lock(disputeId, merchantId);
		if (d.status() != DisputeStatus.OPEN) {
			throw new ConflictException("dispute_not_open",
					"Evidence can only be submitted while the dispute is OPEN, and it is " + d.status());
		}
		if (!clock.instant().isBefore(d.respondBy())) {
			// The 7 days are over; the scheduler will mark it LOST. Telling the merchant now is kinder than silently accepting.
			throw new ConflictException("dispute_response_expired", "The time to respond to this dispute has passed");
		}
		jdbc.update("""
				UPDATE disputes SET evidence = ?, evidence_at = ?, status = 'SUBMITTED', updated_at = now() WHERE id = ?
				""", evidence, now(), disputeId);
		return load(disputeId);
	}

	/** The bank's verdict. Same verdict twice is fine (banks resend); a different one is a conflict. */
	@Transactional
	Dispute decide(UUID disputeId, boolean won, UUID merchantScope) {
		Dispute d = lock(disputeId, merchantScope);
		DisputeStatus verdict = won ? DisputeStatus.WON : DisputeStatus.LOST;
		if (d.status().isFinished()) {
			if (d.status() == verdict) {
				return d;
			}
			throw new ConflictException("dispute_already_decided", "This dispute was already decided: " + d.status());
		}
		if (won && d.status() != DisputeStatus.SUBMITTED) {
			throw new ConflictException("dispute_no_evidence", "A dispute can only be won after evidence was submitted");
		}
		return finish(d, verdict);
	}

	/** Called by the job for each dispute whose time ran out. Re-checks under the lock: the merchant may have just answered. */
	@Transactional
	boolean expire(UUID disputeId) {
		Dispute d = lock(disputeId, null);
		if (d.status() != DisputeStatus.OPEN || clock.instant().isBefore(d.respondBy())) {
			return false;
		}
		finish(d, DisputeStatus.LOST);
		return true;
	}

	@Transactional(readOnly = true)
	List<UUID> overdue(int limit) {
		return jdbc.queryForList("SELECT id FROM disputes WHERE status = 'OPEN' AND respond_by < ? ORDER BY respond_by LIMIT ?",
				UUID.class, now(), limit);
	}

	private Dispute finish(Dispute d, DisputeStatus verdict) {
		payments.resolveDispute(d.paymentId(), verdict == DisputeStatus.WON);
		jdbc.update("UPDATE disputes SET status = ?, decided_at = ?, updated_at = now() WHERE id = ?", verdict.name(), now(),
				d.id());
		return load(d.id());
	}

	private Dispute lock(UUID disputeId, UUID merchantScope) {
		Dispute d = jdbc.query("SELECT * FROM disputes WHERE id = ? FOR UPDATE", MAPPER, disputeId)
			.stream()
			.findFirst()
			.orElseThrow(() -> new NotFoundException("Dispute"));
		if (merchantScope != null && !merchantScope.equals(d.merchantId())) {
			throw new NotFoundException("Dispute"); // someone else's: indistinguishable from "does not exist"
		}
		return d;
	}

	private Dispute load(UUID id) {
		return jdbc.queryForObject("SELECT * FROM disputes WHERE id = ?", MAPPER, id);
	}

}
