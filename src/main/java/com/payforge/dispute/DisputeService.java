package com.payforge.dispute;

import java.util.List;
import java.util.UUID;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.payforge.audit.Auditable;
import com.payforge.common.error.ConflictException;
import com.payforge.common.error.NotFoundException;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * The dispute module's public API. Not transactional itself: each step is a short transaction in
 * {@link DisputeTransactions}, and this class can therefore turn a database constraint failure (which dooms the
 * transaction it happened in) into a clean 409 AFTER that transaction has ended.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class DisputeService {

	private static final int EXPIRE_BATCH = 100;

	private final DisputeTransactions tx;

	private final JdbcTemplate jdbc;

	/** The bank says a cardholder challenged a payment. Idempotent per the bank's own dispute id. */
	@Auditable(value = "DISPUTE_OPEN", resource = "payment", resourceId = "#notification.paymentId()",
			details = "#notification.reason()")
	public Dispute openFromAcquirer(DisputeNotification notification, UUID merchantScope) {
		try {
			return tx.open(notification, merchantScope);
		}
		catch (DataIntegrityViolationException ex) {
			// Only the "one active dispute per payment" index can fire here (the bank's own id uses ON CONFLICT).
			throw new ConflictException("dispute_already_open", "This payment already has a dispute that is not finished");
		}
	}

	@Auditable(value = "DISPUTE_EVIDENCE", resource = "dispute", resourceId = "#disputeId")
	public Dispute submitEvidence(UUID merchantId, UUID disputeId, String evidence) {
		return tx.submitEvidence(merchantId, disputeId, evidence);
	}

	/** The bank decided. {@code merchantScope} as in {@link #openFromAcquirer}. */
	@Auditable(value = "DISPUTE_DECIDE", resource = "dispute", resourceId = "#disputeId", details = "#won ? 'WON' : 'LOST'")
	public Dispute decide(UUID disputeId, boolean won, UUID merchantScope) {
		return tx.decide(disputeId, won, merchantScope);
	}

	/**
	 * Marks every dispute whose response time ran out as LOST. One transaction per dispute: one failing does not
	 * stop the others.
	 *
	 * @return how many were expired
	 */
	public int expireOverdue() {
		int expired = 0;
		for (UUID id : tx.overdue(EXPIRE_BATCH)) {
			try {
				if (tx.expire(id)) {
					expired++;
				}
			}
			catch (RuntimeException ex) {
				log.error("ALERT: could not expire dispute {}: {}", id, ex.toString());
			}
		}
		return expired;
	}

	@Transactional(readOnly = true)
	public List<Dispute> list(UUID merchantId, DisputeStatus status, int limit) {
		return status == null
				? jdbc.query("SELECT * FROM disputes WHERE merchant_id = ? ORDER BY id DESC LIMIT ?",
						DisputeTransactions.MAPPER, merchantId, limit)
				: jdbc.query("SELECT * FROM disputes WHERE merchant_id = ? AND status = ? ORDER BY id DESC LIMIT ?",
						DisputeTransactions.MAPPER, merchantId, status.name(), limit);
	}

	@Transactional(readOnly = true)
	public Dispute get(UUID merchantId, UUID disputeId) {
		return jdbc.query("SELECT * FROM disputes WHERE id = ? AND merchant_id = ?", DisputeTransactions.MAPPER, disputeId,
				merchantId).stream().findFirst().orElseThrow(() -> new NotFoundException("Dispute"));
	}

}
