package com.payforge.settlement;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Date;
import java.time.LocalDate;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.payforge.acquirer.SettlementFileFormat;
import com.payforge.acquirer.SettlementFileFormat.InvalidFileException;
import com.payforge.acquirer.SettlementFileFormat.Row;
import com.payforge.payment.PaymentService;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Compares the bank's settlement file with what we expected and settles the payments that match.
 *
 * <pre>
 * file line, expected, same amount   -> MATCHED          (payment becomes SETTLED)
 * file line, expected, other amount  -> AMOUNT_MISMATCH  (payment left alone: a human must look)
 * file line, nothing expected        -> IN_FILE_ONLY     (money we do not know about)
 * expected and due, not in the file  -> IN_DB_ONLY       (money we are owed and have not received)
 * </pre>
 *
 * One transaction per file: either the whole file is applied or none of it, so a crash half way leaves nothing
 * to clean up and the file can simply be run again. Running the SAME file twice is recognised by its SHA-256 and
 * changes nothing (known issue "idempotent re-run"); a corrupt or cut-off file is REJECTED and applies nothing.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class SettlementReconciler {

	/** What one run did. {@code alreadyProcessed} = this exact file had been applied before; nothing changed. */
	public record BatchResult(UUID batchId, LocalDate settlementDate, String status, int rows, int matched,
			int amountMismatch, int inDbOnly, int inFileOnly, int skipped, boolean alreadyProcessed, String error) {
	}

	private final JdbcTemplate jdbc;

	private final PaymentService payments;

	@Transactional
	public BatchResult reconcile(String fileText, LocalDate settlementDate) {
		String sha = sha256(fileText);

		List<Row> rows;
		try {
			rows = SettlementFileFormat.parse(fileText);
		}
		catch (InvalidFileException ex) {
			log.warn("Settlement file for {} rejected: {}", settlementDate, ex.getMessage());
			return record(sha, settlementDate, "REJECTED", ex.getMessage());
		}

		// ON CONFLICT DO NOTHING + RETURNING: the database decides who processes this file; nobody can do it twice.
		UUID batchId = jdbc.query("""
				INSERT INTO settlement_batches (settlement_date, file_sha256, status, row_count)
				VALUES (?, ?, 'DONE', ?)
				ON CONFLICT (file_sha256) DO NOTHING
				RETURNING id
				""", (rs, n) -> rs.getObject("id", UUID.class), Date.valueOf(settlementDate), sha, rows.size())
			.stream()
			.findFirst()
			.orElse(null);
		if (batchId == null) {
			return existing(sha);
		}

		int matched = 0;
		int mismatch = 0;
		int fileOnly = 0;
		int skipped = 0;
		for (Row row : rows) {
			Existing e = jdbc.query("SELECT id, payment_id, status, expected_amount_paise FROM settlement_records WHERE reference = ? FOR UPDATE",
					(rs, n) -> new Existing(rs.getObject("id", UUID.class), rs.getObject("payment_id", UUID.class),
							rs.getString("status"), rs.getLong("expected_amount_paise")),
					row.reference()).stream().findFirst().orElse(null);
			if (e == null) {
				jdbc.update("""
						INSERT INTO settlement_records (reference, status, file_amount_paise, fee_paise, net_paise, batch_id)
						VALUES (?, 'IN_FILE_ONLY', ?, ?, ?, ?)
						""", row.reference(), row.amountPaise(), row.feePaise(), row.netPaise(), batchId);
				fileOnly++;
			}
			else if (e.status().equals("PENDING") || e.status().equals("IN_DB_ONLY")) {
				// IN_DB_ONLY too: a late file may finally pay what an earlier file did not list.
				boolean same = e.expected() == row.amountPaise();
				jdbc.update("""
						UPDATE settlement_records
						SET status = ?, file_amount_paise = ?, fee_paise = ?, net_paise = ?, batch_id = ?, updated_at = now()
						WHERE id = ?
						""", same ? "MATCHED" : "AMOUNT_MISMATCH", row.amountPaise(), row.feePaise(), row.netPaise(), batchId,
						e.id());
				if (same) {
					payments.settle(e.paymentId());
					matched++;
				}
				else {
					mismatch++;
				}
			}
			else {
				skipped++; // already decided by an earlier file: never re-decide
			}
		}
		// Whatever was due by this day and is still PENDING was not in the file.
		int dbOnly = jdbc.update("""
				UPDATE settlement_records SET status = 'IN_DB_ONLY', batch_id = ?, updated_at = now()
				WHERE status = 'PENDING' AND payment_id IS NOT NULL AND due_date <= ?
				""", batchId, Date.valueOf(settlementDate));
		jdbc.update("""
				UPDATE settlement_batches
				SET matched = ?, amount_mismatch = ?, in_db_only = ?, in_file_only = ?, skipped = ?
				WHERE id = ?
				""", matched, mismatch, dbOnly, fileOnly, skipped, batchId);
		log.info("Settlement {}: {} rows, {} matched, {} mismatched, {} due but missing, {} unknown", settlementDate,
				rows.size(), matched, mismatch, dbOnly, fileOnly);
		return new BatchResult(batchId, settlementDate, "DONE", rows.size(), matched, mismatch, dbOnly, fileOnly, skipped,
				false, null);
	}

	private record Existing(UUID id, UUID paymentId, String status, long expected) {
	}

	private BatchResult record(String sha, LocalDate day, String status, String error) {
		UUID id = jdbc.query("""
				INSERT INTO settlement_batches (settlement_date, file_sha256, status, error)
				VALUES (?, ?, ?, ?)
				ON CONFLICT (file_sha256) DO NOTHING
				RETURNING id
				""", (rs, n) -> rs.getObject("id", UUID.class), Date.valueOf(day), sha, status, error)
			.stream()
			.findFirst()
			.orElse(null);
		if (id == null) {
			return existing(sha);
		}
		return new BatchResult(id, day, status, 0, 0, 0, 0, 0, 0, false, error);
	}

	private BatchResult existing(String sha) {
		return jdbc.queryForObject("""
				SELECT id, settlement_date, status, row_count, matched, amount_mismatch, in_db_only, in_file_only, skipped, error
				FROM settlement_batches WHERE file_sha256 = ?
				""", (rs, n) -> new BatchResult(rs.getObject("id", UUID.class), rs.getDate("settlement_date").toLocalDate(),
				rs.getString("status"), rs.getInt("row_count"), rs.getInt("matched"), rs.getInt("amount_mismatch"),
				rs.getInt("in_db_only"), rs.getInt("in_file_only"), rs.getInt("skipped"), true, rs.getString("error")), sha);
	}

	private static String sha256(String text) {
		try {
			return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
		}
		catch (NoSuchAlgorithmException ex) {
			throw new IllegalStateException(ex);
		}
	}

}
