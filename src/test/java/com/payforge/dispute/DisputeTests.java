package com.payforge.dispute;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import com.payforge.acquirer.TestCard;
import com.payforge.common.error.ConflictException;
import com.payforge.support.IntegrationTest;
import com.payforge.support.TestApi;
import com.payforge.support.TestApi.Session;

import tools.jackson.databind.JsonNode;

/** Phase 12 acceptance: the dispute lifecycle, and that the payment follows it. */
@IntegrationTest
class DisputeTests {

	@Autowired
	TestApi api;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	DisputeService disputes;

	private JsonNode openDispute(Session s, UUID paymentId) {
		return api.body(api.post("/api/v1/dev/disputes/open", s.bearer(),
				Map.of("paymentId", paymentId.toString(), "reason", "PRODUCT_NOT_RECEIVED")));
	}

	private String paymentStatus(UUID id) {
		return jdbc.queryForObject("SELECT status FROM payments WHERE id = ?", String.class, id);
	}

	private String disputeStatus(String id) {
		return jdbc.queryForObject("SELECT status FROM disputes WHERE id = ?", String.class, UUID.fromString(id));
	}

	private int events(UUID paymentId, String type) {
		return jdbc.queryForObject("SELECT count(*) FROM outbox_events WHERE aggregate_id = ? AND event_type = ?",
				Integer.class, paymentId, type);
	}

	private void expireNow(String disputeId) {
		jdbc.update("UPDATE disputes SET respond_by = ? WHERE id = ?", Timestamp.from(Instant.now().minusSeconds(60)),
				UUID.fromString(disputeId));
	}

	// ---------- the lifecycle ----------

	@Test
	void aDisputeWonAfterEvidenceMovesThePaymentThroughDisputedToDisputeWon() {
		Session s = api.signup();
		UUID payment = api.capturedPayment(s, TestCard.APPROVED.number(), 150_000);

		JsonNode opened = openDispute(s, payment);

		assertThat(opened.get("status").asString()).isEqualTo("OPEN");
		assertThat(opened.get("amountPaise").asLong()).isEqualTo(150_000L);
		assertThat(opened.get("reason").asString()).isEqualTo("PRODUCT_NOT_RECEIVED");
		assertThat(Instant.parse(opened.get("respondBy").asString())).isBetween(Instant.now().plus(Duration.ofDays(6)),
				Instant.now().plus(Duration.ofDays(8)));
		assertThat(paymentStatus(payment)).isEqualTo("DISPUTED");
		String id = opened.get("id").asString();

		JsonNode submitted = api.body(api.post("/api/v1/disputes/" + id + "/evidence", s.bearer(),
				Map.of("evidence", "Delivered 12 Dec, signed by the customer, courier slip 77123.")));
		assertThat(submitted.get("status").asString()).isEqualTo("SUBMITTED");
		assertThat(submitted.get("evidence").asString()).contains("courier slip");

		JsonNode won = api.body(api.post("/api/v1/dev/disputes/" + id + "/decide", s.bearer(), Map.of("outcome", "WON")));
		assertThat(won.get("status").asString()).isEqualTo("WON");
		assertThat(paymentStatus(payment)).isEqualTo("DISPUTE_WON");
		assertThat(events(payment, "payment.disputed")).isEqualTo(1);
		assertThat(events(payment, "payment.dispute_won")).isEqualTo(1);
		assertThat(jdbc.queryForObject("SELECT count(*) FROM payment_status_history WHERE payment_id = ?", Integer.class, payment))
			.as("history shows the whole story").isGreaterThanOrEqualTo(4);
	}

	@Test
	void aDisputeLostMovesThePaymentToDisputeLost() {
		Session s = api.signup();
		UUID payment = api.capturedPayment(s, TestCard.APPROVED.number(), 80_000);
		String id = openDispute(s, payment).get("id").asString();
		api.post("/api/v1/disputes/" + id + "/evidence", s.bearer(), Map.of("evidence", "We shipped it."));

		JsonNode lost = api.body(api.post("/api/v1/dev/disputes/" + id + "/decide", s.bearer(), Map.of("outcome", "LOST")));

		assertThat(lost.get("status").asString()).isEqualTo("LOST");
		assertThat(paymentStatus(payment)).isEqualTo("DISPUTE_LOST");
		assertThat(events(payment, "payment.dispute_lost")).isEqualTo(1);
	}

	@Test
	void aDisputeCanOnlyBeWonWithEvidenceAndOnlyDecidedOnce() {
		Session s = api.signup();
		UUID payment = api.capturedPayment(s, TestCard.APPROVED.number(), 80_000);
		String id = openDispute(s, payment).get("id").asString();

		assertThat(api.post("/api/v1/dev/disputes/" + id + "/decide", s.bearer(), Map.of("outcome", "WON"))).hasStatus(409);
		assertThat(paymentStatus(payment)).isEqualTo("DISPUTED");

		api.post("/api/v1/disputes/" + id + "/evidence", s.bearer(), Map.of("evidence", "proof"));
		assertThat(api.post("/api/v1/dev/disputes/" + id + "/decide", s.bearer(), Map.of("outcome", "WON"))).hasStatus(200);
		// The bank resending the same verdict is harmless ...
		assertThat(api.post("/api/v1/dev/disputes/" + id + "/decide", s.bearer(), Map.of("outcome", "WON"))).hasStatus(200);
		// ... a different verdict is not.
		assertThat(api.post("/api/v1/dev/disputes/" + id + "/decide", s.bearer(), Map.of("outcome", "LOST"))).hasStatus(409);
		assertThat(paymentStatus(payment)).isEqualTo("DISPUTE_WON");
		assertThat(events(payment, "payment.dispute_won")).as("resent verdict did not repeat the event").isEqualTo(1);
	}

	@Test
	void aDisputedPaymentCannotBeRefunded() {
		Session s = api.signup();
		UUID payment = api.capturedPayment(s, TestCard.APPROVED.number(), 80_000);
		openDispute(s, payment);

		assertThat(api.post("/api/v1/payments/" + payment + "/refunds", s.bearer(), Map.of())).hasStatus(409);

		assertThat(paymentStatus(payment)).isEqualTo("DISPUTED");
	}

	// ---------- what can be disputed ----------

	@Test
	void anAuthorizedPaymentCannotBeDisputedAndNothingIsLeftBehind() {
		Session s = api.signup();
		UUID payment = api.authorizedPayment(s, TestCard.APPROVED.number(), 80_000);

		assertThat(api.post("/api/v1/dev/disputes/open", s.bearer(),
				Map.of("paymentId", payment.toString(), "reason", "FRAUDULENT"))).hasStatus(409);

		assertThat(paymentStatus(payment)).isEqualTo("AUTHORIZED");
		assertThat(jdbc.queryForObject("SELECT count(*) FROM disputes WHERE payment_id = ?", Integer.class, payment)).isZero();
	}

	@Test
	void aDisputeCannotBeLargerThanThePaymentAndNothingIsLeftBehind() {
		Session s = api.signup();
		UUID payment = api.capturedPayment(s, TestCard.APPROVED.number(), 80_000);

		assertThat(api.post("/api/v1/dev/disputes/open", s.bearer(),
				Map.of("paymentId", payment.toString(), "reason", "DUPLICATE", "amountPaise", 80_001))).hasStatus(400);

		assertThat(paymentStatus(payment)).as("the rolled-back dispute did not leave the payment DISPUTED").isEqualTo("CAPTURED");
		assertThat(jdbc.queryForObject("SELECT count(*) FROM disputes WHERE payment_id = ?", Integer.class, payment)).isZero();
	}

	@Test
	void aRefundedPaymentCanStillBeDisputedForALesserAmount() {
		Session s = api.signup();
		UUID payment = api.capturedPayment(s, TestCard.APPROVED.number(), 80_000);
		assertThat(api.post("/api/v1/payments/" + payment + "/refunds", s.bearer(), Map.of("amountPaise", 30_000))).hasStatus(201);

		JsonNode opened = api.body(api.post("/api/v1/dev/disputes/open", s.bearer(),
				Map.of("paymentId", payment.toString(), "reason", "FRAUDULENT", "amountPaise", 50_000)));

		assertThat(opened.get("amountPaise").asLong()).isEqualTo(50_000L);
		assertThat(paymentStatus(payment)).isEqualTo("DISPUTED");
	}

	// ---------- the deadline ----------

	@Test
	void evidenceAfterTheDeadlineIsRefused() {
		Session s = api.signup();
		String id = openDispute(s, api.capturedPayment(s, TestCard.APPROVED.number(), 80_000)).get("id").asString();
		expireNow(id);

		assertThat(api.post("/api/v1/disputes/" + id + "/evidence", s.bearer(), Map.of("evidence", "too late"))).hasStatus(409);

		assertThat(disputeStatus(id)).isEqualTo("OPEN");
	}

	@Test
	void evidenceCanBeSubmittedOnlyOnce() {
		Session s = api.signup();
		String id = openDispute(s, api.capturedPayment(s, TestCard.APPROVED.number(), 80_000)).get("id").asString();
		assertThat(api.post("/api/v1/disputes/" + id + "/evidence", s.bearer(), Map.of("evidence", "first"))).hasStatus(200);

		assertThat(api.post("/api/v1/disputes/" + id + "/evidence", s.bearer(), Map.of("evidence", "second"))).hasStatus(409);

		assertThat(api.body(api.get("/api/v1/disputes/" + id, s.bearer())).get("evidence").asString()).isEqualTo("first");
	}

	@Test
	void theJobLosesTheDisputesNobodyAnsweredAndLeavesTheAnsweredOnesAlone() {
		Session s = api.signup();
		UUID unanswered = api.capturedPayment(s, TestCard.APPROVED.number(), 80_000);
		UUID answered = api.capturedPayment(s, TestCard.APPROVED.number(), 90_000);
		UUID fresh = api.capturedPayment(s, TestCard.APPROVED.number(), 70_000);
		String idUnanswered = openDispute(s, unanswered).get("id").asString();
		String idAnswered = openDispute(s, answered).get("id").asString();
		String idFresh = openDispute(s, fresh).get("id").asString();
		api.post("/api/v1/disputes/" + idAnswered + "/evidence", s.bearer(), Map.of("evidence", "proof"));
		expireNow(idUnanswered);
		expireNow(idAnswered); // late, but it answered in time: its status is SUBMITTED, not OPEN

		int expired = disputes.expireOverdue();

		assertThat(expired).isGreaterThanOrEqualTo(1);
		assertThat(disputeStatus(idUnanswered)).isEqualTo("LOST");
		assertThat(paymentStatus(unanswered)).isEqualTo("DISPUTE_LOST");
		assertThat(disputeStatus(idAnswered)).isEqualTo("SUBMITTED");
		assertThat(paymentStatus(answered)).isEqualTo("DISPUTED");
		assertThat(disputeStatus(idFresh)).isEqualTo("OPEN");
		// Running it again finds nothing more to do for these.
		disputes.expireOverdue();
		assertThat(events(unanswered, "payment.dispute_lost")).isEqualTo(1);
	}

	// ---------- exactly once ----------

	@Test
	void theSameBankNotificationTwiceCreatesOneDispute() {
		Session s = api.signup();
		UUID payment = api.capturedPayment(s, TestCard.APPROVED.number(), 80_000);
		DisputeNotification notification = new DisputeNotification("dp_" + UUID.randomUUID(), payment, null, DisputeReason.FRAUDULENT);

		Dispute first = disputes.openFromAcquirer(notification, null);
		Dispute second = disputes.openFromAcquirer(notification, null);

		assertThat(second.id()).isEqualTo(first.id());
		assertThat(jdbc.queryForObject("SELECT count(*) FROM disputes WHERE payment_id = ?", Integer.class, payment)).isEqualTo(1);
		assertThat(events(payment, "payment.disputed")).isEqualTo(1);
	}

	@Test
	void fourCopiesOfOneNotificationAtTheSameMomentCreateExactlyOneDispute() throws Exception {
		Session s = api.signup();
		UUID payment = api.capturedPayment(s, TestCard.APPROVED.number(), 80_000);
		DisputeNotification notification = new DisputeNotification("dp_" + UUID.randomUUID(), payment, null, DisputeReason.DUPLICATE);

		List<Dispute> results = runTogether(4, i -> disputes.openFromAcquirer(notification, null));

		assertThat(results).extracting(Dispute::id).containsOnly(results.get(0).id());
		assertThat(jdbc.queryForObject("SELECT count(*) FROM disputes WHERE payment_id = ?", Integer.class, payment)).isEqualTo(1);
		assertThat(events(payment, "payment.disputed")).isEqualTo(1);
	}

	@Test
	void twoDifferentDisputesForOnePaymentAtTheSameMomentLetExactlyOneThrough() throws Exception {
		Session s = api.signup();
		UUID payment = api.capturedPayment(s, TestCard.APPROVED.number(), 80_000);

		int[] outcome = new int[2]; // [created, refused as already open]
		List<Object> results = runTogether(2, i -> {
			try {
				return disputes.openFromAcquirer(
						new DisputeNotification("dp_" + UUID.randomUUID(), payment, null, DisputeReason.OTHER), null);
			}
			catch (ConflictException | com.payforge.common.error.IllegalTransitionException ex) {
				return ex;
			}
		});
		for (Object r : results) {
			outcome[r instanceof Dispute ? 0 : 1]++;
		}

		assertThat(outcome).containsExactly(1, 1);
		assertThat(jdbc.queryForObject("SELECT count(*) FROM disputes WHERE payment_id = ?", Integer.class, payment)).isEqualTo(1);
		assertThat(paymentStatus(payment)).isEqualTo("DISPUTED");
	}

	@Test
	void aSecondDisputeWhileOneIsOpenIsRefusedWith409() {
		Session s = api.signup();
		UUID payment = api.capturedPayment(s, TestCard.APPROVED.number(), 80_000);
		openDispute(s, payment);

		assertThat(api.post("/api/v1/dev/disputes/open", s.bearer(),
				Map.of("paymentId", payment.toString(), "reason", "OTHER"))).hasStatus(409);
		assertThatThrownBy(() -> disputes.openFromAcquirer(
				new DisputeNotification("dp_" + UUID.randomUUID(), payment, null, DisputeReason.OTHER), null))
			.isInstanceOf(ConflictException.class);
	}

	// ---------- whose dispute is it ----------

	@Test
	void aMerchantSeesAndTouchesOnlyItsOwnDisputes() {
		Session mine = api.signup();
		Session other = api.signup();
		UUID theirPayment = api.capturedPayment(other, TestCard.APPROVED.number(), 80_000);
		String theirDispute = openDispute(other, theirPayment).get("id").asString();

		assertThat(api.get("/api/v1/disputes/" + theirDispute, mine.bearer())).hasStatus(404);
		assertThat(api.post("/api/v1/disputes/" + theirDispute + "/evidence", mine.bearer(), Map.of("evidence", "x"))).hasStatus(404);
		assertThat(api.post("/api/v1/dev/disputes/" + theirDispute + "/decide", mine.bearer(), Map.of("outcome", "LOST"))).hasStatus(404);
		assertThat(api.post("/api/v1/dev/disputes/open", mine.bearer(),
				Map.of("paymentId", theirPayment.toString(), "reason", "OTHER"))).hasStatus(404);
		assertThat(api.body(api.get("/api/v1/disputes", mine.bearer()))).isEmpty();
		assertThat(api.body(api.get("/api/v1/disputes", other.bearer()))).hasSize(1);
		assertThat(disputeStatus(theirDispute)).isEqualTo("OPEN");
	}

	@Test
	void everyStepIsAuditedAndTheEvidenceTextIsNotCopiedIntoTheAuditLog() {
		Session s = api.signup();
		UUID payment = api.capturedPayment(s, TestCard.APPROVED.number(), 80_000);
		String id = openDispute(s, payment).get("id").asString();
		api.post("/api/v1/disputes/" + id + "/evidence", s.bearer(), Map.of("evidence", "customer-private-address-12-MG-Road"));

		List<Map<String, Object>> rows = jdbc.queryForList(
				"SELECT * FROM audit_logs WHERE merchant_id = ? AND action LIKE 'DISPUTE_%' ORDER BY id", s.merchantId());

		assertThat(rows).extracting(r -> r.get("action")).contains("DISPUTE_OPEN", "DISPUTE_EVIDENCE");
		assertThat(rows.toString()).doesNotContain("customer-private-address");
	}

	private <T> List<T> runTogether(int threads, java.util.function.IntFunction<T> task) throws Exception {
		ExecutorService pool = Executors.newFixedThreadPool(threads);
		CountDownLatch go = new CountDownLatch(1);
		try {
			List<Future<T>> futures = new ArrayList<>();
			for (int i = 0; i < threads; i++) {
				int n = i;
				futures.add(pool.submit(() -> {
					go.await();
					return task.apply(n);
				}));
			}
			go.countDown();
			List<T> results = new ArrayList<>();
			for (Future<T> f : futures) {
				results.add(f.get());
			}
			return results;
		}
		finally {
			pool.shutdownNow();
		}
	}

}
