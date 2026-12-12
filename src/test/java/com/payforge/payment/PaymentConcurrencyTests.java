package com.payforge.payment;

import static org.assertj.core.api.Assertions.assertThat;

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
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.payforge.acquirer.FakeAcquirer;
import com.payforge.acquirer.TestCard;
import com.payforge.support.IntegrationTest;
import com.payforge.support.TestApi;
import com.payforge.support.TestApi.Session;

/**
 * Money paths under parallel load (Phase 5). Every test sends different Idempotency-Keys,
 * so idempotency does NOT help: only the row lock and the state machine stand between
 * these requests and a double capture or an over-refund.
 */
@IntegrationTest
class PaymentConcurrencyTests {

	@Autowired
	TestApi api;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	FakeAcquirer bank;

	@Autowired
	PlatformTransactionManager transactionManager;

	private List<Integer> runInParallel(int threads, java.util.function.IntFunction<Integer> work) throws Exception {
		ExecutorService pool = Executors.newFixedThreadPool(threads);
		CountDownLatch ready = new CountDownLatch(threads);
		CountDownLatch go = new CountDownLatch(1);
		try {
			List<Future<Integer>> futures = new ArrayList<>();
			for (int i = 0; i < threads; i++) {
				int n = i;
				futures.add(pool.submit(() -> {
					ready.countDown();
					go.await();
					return work.apply(n);
				}));
			}
			ready.await();
			go.countDown();
			List<Integer> results = new ArrayList<>();
			for (Future<Integer> f : futures) {
				results.add(f.get());
			}
			return results;
		}
		finally {
			pool.shutdownNow();
		}
	}

	@Test
	void tenParallelCapturesCaptureExactlyOnce() throws Exception {
		Session s = api.signup();
		UUID id = api.authorizedPayment(s, TestCard.APPROVED.number(), 50_000);

		List<Integer> codes = runInParallel(10,
				n -> api.post("/api/v1/payments/" + id + "/capture", s.bearer(), Map.of()).getResponse().getStatus());

		assertThat(codes.stream().filter(c -> c == 200)).hasSize(1);
		// The losers wait for the lock, then see CAPTURED and get the illegal-transition answer.
		assertThat(codes.stream().filter(c -> c == 409)).hasSize(9);
		assertThat(bank.callCount("capture:" + id)).isEqualTo(1);
		assertThat(jdbc.queryForObject("SELECT status FROM payments WHERE id = ?", String.class, id))
			.isEqualTo("CAPTURED");
		assertThat(jdbc.queryForObject("SELECT count(*) FROM payment_status_history WHERE payment_id = ? "
				+ "AND to_status = 'CAPTURED'", Integer.class, id)).isEqualTo(1);
	}

	@Test
	void aCaptureAndAVoidRaceHasOneWinnerAndTheBankIsToldOnce() throws Exception {
		Session s = api.signup();
		UUID id = api.authorizedPayment(s, TestCard.APPROVED.number(), 50_000);

		List<Integer> codes = runInParallel(2, n -> api
			.post("/api/v1/payments/" + id + (n == 0 ? "/capture" : "/void"), s.bearer(), Map.of())
			.getResponse()
			.getStatus());

		assertThat(codes).containsExactlyInAnyOrder(200, 409);
		String status = jdbc.queryForObject("SELECT status FROM payments WHERE id = ?", String.class, id);
		assertThat(status).isIn("CAPTURED", "VOIDED");
		assertThat(bank.callCount("capture:" + id) + bank.callCount("void:" + id)).isEqualTo(1);
	}

	@Test
	void parallelRefundsNeverRefundMoreThanWasCaptured() throws Exception {
		Session s = api.signup();
		UUID id = api.capturedPayment(s, TestCard.APPROVED.number(), 100_000);

		// 8 requests of 30,000 against a 100,000 payment. While one refund is with the bank the
		// payment is REFUND_INITIATED, so overlapping requests are refused with 409 (one refund
		// at a time per payment). How many get through depends on timing; what must hold always:
		List<Integer> codes = runInParallel(8, n -> api
			.post("/api/v1/payments/" + id + "/refunds", s.bearer(), Map.of("amountPaise", 30_000))
			.getResponse()
			.getStatus());

		long succeeded = codes.stream().filter(c -> c == 201).count();
		assertThat(succeeded).isBetween(1L, 3L);
		assertThat(codes.stream().filter(c -> c != 201 && c != 400 && c != 409)).isEmpty();
		Long refunded = jdbc.queryForObject("SELECT amount_refunded_paise FROM payments WHERE id = ?", Long.class, id);
		// 1. The payment's running total equals what actually succeeded.
		assertThat(refunded).isEqualTo(succeeded * 30_000);
		// 2. The refund rows agree with the total, and nothing is left half-done.
		assertThat(jdbc.queryForObject("SELECT COALESCE(sum(amount_paise), 0) FROM refunds WHERE payment_id = ? "
				+ "AND status = 'SUCCEEDED'", Long.class, id)).isEqualTo(refunded);
		assertThat(jdbc.queryForObject("SELECT count(*) FROM refunds WHERE payment_id = ? AND status = 'PENDING'",
				Integer.class, id)).isZero();
		// 3. Never more than was captured.
		assertThat(refunded).isLessThanOrEqualTo(100_000L);
		assertThat(jdbc.queryForObject("SELECT status FROM payments WHERE id = ?", String.class, id))
			.isEqualTo("PARTIALLY_REFUNDED");
	}

	@Test
	void aRequestWaitingForALockedRowGivesUpWithPaymentBusy() throws Exception {
		Session s = api.signup();
		UUID id = api.authorizedPayment(s, TestCard.APPROVED.number(), 50_000);
		TransactionTemplate tx = new TransactionTemplate(transactionManager);
		CountDownLatch locked = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		ExecutorService holder = Executors.newSingleThreadExecutor();
		try {
			// Another transaction holds the payment's row lock...
			Future<?> holding = holder.submit(() -> tx.executeWithoutResult(status -> {
				jdbc.queryForList("SELECT id FROM payments WHERE id = ? FOR UPDATE", id);
				locked.countDown();
				try {
					release.await();
				}
				catch (InterruptedException ex) {
					Thread.currentThread().interrupt();
				}
			}));
			locked.await();

			// ...so the capture waits lock-timeout (700 ms in tests) and then answers 409 payment_busy.
			long started = System.nanoTime();
			var result = api.post("/api/v1/payments/" + id + "/capture", s.bearer(), Map.of());
			long waitedMs = (System.nanoTime() - started) / 1_000_000;

			assertThat(result).hasStatus(409);
			assertThat(api.body(result).get("code").asString()).isEqualTo("payment_busy");
			assertThat(waitedMs).isBetween(500L, 5_000L);
			release.countDown();
			holding.get();
		}
		finally {
			release.countDown();
			holder.shutdownNow();
		}
		// Nothing was sent to the bank, and once the lock is gone the capture works.
		assertThat(bank.callCount("capture:" + id)).isZero();
		assertThat(api.post("/api/v1/payments/" + id + "/capture", s.bearer(), Map.of())).hasStatus(200);
	}

}
