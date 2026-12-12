package com.payforge.settlement;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Date;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import com.payforge.acquirer.FakeSettlementFeed;
import com.payforge.acquirer.SettlementFileFormat;
import com.payforge.acquirer.SettlementFileFormat.InvalidFileException;
import com.payforge.acquirer.TestCard;
import com.payforge.settlement.SettlementReconciler.BatchResult;
import com.payforge.support.IntegrationTest;
import com.payforge.support.TestApi;
import com.payforge.support.TestApi.Session;

import tools.jackson.databind.JsonNode;

/**
 * Phase 11 acceptance: a generated settlement file produces the expected status counts, and running it again
 * changes nothing. Each test settles "its own" day far in the past (see {@link #day()}) so that the shared test
 * database, which holds every other test's payments, can never leak into the counts.
 */
@IntegrationTest
class SettlementTests {

	private static final AtomicInteger NEXT_DAY = new AtomicInteger();

	@Autowired
	TestApi api;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	FakeSettlementFeed feed;

	@Autowired
	SettlementReconciler reconciler;

	/** A date nobody else uses: payments of other tests are due "today" and are never touched by it. */
	private static LocalDate day() {
		return LocalDate.of(2001, 1, 1).plusDays(NEXT_DAY.incrementAndGet());
	}

	/** A merchant with N captured payments whose payouts are due on {@code due}. */
	record Merchant(Session session, List<UUID> payments) {

		List<String> references() {
			return payments.stream().map(id -> "capture:" + id).toList();
		}

	}

	private Merchant merchantWithCaptures(LocalDate due, int count) {
		Session s = api.signup();
		List<UUID> ids = new ArrayList<>();
		for (int i = 0; i < count; i++) {
			ids.add(api.capturedPayment(s, TestCard.APPROVED.number(), 100_000L + i * 5_000L));
		}
		jdbc.update("UPDATE settlement_records SET due_date = ? WHERE merchant_id = ?", Date.valueOf(due), s.merchantId());
		return new Merchant(s, ids);
	}

	private String paymentStatus(UUID id) {
		return jdbc.queryForObject("SELECT status FROM payments WHERE id = ?", String.class, id);
	}

	private String recordStatus(UUID paymentId) {
		return jdbc.queryForObject("SELECT status FROM settlement_records WHERE payment_id = ?", String.class, paymentId);
	}

	private int events(UUID paymentId, String type) {
		return jdbc.queryForObject("SELECT count(*) FROM outbox_events WHERE aggregate_id = ? AND event_type = ?",
				Integer.class, paymentId, type);
	}

	// ---------- the expectation is created with the capture ----------

	@Test
	void everyCaptureCreatesAPendingExpectationInTheSameTransaction() {
		Session s = api.signup();
		UUID id = api.capturedPayment(s, TestCard.APPROVED.number(), 250_000);

		Map<String, Object> record = jdbc.queryForMap("SELECT * FROM settlement_records WHERE payment_id = ?", id);

		assertThat(record).containsEntry("status", "PENDING").containsEntry("expected_amount_paise", 250_000L)
			.containsEntry("reference", "capture:" + id).containsEntry("merchant_id", s.merchantId());
		assertThat(((Date) record.get("due_date")).toLocalDate()).isEqualTo(LocalDate.now(java.time.ZoneOffset.UTC));
	}

	@Test
	void aPaymentThatIsOnlyAuthorizedIsNotExpected() {
		Session s = api.signup();
		UUID id = api.authorizedPayment(s, TestCard.APPROVED.number(), 100_000);

		assertThat(jdbc.queryForObject("SELECT count(*) FROM settlement_records WHERE payment_id = ?", Integer.class, id)).isZero();
	}

	// ---------- the acceptance test ----------

	@Test
	void aFileWithTheThreeKindsOfTroubleGivesTheExpectedCounts() {
		LocalDate day = day();
		Merchant m = merchantWithCaptures(day, 5);
		String file = feed.fileForReferences(m.references(), true);

		BatchResult result = reconciler.reconcile(file, day);

		// 5 captured: #0 paid short, #1 missing from the file, #2 to #4 paid correctly; plus one unknown line.
		assertThat(result.status()).isEqualTo("DONE");
		assertThat(result.alreadyProcessed()).isFalse();
		assertThat(result.rows()).isEqualTo(5); // 4 of ours (one omitted) + the unknown line
		assertThat(result.matched()).isEqualTo(3);
		assertThat(result.amountMismatch()).isEqualTo(1);
		assertThat(result.inDbOnly()).isEqualTo(1);
		assertThat(result.inFileOnly()).isEqualTo(1);

		assertThat(recordStatus(m.payments().get(0))).isEqualTo("AMOUNT_MISMATCH");
		assertThat(recordStatus(m.payments().get(1))).isEqualTo("IN_DB_ONLY");
		for (int i = 2; i < 5; i++) {
			assertThat(recordStatus(m.payments().get(i))).isEqualTo("MATCHED");
			assertThat(paymentStatus(m.payments().get(i))).isEqualTo("SETTLED");
			assertThat(events(m.payments().get(i), "payment.settled")).isEqualTo(1);
		}
		// The two problem payments are NOT settled: money we have not really received is not "settled".
		assertThat(paymentStatus(m.payments().get(0))).isEqualTo("CAPTURED");
		assertThat(paymentStatus(m.payments().get(1))).isEqualTo("CAPTURED");
	}

	@Test
	void theMerchantReportShowsCountsFeesAndNetAndNothingOfOtherMerchants() {
		LocalDate day = day();
		Merchant m = merchantWithCaptures(day, 5);
		Merchant other = merchantWithCaptures(day(), 2);
		reconciler.reconcile(feed.fileForReferences(m.references(), true), day);

		JsonNode report = api.body(api.get("/api/v1/settlements/report", m.session().bearer()));

		assertThat(report.get("countByStatus").get("MATCHED").asInt()).isEqualTo(3);
		assertThat(report.get("countByStatus").get("AMOUNT_MISMATCH").asInt()).isEqualTo(1);
		assertThat(report.get("countByStatus").get("IN_DB_ONLY").asInt()).isEqualTo(1);
		assertThat(report.get("countByStatus").get("PENDING").asInt()).isZero();
		// Matched: payments #2..#4 = 110,000 + 115,000 + 120,000 gross; fee 2 % each = 2,200 + 2,300 + 2,400.
		assertThat(report.get("matchedGrossPaise").asLong()).isEqualTo(345_000L);
		assertThat(report.get("feesPaise").asLong()).isEqualTo(6_900L);
		assertThat(report.get("netPaise").asLong()).isEqualTo(338_100L);
		// The other merchant's captures are untouched and unseen.
		JsonNode otherReport = api.body(api.get("/api/v1/settlements/report", other.session().bearer()));
		assertThat(otherReport.get("countByStatus").get("PENDING").asInt()).isEqualTo(2);
		assertThat(otherReport.get("countByStatus").get("MATCHED").asInt()).isZero();
		JsonNode records = api.body(api.get("/api/v1/settlements/records?status=MATCHED", m.session().bearer()));
		assertThat(records).hasSize(3);
	}

	// ---------- idempotence (acceptance) ----------

	@Test
	void runningTheSameFileAgainChangesNothing() {
		LocalDate day = day();
		Merchant m = merchantWithCaptures(day, 5);
		String file = feed.fileForReferences(m.references(), true);
		BatchResult first = reconciler.reconcile(file, day);

		BatchResult second = reconciler.reconcile(file, day);

		assertThat(second.alreadyProcessed()).isTrue();
		assertThat(second.batchId()).isEqualTo(first.batchId());
		assertThat(second.matched()).isEqualTo(first.matched());
		assertThat(jdbc.queryForObject("SELECT count(*) FROM settlement_batches WHERE file_sha256 IN (SELECT file_sha256 FROM settlement_batches WHERE id = ?)",
				Integer.class, first.batchId())).isEqualTo(1);
		for (int i = 2; i < 5; i++) {
			assertThat(events(m.payments().get(i), "payment.settled")).as("settled once, not twice").isEqualTo(1);
		}
	}

	@Test
	void aLaterFileThatRepeatsOldLinesAndPaysTheMissingOneOnlySettlesTheNewOne() {
		LocalDate day = day();
		Merchant m = merchantWithCaptures(day, 5);
		reconciler.reconcile(feed.fileForReferences(m.references(), true), day);

		// The bank's corrected file: every line, all correct (no troubles this time).
		BatchResult correction = reconciler.reconcile(feed.fileForReferences(m.references(), false), day.plusDays(1));

		assertThat(correction.alreadyProcessed()).isFalse();
		assertThat(correction.matched()).as("only the late one").isEqualTo(1);
		assertThat(correction.skipped()).as("3 matched + 1 mismatched were already decided").isEqualTo(4);
		assertThat(recordStatus(m.payments().get(1))).isEqualTo("MATCHED");
		assertThat(paymentStatus(m.payments().get(1))).isEqualTo("SETTLED");
		// A mismatch is never silently "fixed" by a later file: a human decides.
		assertThat(recordStatus(m.payments().get(0))).isEqualTo("AMOUNT_MISMATCH");
		assertThat(paymentStatus(m.payments().get(0))).isEqualTo("CAPTURED");
		assertThat(events(m.payments().get(2), "payment.settled")).isEqualTo(1);
	}

	@Test
	void fourNightlyJobsStartingAtTheSameMomentApplyTheFileOnce() throws Exception {
		LocalDate day = day();
		Merchant m = merchantWithCaptures(day, 4);
		String file = feed.fileForReferences(m.references(), false);
		int threads = 4;
		ExecutorService pool = Executors.newFixedThreadPool(threads);
		CountDownLatch go = new CountDownLatch(1);
		try {
			List<Future<BatchResult>> runs = new ArrayList<>();
			for (int i = 0; i < threads; i++) {
				runs.add(pool.submit(() -> {
					go.await();
					return reconciler.reconcile(file, day);
				}));
			}
			go.countDown();
			int applied = 0;
			for (Future<BatchResult> run : runs) {
				BatchResult r = run.get();
				if (!r.alreadyProcessed()) {
					applied++;
				}
				assertThat(r.matched()).isEqualTo(4);
			}
			assertThat(applied).as("exactly one run did the work").isEqualTo(1);
		}
		finally {
			pool.shutdownNow();
		}
		for (UUID id : m.payments()) {
			assertThat(paymentStatus(id)).isEqualTo("SETTLED");
			assertThat(events(id, "payment.settled")).isEqualTo(1);
		}
	}

	// ---------- bad files are refused whole ----------

	@Test
	void aCorruptOrCutOffFileIsRejectedAndAppliesNothing() {
		LocalDate day = day();
		Merchant m = merchantWithCaptures(day, 3);
		String good = feed.fileForReferences(m.references(), false);
		String noTrailer = good.substring(0, good.indexOf("#TRAILER"));
		String wrongTotal = good.replaceAll("#TRAILER,3,\\d+", "#TRAILER,3,1");
		String badNumber = good.replaceFirst(",10[0-9]{4},", ",ten,");
		String wrongHeader = good.replace("reference,", "ref,");

		for (String bad : List.of(noTrailer, wrongTotal, badNumber, wrongHeader)) {
			BatchResult r = reconciler.reconcile(bad, day);
			assertThat(r.status()).isEqualTo("REJECTED");
			assertThat(r.error()).isNotBlank();
		}

		for (UUID id : m.payments()) {
			assertThat(recordStatus(id)).isEqualTo("PENDING");
			assertThat(paymentStatus(id)).isEqualTo("CAPTURED");
		}
		// The good file still works afterwards: a bad delivery did not poison anything.
		assertThat(reconciler.reconcile(good, day).matched()).isEqualTo(3);
	}

	@Test
	void theFormatItselfRefusesInconsistentFiles() {
		String header = SettlementFileFormat.HEADER + "\n";
		assertThatThrownBy(() -> SettlementFileFormat.parse(header + "capture:1,a,1000,20,990\n#TRAILER,1,1000\n"))
			.as("net is not amount minus fee").isInstanceOf(InvalidFileException.class);
		assertThatThrownBy(() -> SettlementFileFormat.parse(header + "capture:1,a,1000,20,980\ncapture:1,a,1000,20,980\n#TRAILER,2,2000\n"))
			.as("a reference twice").isInstanceOf(InvalidFileException.class);
		assertThat(SettlementFileFormat.parse(header + "capture:1,a,1000,20,980\n#TRAILER,1,1000\n")).hasSize(1);
		assertThat(SettlementFileFormat.parse(SettlementFileFormat.write(List.of()))).isEmpty();
	}

	// ---------- the money state of a settled payment ----------

	@Test
	void aPaymentRefundedInFullBeforePayoutIsMatchedButStaysRefunded() {
		LocalDate day = day();
		Merchant m = merchantWithCaptures(day, 1);
		UUID id = m.payments().get(0);
		assertThat(api.post("/api/v1/payments/" + id + "/refunds", m.session().bearer(), Map.of())).hasStatus(201);
		assertThat(paymentStatus(id)).isEqualTo("REFUNDED");

		BatchResult r = reconciler.reconcile(feed.fileForReferences(m.references(), false), day);

		assertThat(r.matched()).isEqualTo(1); // the bank did pay the gross capture
		assertThat(recordStatus(id)).isEqualTo("MATCHED");
		assertThat(paymentStatus(id)).as("a refunded payment cannot become SETTLED").isEqualTo("REFUNDED");
		assertThat(events(id, "payment.settled")).isZero();
	}

	@Test
	void aSettledPaymentCanStillBeRefundedAndARefusedRefundReturnsItToSettled() {
		LocalDate day = day();
		Session s = api.signup();
		UUID id = api.capturedPayment(s, TestCard.REFUND_DECLINED.number(), 100_000);
		jdbc.update("UPDATE settlement_records SET due_date = ? WHERE merchant_id = ?", Date.valueOf(day), s.merchantId());
		reconciler.reconcile(feed.fileForReferences(List.of("capture:" + id), false), day);
		assertThat(paymentStatus(id)).isEqualTo("SETTLED");

		JsonNode refund = api.body(api.post("/api/v1/payments/" + id + "/refunds", s.bearer(), Map.of()));

		assertThat(refund.get("status").asString()).isEqualTo("FAILED"); // the bank refused it
		assertThat(paymentStatus(id)).as("back where it was, not CAPTURED").isEqualTo("SETTLED");
	}

	@Test
	void aSettledPaymentWithASuccessfulPartialRefundBecomesPartiallyRefunded() {
		LocalDate day = day();
		Merchant m = merchantWithCaptures(day, 1);
		UUID id = m.payments().get(0);
		reconciler.reconcile(feed.fileForReferences(m.references(), false), day);
		assertThat(paymentStatus(id)).isEqualTo("SETTLED");

		assertThat(api.post("/api/v1/payments/" + id + "/refunds", m.session().bearer(), Map.of("amountPaise", 30_000))).hasStatus(201);

		assertThat(paymentStatus(id)).isEqualTo("PARTIALLY_REFUNDED");
		assertThat(jdbc.queryForObject("SELECT amount_refunded_paise FROM payments WHERE id = ?", Long.class, id)).isEqualTo(30_000L);
	}

}
