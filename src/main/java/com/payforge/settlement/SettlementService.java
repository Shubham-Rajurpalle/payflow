package com.payforge.settlement;

import java.sql.Date;
import java.time.LocalDate;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import lombok.RequiredArgsConstructor;

/**
 * The settlement module's public API for the rest of the application: "we are owed this money" and "how is it
 * going". It has no dependency on the payment module (see {@link SettlementReconciler} for that side).
 */
@Service
@RequiredArgsConstructor
public class SettlementService {

	/** A merchant's settlement picture. All amounts in paise. */
	public record Report(Map<SettlementStatus, Long> countByStatus, long pendingPaise, long matchedGrossPaise,
			long feesPaise, long netPaise, long mismatchedPaise) {
	}

	static final RowMapper<SettlementRecord> MAPPER = (rs, n) -> new SettlementRecord(rs.getObject("id", UUID.class),
			rs.getString("reference"), rs.getObject("payment_id", UUID.class), rs.getObject("merchant_id", UUID.class),
			SettlementStatus.valueOf(rs.getString("status")), (Long) rs.getObject("expected_amount_paise"),
			(Long) rs.getObject("file_amount_paise"), (Long) rs.getObject("fee_paise"), (Long) rs.getObject("net_paise"),
			rs.getDate("due_date") == null ? null : rs.getDate("due_date").toLocalDate(),
			rs.getTimestamp("created_at").toInstant(), rs.getTimestamp("updated_at").toInstant());

	private final JdbcTemplate jdbc;

	/**
	 * "A capture was committed: expect this money." MANDATORY: it runs inside the capture's own transaction, so there
	 * is never a captured payment we forgot to expect, nor an expectation of a capture that was rolled back.
	 * ON CONFLICT DO NOTHING: expecting the same reference twice is harmless.
	 */
	@Transactional(propagation = Propagation.MANDATORY)
	public void expect(UUID paymentId, UUID merchantId, String reference, long amountPaise, LocalDate dueDate) {
		jdbc.update("""
				INSERT INTO settlement_records (reference, payment_id, merchant_id, status, expected_amount_paise, due_date)
				VALUES (?, ?, ?, 'PENDING', ?, ?)
				ON CONFLICT (reference) DO NOTHING
				""", reference, paymentId, merchantId, amountPaise, Date.valueOf(dueDate));
	}

	@Transactional(readOnly = true)
	public Report report(UUID merchantId) {
		Map<SettlementStatus, Long> counts = new EnumMap<>(SettlementStatus.class);
		for (SettlementStatus s : SettlementStatus.values()) {
			counts.put(s, 0L);
		}
		long[] sums = new long[5]; // pending, matchedGross, fees, net, mismatched
		jdbc.query("""
				SELECT status, count(*) AS n,
				       coalesce(sum(expected_amount_paise), 0) AS expected,
				       coalesce(sum(file_amount_paise), 0) AS paid,
				       coalesce(sum(fee_paise), 0) AS fees,
				       coalesce(sum(net_paise), 0) AS net
				FROM settlement_records WHERE merchant_id = ? GROUP BY status
				""", rs -> {
			SettlementStatus status = SettlementStatus.valueOf(rs.getString("status"));
			counts.put(status, rs.getLong("n"));
			switch (status) {
				case PENDING -> sums[0] = rs.getLong("expected");
				case MATCHED -> {
					sums[1] = rs.getLong("paid");
					sums[2] = rs.getLong("fees");
					sums[3] = rs.getLong("net");
				}
				case AMOUNT_MISMATCH -> sums[4] = rs.getLong("expected");
				default -> {
				}
			}
		}, merchantId);
		return new Report(counts, sums[0], sums[1], sums[2], sums[3], sums[4]);
	}

	@Transactional(readOnly = true)
	public List<SettlementRecord> records(UUID merchantId, SettlementStatus status, int limit) {
		return status == null
				? jdbc.query("SELECT * FROM settlement_records WHERE merchant_id = ? ORDER BY id DESC LIMIT ?", MAPPER,
						merchantId, limit)
				: jdbc.query("SELECT * FROM settlement_records WHERE merchant_id = ? AND status = ? ORDER BY id DESC LIMIT ?",
						MAPPER, merchantId, status.name(), limit);
	}

}
