package com.payforge.payment;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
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

import com.payforge.acquirer.FakeAcquirer;
import com.payforge.acquirer.TestCard;
import com.payforge.support.IntegrationTest;
import com.payforge.support.TestApi;
import com.payforge.support.TestApi.Session;

import tools.jackson.databind.JsonNode;

/**
 * Phase 9: operations whose answer was lost are settled by ASKING the bank, never by sending them again.
 * (The fake bank's test cards decide what it did before the answer got lost.)
 */
@IntegrationTest
class PendingResolverTests {

	@Autowired
	TestApi api;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	FakeAcquirer bank;

	@Autowired
	PendingResolver resolver;

	private String status(UUID id) {
		return jdbc.queryForObject("SELECT status FROM payments WHERE id = ?", String.class, id);
	}

	private UUID createPending(Session s, TestCard card) {
		JsonNode payment = api.body(api.createPayment(s, card.number(), 50_000));
		return UUID.fromString(payment.get("id").asString());
	}

	@Test
	void anAuthorizationThatTimedOutButSucceededBecomesAuthorized() {
		Session s = api.signup();
		UUID id = createPending(s, TestCard.AUTHORIZE_TIMEOUT_APPROVED);
		assertThat(status(id)).isEqualTo("PROCESSING");

		resolver.resolveStuck();

		assertThat(status(id)).isEqualTo("AUTHORIZED");
		// Settled by asking, not by sending again: the bank saw the authorization exactly once.
		assertThat(bank.callCount("auth:" + id)).isEqualTo(1);
	}

	@Test
	void anAuthorizationThatNeverReachedTheBankBecomesFailed() {
		Session s = api.signup();
		UUID id = createPending(s, TestCard.AUTHORIZE_TIMEOUT_LOST);

		resolver.resolveStuck();

		assertThat(status(id)).isEqualTo("FAILED");
		assertThat(jdbc.queryForObject("SELECT failure_reason FROM payments WHERE id = ?", String.class, id))
			.isEqualTo("no_response_from_bank");
	}

	@Test
	void aCaptureThatTimedOutButSucceededBecomesCapturedWithoutASecondBankCall() {
		Session s = api.signup();
		UUID id = api.authorizedPayment(s, TestCard.CAPTURE_TIMEOUT.number(), 50_000);
		assertThat(api.post("/api/v1/payments/" + id + "/capture", s.bearer(), Map.of())).hasStatus(202);
		assertThat(status(id)).isEqualTo("CAPTURE_PENDING");

		resolver.resolveStuck();

		assertThat(status(id)).isEqualTo("CAPTURED");
		assertThat(bank.callCount("capture:" + id)).isEqualTo(1); // no double capture
		// ...and the merchant's webhook/activity event for it exists, exactly once.
		assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox_events WHERE aggregate_id = ? AND event_type = 'payment.captured'",
				Integer.class, id)).isEqualTo(1);
	}

	@Test
	void aVoidThatTimedOutButSucceededBecomesVoided() {
		Session s = api.signup();
		UUID id = api.authorizedPayment(s, TestCard.VOID_TIMEOUT.number(), 50_000);
		assertThat(api.post("/api/v1/payments/" + id + "/void", s.bearer(), Map.of())).hasStatus(202);

		resolver.resolveStuck();

		assertThat(status(id)).isEqualTo("VOIDED");
		assertThat(bank.callCount("void:" + id)).isEqualTo(1);
	}

	@Test
	void aRefundThatTimedOutButSucceededIsSettledAndTheTotalsAreRight() {
		Session s = api.signup();
		UUID id = api.capturedPayment(s, TestCard.REFUND_TIMEOUT.number(), 50_000);
		assertThat(api.post("/api/v1/payments/" + id + "/refunds", s.bearer(), Map.of())).hasStatus(202);
		assertThat(status(id)).isEqualTo("REFUND_INITIATED");

		resolver.resolveStuck();

		assertThat(status(id)).isEqualTo("REFUNDED");
		assertThat(jdbc.queryForObject("SELECT amount_refunded_paise FROM payments WHERE id = ?", Long.class, id))
			.isEqualTo(50_000L);
		assertThat(jdbc.queryForObject("SELECT status FROM refunds WHERE payment_id = ?", String.class, id))
			.isEqualTo("SUCCEEDED");
	}

	@Test
	void freshOperationsAreLeftAloneUntilTheyAreOldEnough() {
		Session s = api.signup();
		UUID id = createPending(s, TestCard.AUTHORIZE_TIMEOUT_APPROVED);

		int settled = resolver.resolveStuck(Duration.ofHours(1)); // nothing is that old

		assertThat(settled).isZero();
		assertThat(status(id)).isEqualTo("PROCESSING");
	}

	@Test
	void settledPaymentsAreNotTouchedAgain() {
		Session s = api.signup();
		UUID id = createPending(s, TestCard.AUTHORIZE_TIMEOUT_APPROVED);
		resolver.resolveStuck();
		int eventsAfterFirst = jdbc.queryForObject("SELECT count(*) FROM outbox_events WHERE aggregate_id = ?", Integer.class, id);

		resolver.resolveStuck();
		resolver.resolveStuck();

		assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox_events WHERE aggregate_id = ?", Integer.class, id))
			.isEqualTo(eventsAfterFirst);
	}

	@Test
	void severalResolversAtOnceSettleEachPaymentExactlyOnce() throws Exception {
		Session s = api.signup();
		List<UUID> ids = new ArrayList<>();
		for (int i = 0; i < 6; i++) {
			ids.add(createPending(s, TestCard.AUTHORIZE_TIMEOUT_APPROVED));
		}
		int threads = 4;
		ExecutorService pool = Executors.newFixedThreadPool(threads);
		CountDownLatch go = new CountDownLatch(1);
		try {
			List<Future<Integer>> runs = new ArrayList<>();
			for (int i = 0; i < threads; i++) {
				runs.add(pool.submit(() -> {
					go.await();
					return resolver.resolveStuck();
				}));
			}
			go.countDown();
			for (Future<Integer> run : runs) {
				run.get(); // none of them may throw
			}
		}
		finally {
			pool.shutdownNow();
		}

		for (UUID id : ids) {
			assertThat(status(id)).isEqualTo("AUTHORIZED");
			assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox_events WHERE aggregate_id = ? AND event_type = 'payment.authorized'",
					Integer.class, id)).isEqualTo(1);
		}
	}

}
