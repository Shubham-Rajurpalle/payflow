package com.payforge.threeds;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Timestamp;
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
import org.springframework.test.context.TestPropertySource;

import com.payforge.acquirer.FakeAcquirer;
import com.payforge.acquirer.TestCard;
import com.payforge.support.IntegrationTest;
import com.payforge.support.TestApi;
import com.payforge.support.TestApi.Session;

import tools.jackson.databind.JsonNode;

/**
 * Phase 10 acceptance: the 3-D Secure lifecycle, including "an expired challenge fails the payment".
 * A payment over 50,000 rupees is challenged by the platform's default amount rule.
 */
@IntegrationTest
@TestPropertySource(properties = "payforge.fraud.enabled=true")
class ThreeDsTests {

	private static final long BIG = 6_000_000L;

	@Autowired
	TestApi api;

	@Autowired
	FakeAcquirer bank;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	ChallengeCoordinator coordinator;

	@Autowired
	ThreeDsService sessions;

	/** A challenged payment: its id and the token in the customer's link. */
	record Challenged(Session merchant, UUID paymentId, String token) {
	}

	private Challenged challenged() {
		return challenged(TestCard.APPROVED.number());
	}

	private Challenged challenged(String card) {
		Session s = api.signup();
		JsonNode payment = api.body(api.createPayment(s, card, BIG));
		assertThat(payment.get("status").asString()).isEqualTo("REQUIRES_ACTION");
		return new Challenged(s, UUID.fromString(payment.get("id").asString()), payment.get("nextAction").get("token").asString());
	}

	private JsonNode submit(String token, String code) {
		return api.body(api.post("/api/v1/3ds/" + token + "/complete", null, Map.of("code", code)));
	}

	private String status(UUID paymentId) {
		return jdbc.queryForObject("SELECT status FROM payments WHERE id = ?", String.class, paymentId);
	}

	private String reason(UUID paymentId) {
		return jdbc.queryForObject("SELECT failure_reason FROM payments WHERE id = ?", String.class, paymentId);
	}

	private void makeExpired(String token) {
		jdbc.update("UPDATE three_ds_sessions SET expires_at = ? WHERE token = ?",
				Timestamp.from(Instant.now().minusSeconds(60)), token);
	}

	private Map<String, Object> session(String token) {
		return jdbc.queryForMap("SELECT status, settled, attempts, card_cipher FROM three_ds_sessions WHERE token = ?", token);
	}

	// ---------- the page the customer sees ----------

	@Test
	void theChallengePageNeedsNoLoginAndShowsWhatIsBeingApproved() {
		Challenged c = challenged();

		JsonNode view = api.body(api.get("/api/v1/3ds/" + c.token(), null));

		assertThat(view.get("amountPaise").asLong()).isEqualTo(BIG);
		assertThat(view.get("currency").asString()).isEqualTo("INR");
		assertThat(view.get("cardLast4").asString()).isEqualTo("1111");
		assertThat(view.get("attemptsLeft").asInt()).isEqualTo(3);
		assertThat(view.get("hint").asString()).contains("123456"); // tests and the demo show the hint
		assertThat(view.toString()).doesNotContain("4111111111111111");
	}

	@Test
	void anUnknownTokenIsNotFound() {
		assertThat(api.get("/api/v1/3ds/" + "0".repeat(32), null)).hasStatus(404);
		assertThat(api.post("/api/v1/3ds/" + "0".repeat(32) + "/complete", null, Map.of("code", "123456"))).hasStatus(404);
	}

	// ---------- success ----------

	@Test
	void theCorrectCodeSendsThePaymentToTheBankAndAuthorizesIt() {
		Challenged c = challenged();

		JsonNode done = submit(c.token(), "123456");

		assertThat(done.get("status").asString()).isEqualTo("VERIFIED");
		assertThat(done.get("paymentStatus").asString()).isEqualTo("AUTHORIZED");
		assertThat(status(c.paymentId())).isEqualTo("AUTHORIZED");
		assertThat(bank.callCount("auth:" + c.paymentId())).isEqualTo(1);
		// The merchant can now capture it like any other payment.
		assertThat(api.post("/api/v1/payments/" + c.paymentId() + "/capture", c.merchant().bearer(), Map.of())).hasStatus(200);
		assertThat(jdbc.queryForList("SELECT event_type FROM outbox_events WHERE aggregate_id = ? ORDER BY seq", String.class,
				c.paymentId())).containsExactly("payment.requires_action", "payment.authorized", "payment.captured");
		assertThat(jdbc.queryForList("SELECT to_status FROM payment_status_history WHERE payment_id = ? ORDER BY id",
				String.class, c.paymentId())).containsExactly("INITIATED", "REQUIRES_ACTION", "PROCESSING", "AUTHORIZED", "CAPTURE_PENDING", "CAPTURED");
	}

	@Test
	void afterTheChallengeTheCardIsGoneFromTheDatabase() {
		Challenged c = challenged();
		String whileOpen = (String) session(c.token()).get("card_cipher");
		assertThat(whileOpen).as("held encrypted while open").isNotBlank().doesNotContain("4111111111111111");

		submit(c.token(), "123456");

		Map<String, Object> after = session(c.token());
		assertThat(after.get("card_cipher")).isNull();
		assertThat(after.get("settled")).isEqualTo(true);
	}

	@Test
	void aWrongCodeCostsAnAttemptAndTheNextCorrectOneStillWorks() {
		Challenged c = challenged();

		JsonNode wrong = submit(c.token(), "000000");
		assertThat(wrong.get("status").asString()).isEqualTo("PENDING");
		assertThat(wrong.get("attemptsLeft").asInt()).isEqualTo(2);
		assertThat(status(c.paymentId())).isEqualTo("REQUIRES_ACTION");

		assertThat(submit(c.token(), "123456").get("paymentStatus").asString()).isEqualTo("AUTHORIZED");
	}

	@Test
	void aBankDeclineAfterTheChallengeStillFailsThePaymentNormally() {
		Challenged c = challenged(TestCard.DECLINED.number());

		JsonNode done = submit(c.token(), "123456");

		assertThat(done.get("status").asString()).isEqualTo("VERIFIED"); // the challenge passed...
		assertThat(done.get("paymentStatus").asString()).isEqualTo("FAILED"); // ...the bank still said no
		assertThat(reason(c.paymentId())).isEqualTo("card_declined");
	}

	// ---------- failure ----------

	@Test
	void threeWrongCodesFailTheChallengeAndThePayment() {
		Challenged c = challenged();

		assertThat(submit(c.token(), "111111").get("attemptsLeft").asInt()).isEqualTo(2);
		assertThat(submit(c.token(), "222222").get("attemptsLeft").asInt()).isEqualTo(1);
		JsonNode last = submit(c.token(), "333333");

		assertThat(last.get("status").asString()).isEqualTo("FAILED");
		assertThat(status(c.paymentId())).isEqualTo("FAILED");
		assertThat(reason(c.paymentId())).isEqualTo("3ds_failed");
		assertThat(bank.callCount("auth:" + c.paymentId())).isZero();
		assertThat(session(c.token()).get("card_cipher")).isNull();
		// A finished challenge accepts nothing more, not even the right code.
		assertThat(api.post("/api/v1/3ds/" + c.token() + "/complete", null, Map.of("code", "123456"))).hasStatus(409);
		assertThat(status(c.paymentId())).isEqualTo("FAILED");
	}

	// ---------- expiry (acceptance) ----------

	@Test
	void anExpiredChallengeFailsThePaymentEvenWithTheRightCode() {
		Challenged c = challenged();
		makeExpired(c.token());

		JsonNode done = submit(c.token(), "123456");

		assertThat(done.get("status").asString()).isEqualTo("EXPIRED");
		assertThat(status(c.paymentId())).isEqualTo("FAILED");
		assertThat(reason(c.paymentId())).isEqualTo("3ds_expired");
		assertThat(bank.callCount("auth:" + c.paymentId())).as("the bank was never asked").isZero();
		assertThat(session(c.token()).get("card_cipher")).isNull();
	}

	@Test
	void theScheduledJobFailsPaymentsWhoseChallengeNobodyOpened() {
		Challenged c = challenged();
		Challenged stillOpen = challenged();
		makeExpired(c.token());

		int settled = coordinator.reconcile();

		assertThat(settled).isGreaterThanOrEqualTo(1);
		assertThat(status(c.paymentId())).isEqualTo("FAILED");
		assertThat(reason(c.paymentId())).isEqualTo("3ds_expired");
		assertThat(session(c.token())).containsEntry("status", "EXPIRED").containsEntry("settled", true);
		assertThat(status(stillOpen.paymentId())).as("an open challenge is left alone").isEqualTo("REQUIRES_ACTION");
		// Running it again changes nothing.
		coordinator.reconcile();
		assertThat(status(c.paymentId())).isEqualTo("FAILED");
		assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox_events WHERE aggregate_id = ? AND event_type = 'payment.failed'",
				Integer.class, c.paymentId())).isEqualTo(1);
	}

	// ---------- races and crashes ----------

	@Test
	void fourCustomersSubmittingTheCorrectCodeAtOnceAuthorizeExactlyOnce() throws Exception {
		Challenged c = challenged();
		int threads = 4;
		ExecutorService pool = Executors.newFixedThreadPool(threads);
		CountDownLatch go = new CountDownLatch(1);
		try {
			List<Future<Integer>> codes = new ArrayList<>();
			for (int i = 0; i < threads; i++) {
				codes.add(pool.submit(() -> {
					go.await();
					return api.post("/api/v1/3ds/" + c.token() + "/complete", null, Map.of("code", "123456"))
						.getResponse().getStatus();
				}));
			}
			go.countDown();
			List<Integer> results = new ArrayList<>();
			for (Future<Integer> f : codes) {
				results.add(f.get());
			}

			assertThat(results).filteredOn(code -> code == 200).hasSize(1);
			assertThat(results).filteredOn(code -> code == 409).hasSize(threads - 1);
		}
		finally {
			pool.shutdownNow();
		}
		assertThat(status(c.paymentId())).isEqualTo("AUTHORIZED");
		assertThat(bank.callCount("auth:" + c.paymentId())).as("one bank call, not four").isEqualTo(1);
	}

	@Test
	void guessesSentInParallelCannotBeatTheAttemptLimit() throws Exception {
		Challenged c = challenged();
		int threads = 8;
		ExecutorService pool = Executors.newFixedThreadPool(threads);
		CountDownLatch go = new CountDownLatch(1);
		try {
			List<Future<Integer>> codes = new ArrayList<>();
			for (int i = 0; i < threads; i++) {
				String guess = String.format("%06d", i); // none of them is 123456
				codes.add(pool.submit(() -> {
					go.await();
					return api.post("/api/v1/3ds/" + c.token() + "/complete", null, Map.of("code", guess)).getResponse().getStatus();
				}));
			}
			go.countDown();
			for (Future<Integer> f : codes) {
				f.get();
			}
		}
		finally {
			pool.shutdownNow();
		}

		// Only 3 guesses were ever evaluated; the rest were refused because the challenge had ended.
		assertThat(session(c.token())).containsEntry("status", "FAILED").containsEntry("attempts", 3);
		assertThat(status(c.paymentId())).isEqualTo("FAILED");
	}

	@Test
	void ifTheServerDiesAfterTheCodeWasAcceptedTheSafetyNetFinishesTheJob() {
		Challenged c = challenged();
		// Simulate the crash: the challenge records "verified" but the payment is never resumed.
		sessions.attempt(c.token(), "123456");
		assertThat(status(c.paymentId())).isEqualTo("REQUIRES_ACTION");
		assertThat(session(c.token())).containsEntry("status", "VERIFIED").containsEntry("settled", false);

		coordinator.reconcile();

		assertThat(status(c.paymentId())).isEqualTo("AUTHORIZED");
		assertThat(bank.callCount("auth:" + c.paymentId())).isEqualTo(1);
		assertThat(session(c.token()).get("card_cipher")).isNull();
		coordinator.reconcile();
		assertThat(bank.callCount("auth:" + c.paymentId())).as("the second run does nothing").isEqualTo(1);
	}

	@Test
	void ifTheServerDiesAfterTheChallengeFailedTheSafetyNetFailsThePayment() {
		Challenged c = challenged();
		makeExpired(c.token());
		// Crash simulation: the challenge is marked expired, but the payment is not told.
		sessions.expireDue();
		assertThat(status(c.paymentId())).isEqualTo("REQUIRES_ACTION");

		coordinator.reconcile();

		assertThat(status(c.paymentId())).isEqualTo("FAILED");
		assertThat(reason(c.paymentId())).isEqualTo("3ds_expired");
	}

}
