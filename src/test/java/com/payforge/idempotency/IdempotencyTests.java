package com.payforge.idempotency;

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
import org.springframework.test.web.servlet.assertj.MvcTestResult;

import com.payforge.acquirer.FakeAcquirer;
import com.payforge.acquirer.TestCard;
import com.payforge.support.IntegrationTest;
import com.payforge.support.TestApi;
import com.payforge.support.TestApi.Session;

import tools.jackson.databind.JsonNode;

/** The behaviour of the Idempotency-Key header (known issues 1 and 2). */
@IntegrationTest
class IdempotencyTests {

	@Autowired
	TestApi api;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	FakeAcquirer bank;

	@Autowired
	IdempotencyService idempotency;

	private MvcTestResult create(Session s, String key, long amount) {
		return api.postWithKey("/api/v1/payments", s.bearer(), TestApi.paymentBody(TestCard.APPROVED.number(), amount),
				key);
	}

	@Test
	void theHeaderIsRequired() {
		Session s = api.signup();
		MvcTestResult result = create(s, null, 10_000);
		assertThat(result).hasStatus(400);
		assertThat(api.body(result).get("code").asString()).isEqualTo("idempotency_key_required");
	}

	@Test
	void aMalformedKeyIsRejected() {
		Session s = api.signup();
		assertThat(create(s, "has spaces", 10_000)).hasStatus(400);
		assertThat(create(s, "x".repeat(101), 10_000)).hasStatus(400);
	}

	@Test
	void repeatingARequestReturnsTheStoredAnswerAndDoesNotChargeTwice() {
		Session s = api.signup();
		String key = UUID.randomUUID().toString();

		MvcTestResult first = create(s, key, 49_900);
		MvcTestResult second = create(s, key, 49_900);

		assertThat(first).hasStatus(201);
		assertThat(second).hasStatus(201);
		assertThat(second.getResponse().getHeader("Idempotent-Replayed")).isEqualTo("true");
		assertThat(first.getResponse().getHeader("Idempotent-Replayed")).isNull();
		JsonNode a = api.body(first);
		JsonNode b = api.body(second);
		assertThat(b).isEqualTo(a);
		assertThat(second.getResponse().getHeader("Location")).isEqualTo("/api/v1/payments/" + a.get("id").asString());
		assertThat(jdbc.queryForObject("SELECT count(*) FROM payments WHERE merchant_id = ?", Integer.class,
				s.merchantId())).isEqualTo(1);
		assertThat(bank.callCount("auth:" + a.get("id").asString())).isEqualTo(1);
	}

	@Test
	void theSameKeyWithADifferentBodyIsRejected() {
		Session s = api.signup();
		String key = UUID.randomUUID().toString();
		assertThat(create(s, key, 10_000)).hasStatus(201);

		MvcTestResult other = create(s, key, 20_000);

		assertThat(other).hasStatus(422);
		assertThat(api.body(other).get("code").asString()).isEqualTo("idempotency_key_reused");
		assertThat(jdbc.queryForObject("SELECT count(*) FROM payments WHERE merchant_id = ?", Integer.class,
				s.merchantId())).isEqualTo(1);
	}

	@Test
	void theSameKeyOnADifferentPaymentIsRejected() {
		Session s = api.signup();
		UUID a = api.authorizedPayment(s, TestCard.APPROVED.number(), 10_000);
		UUID b = api.authorizedPayment(s, TestCard.APPROVED.number(), 10_000);
		String key = UUID.randomUUID().toString();

		assertThat(api.postWithKey("/api/v1/payments/" + a + "/capture", s.bearer(), Map.of(), key)).hasStatus(200);
		// The path is part of the fingerprint: the key cannot be recycled for another payment.
		assertThat(api.postWithKey("/api/v1/payments/" + b + "/capture", s.bearer(), Map.of(), key)).hasStatus(422);
	}

	@Test
	void keysBelongToTheMerchantThatSentThem() {
		Session one = api.signup();
		Session two = api.signup();
		String key = "order-1001";

		MvcTestResult a = create(one, key, 10_000);
		MvcTestResult b = create(two, key, 10_000);

		assertThat(a).hasStatus(201);
		assertThat(b).hasStatus(201);
		assertThat(b.getResponse().getHeader("Idempotent-Replayed")).isNull();
		assertThat(api.body(a).get("id")).isNotEqualTo(api.body(b).get("id"));
	}

	@Test
	void aRepeatedCaptureReturnsTheSameAnswerInsteadOfAnIllegalTransition() {
		Session s = api.signup();
		UUID id = api.authorizedPayment(s, TestCard.APPROVED.number(), 10_000);
		String key = UUID.randomUUID().toString();
		String uri = "/api/v1/payments/" + id + "/capture";

		assertThat(api.postWithKey(uri, s.bearer(), Map.of(), key)).hasStatus(200);
		MvcTestResult again = api.postWithKey(uri, s.bearer(), Map.of(), key);

		assertThat(again).hasStatus(200);
		assertThat(again.getResponse().getHeader("Idempotent-Replayed")).isEqualTo("true");
		// A NEW key is a new request, and the payment is already captured: 409.
		assertThat(api.postWithKey(uri, s.bearer(), Map.of(), UUID.randomUUID().toString())).hasStatus(409);
	}

	@Test
	void aRequestThatEndedWithAnErrorMayBeRetriedWithTheSameKey() {
		Session s = api.signup();
		UUID id = UUID.randomUUID(); // does not exist
		String key = UUID.randomUUID().toString();
		String uri = "/api/v1/payments/" + id + "/capture";

		assertThat(api.postWithKey(uri, s.bearer(), Map.of(), key)).hasStatus(404);
		assertThat(jdbc.queryForObject("SELECT status FROM idempotency_keys WHERE merchant_id = ? AND idem_key = ?",
				String.class, s.merchantId(), key)).isEqualTo("FAILED");
		// Errors are not stored as "the answer": the same key runs again (and 404s again).
		assertThat(api.postWithKey(uri, s.bearer(), Map.of(), key)).hasStatus(404);
	}

	@Test
	void aTimeoutAnswerIsReplayedWithoutCallingTheBankAgain() {
		Session s = api.signup();
		String key = UUID.randomUUID().toString();
		MvcTestResult first = api.postWithKey("/api/v1/payments", s.bearer(),
				TestApi.paymentBody(TestCard.AUTHORIZE_TIMEOUT_APPROVED.number(), 10_000), key);
		assertThat(first).hasStatus(202);
		String id = api.body(first).get("id").asString();

		MvcTestResult again = api.postWithKey("/api/v1/payments", s.bearer(),
				TestApi.paymentBody(TestCard.AUTHORIZE_TIMEOUT_APPROVED.number(), 10_000), key);

		assertThat(again).hasStatus(202);
		assertThat(api.body(again).get("id").asString()).isEqualTo(id);
		assertThat(bank.callCount("auth:" + id)).isEqualTo(1);
	}

	@Test
	void aKeyThatIsStillProcessingGetsAConflictWithRetryAfter() {
		Session s = api.signup();
		String key = UUID.randomUUID().toString();
		// Simulate a request in flight: the claim exists, the response does not.
		MvcTestResult probe = create(s, "probe-" + key, 10_000);
		String hash = jdbc.queryForObject("SELECT request_hash FROM idempotency_keys WHERE idem_key = ?",
				String.class, "probe-" + key);
		assertThat(probe).hasStatus(201);
		jdbc.update("UPDATE idempotency_keys SET status = 'PROCESSING', response_status = NULL, response_body = NULL "
				+ "WHERE idem_key = ?", "probe-" + key);

		MvcTestResult retry = create(s, "probe-" + key, 10_000);

		assertThat(hash).isNotBlank();
		assertThat(retry).hasStatus(409);
		assertThat(api.body(retry).get("code").asString()).isEqualTo("idempotency_in_progress");
		assertThat(retry.getResponse().getHeader("Retry-After")).isEqualTo("1");
	}

	@Test
	void theFingerprintDoesNotContainTheCardNumber() {
		Session s = api.signup();
		String key = UUID.randomUUID().toString();
		create(s, key, 10_000);
		String hash = jdbc.queryForObject("SELECT request_hash FROM idempotency_keys WHERE idem_key = ?", String.class,
				key);
		String body = jdbc.queryForObject("SELECT response_body FROM idempotency_keys WHERE idem_key = ?", String.class,
				key);
		assertThat(hash).matches("[0-9a-f]{64}");
		assertThat(hash + body).doesNotContain(TestCard.APPROVED.number()).doesNotContain("\"cvv\"");
	}

	@Test
	void twentyParallelRequestsWithOneKeyCreateExactlyOnePayment() throws Exception {
		Session s = api.signup();
		String key = UUID.randomUUID().toString();
		int threads = 20;
		ExecutorService pool = Executors.newFixedThreadPool(threads);
		CountDownLatch ready = new CountDownLatch(threads);
		CountDownLatch go = new CountDownLatch(1);
		try {
			List<Future<Integer>> results = new ArrayList<>();
			for (int i = 0; i < threads; i++) {
				results.add(pool.submit(() -> {
					ready.countDown();
					go.await();
					return create(s, key, 75_000).getResponse().getStatus();
				}));
			}
			ready.await();
			go.countDown();
			List<Integer> statuses = new ArrayList<>();
			for (Future<Integer> f : results) {
				statuses.add(f.get());
			}
			// One request ran; the others either replayed its answer (201) or were told it is in progress (409).
			assertThat(statuses).allMatch(code -> code == 201 || code == 409);
			assertThat(statuses).contains(201);
		}
		finally {
			pool.shutdownNow();
		}
		assertThat(jdbc.queryForObject("SELECT count(*) FROM payments WHERE merchant_id = ?", Integer.class,
				s.merchantId())).isEqualTo(1);
		assertThat(jdbc.queryForObject("SELECT count(*) FROM idempotency_keys WHERE merchant_id = ?", Integer.class,
				s.merchantId())).isEqualTo(1);
	}

	// ---------- recovery and cleanup ----------

	@Test
	void aKeyStuckAfterACrashIsResolvedFromThePaymentsRealState() {
		Session s = api.signup();
		String key = UUID.randomUUID().toString();
		JsonNode payment = api.body(create(s, key, 10_000));
		// The process died after the payment was created but before the response was stored.
		jdbc.update("UPDATE idempotency_keys SET status = 'PROCESSING', response_status = NULL, response_body = NULL, "
				+ "created_at = now() - interval '1 hour' WHERE merchant_id = ? AND idem_key = ?", s.merchantId(), key);

		assertThat(idempotency.recoverStuck()).isGreaterThanOrEqualTo(1);

		MvcTestResult retry = create(s, key, 10_000);
		assertThat(retry).hasStatus(200);
		assertThat(api.body(retry).get("id")).isEqualTo(payment.get("id"));
		assertThat(jdbc.queryForObject("SELECT count(*) FROM payments WHERE merchant_id = ?", Integer.class,
				s.merchantId())).isEqualTo(1);
	}

	@Test
	void aKeyStuckBeforeAnythingHappenedIsReleased() {
		Session s = api.signup();
		String key = UUID.randomUUID().toString();
		jdbc.update("INSERT INTO idempotency_keys (id, merchant_id, idem_key, request_hash, status, created_at, "
				+ "expires_at) VALUES (uuidv7(), ?, ?, 'x', 'PROCESSING', now() - interval '1 hour', "
				+ "now() + interval '1 day')", s.merchantId(), key);

		idempotency.recoverStuck();

		assertThat(jdbc.queryForObject("SELECT count(*) FROM idempotency_keys WHERE idem_key = ?", Integer.class, key))
			.isZero();
	}

	@Test
	void expiredKeysAreDeletedAndCanBeReused() {
		Session s = api.signup();
		String key = UUID.randomUUID().toString();
		create(s, key, 10_000);
		jdbc.update("UPDATE idempotency_keys SET expires_at = now() - interval '1 minute' WHERE idem_key = ?", key);

		// Even before the cleanup job runs, an expired key behaves as if it were gone.
		MvcTestResult reused = create(s, key, 20_000);
		assertThat(reused).hasStatus(201);
		assertThat(reused.getResponse().getHeader("Idempotent-Replayed")).isNull();

		jdbc.update("UPDATE idempotency_keys SET expires_at = now() - interval '1 minute' WHERE idem_key = ?", key);
		assertThat(idempotency.deleteExpired()).isGreaterThanOrEqualTo(1);
		assertThat(jdbc.queryForObject("SELECT count(*) FROM idempotency_keys WHERE idem_key = ?", Integer.class, key))
			.isZero();
		assertThat(Duration.ofHours(24)).isPositive();
	}

}
