package com.payforge.acquirer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import org.junit.jupiter.api.Test;

import com.payforge.acquirer.AcquirerResult.Approved;
import com.payforge.acquirer.AcquirerResult.Declined;

/**
 * Phase 9 acceptance: the breaker opens and fails fast; retries only when the request provably never reached
 * the bank; a timeout is never retried (no double capture); the bulkhead refuses extra concurrent calls.
 * Plain unit tests: the "bank" is a lambda that does whatever the test scripts.
 */
class ResilientAcquirerClientTests {

	/** A scripted bank: each call runs the next behaviour and is counted. */
	static class ScriptedBank implements AcquirerClient {

		final AtomicInteger calls = new AtomicInteger();

		volatile Supplier<AcquirerResult> behaviour = () -> new Approved("acq_1");

		@Override
		public AcquirerResult authorize(AuthorizationRequest request) {
			calls.incrementAndGet();
			return behaviour.get();
		}

		@Override
		public AcquirerResult capture(String reference, String acquirerRef, long amountPaise) {
			calls.incrementAndGet();
			return behaviour.get();
		}

		@Override
		public AcquirerResult voidAuthorization(String reference, String acquirerRef) {
			calls.incrementAndGet();
			return behaviour.get();
		}

		@Override
		public AcquirerResult refund(String reference, String acquirerRef, long amountPaise) {
			calls.incrementAndGet();
			return behaviour.get();
		}

		@Override
		public Optional<AcquirerResult> status(String reference) {
			calls.incrementAndGet();
			return Optional.empty();
		}

	}

	private static ResilienceProperties props(int attempts, int window, int minCalls, int ratePercent, Duration openFor,
			Duration timeout, int bulkhead) {
		return new ResilienceProperties(timeout, attempts, Duration.ofMillis(1), window, minCalls, ratePercent, openFor, 2,
				bulkhead);
	}

	private static ResilienceProperties defaults() {
		return props(3, 10, 5, 50, Duration.ofSeconds(30), Duration.ofSeconds(2), 20);
	}

	private static AcquirerResult unavailable() {
		throw new AcquirerUnavailableException("connection refused");
	}

	private static AcquirerResult timeout() {
		throw new AcquirerTimeoutException("read timed out");
	}

	// ---------- retry: only when it is safe ----------

	@Test
	void unavailableIsRetriedAndTheLaterSuccessIsReturned() {
		ScriptedBank bank = new ScriptedBank();
		AtomicInteger n = new AtomicInteger();
		bank.behaviour = () -> n.incrementAndGet() < 3 ? unavailable() : new Approved("acq_ok");
		ResilientAcquirerClient client = new ResilientAcquirerClient(bank, defaults());

		AcquirerResult result = client.capture("capture:1", "acq_1", 100);

		assertThat(result).isEqualTo(new Approved("acq_ok"));
		assertThat(bank.calls.get()).isEqualTo(3);
	}

	@Test
	void unavailableIsGivenUpAfterTheConfiguredAttempts() {
		ScriptedBank bank = new ScriptedBank();
		bank.behaviour = ResilientAcquirerClientTests::unavailable;
		ResilientAcquirerClient client = new ResilientAcquirerClient(bank, defaults());

		assertThatThrownBy(() -> client.refund("refund:1", "acq_1", 100)).isInstanceOf(AcquirerUnavailableException.class);
		assertThat(bank.calls.get()).isEqualTo(3);
	}

	@Test
	void aTimeoutIsNeverRetriedForAnyOperation() {
		for (int op = 0; op < 4; op++) {
			ScriptedBank bank = new ScriptedBank();
			bank.behaviour = ResilientAcquirerClientTests::timeout;
			ResilientAcquirerClient client = new ResilientAcquirerClient(bank, defaults());
			int which = op;

			assertThatThrownBy(() -> {
				switch (which) {
					case 0 -> client.authorize(new AuthorizationRequest("auth:1", 100, "INR", new CardDetails("4111111111111111", 12, 2035, "123")));
					case 1 -> client.capture("capture:1", "acq_1", 100);
					case 2 -> client.voidAuthorization("void:1", "acq_1");
					default -> client.refund("refund:1", "acq_1", 100);
				}
			}).isInstanceOf(AcquirerTimeoutException.class);
			// Exactly one request reached the bank. A second capture could charge the customer twice.
			assertThat(bank.calls.get()).as("operation %d", op).isEqualTo(1);
		}
	}

	@Test
	void aDeclineIsAnAnswerNotAnErrorAndIsNeverRetried() {
		ScriptedBank bank = new ScriptedBank();
		bank.behaviour = () -> new Declined("card_declined", "The card was declined");
		ResilientAcquirerClient client = new ResilientAcquirerClient(bank, defaults());

		assertThat(client.capture("capture:1", "acq_1", 100)).isInstanceOf(Declined.class);
		assertThat(bank.calls.get()).isEqualTo(1);
	}

	@Test
	void aSlowBankIsAbandonedAsAnUnknownOutcomeNotAFailure() {
		ScriptedBank bank = new ScriptedBank();
		bank.behaviour = () -> {
			try {
				Thread.sleep(2_000);
			}
			catch (InterruptedException ex) {
				Thread.currentThread().interrupt();
			}
			return new Approved("acq_late");
		};
		ResilientAcquirerClient client = new ResilientAcquirerClient(bank,
				props(3, 10, 5, 50, Duration.ofSeconds(30), Duration.ofMillis(150), 20));

		long started = System.nanoTime();
		assertThatThrownBy(() -> client.capture("capture:1", "acq_1", 100)).isInstanceOf(AcquirerTimeoutException.class);
		long millis = (System.nanoTime() - started) / 1_000_000;

		assertThat(millis).isLessThan(1_500); // gave up at about 150 ms, did not wait for the bank
		assertThat(bank.calls.get()).isEqualTo(1);
	}

	// ---------- circuit breaker ----------

	@Test
	void theCircuitOpensAfterEnoughFailuresAndThenFailsFastWithoutCallingTheBank() {
		ScriptedBank bank = new ScriptedBank();
		bank.behaviour = ResilientAcquirerClientTests::timeout;
		// window 6, judge after 4 calls, open at 50 % failures
		ResilientAcquirerClient client = new ResilientAcquirerClient(bank,
				props(1, 6, 4, 50, Duration.ofSeconds(30), Duration.ofSeconds(2), 20));
		for (int i = 0; i < 4; i++) {
			assertThatThrownBy(() -> client.capture("capture:x", "acq_1", 100)).isInstanceOf(AcquirerTimeoutException.class);
		}
		assertThat(client.health().circuit()).isEqualTo("OPEN");
		int callsBefore = bank.calls.get();

		long started = System.nanoTime();
		for (int i = 0; i < 20; i++) {
			assertThatThrownBy(() -> client.capture("capture:x", "acq_1", 100)).isInstanceOf(AcquirerUnavailableException.class)
				.hasMessageContaining("circuit is open");
		}
		long millis = (System.nanoTime() - started) / 1_000_000;

		assertThat(bank.calls.get()).isEqualTo(callsBefore); // not one of the 20 reached the bank
		assertThat(millis).isLessThan(500); // and each refusal was immediate
		assertThat(client.health().refusedByCircuit()).isEqualTo(20);
	}

	@Test
	void anOpenCircuitIsNotRetried() {
		ScriptedBank bank = new ScriptedBank();
		bank.behaviour = ResilientAcquirerClientTests::unavailable;
		ResilientAcquirerClient client = new ResilientAcquirerClient(bank,
				props(3, 4, 4, 50, Duration.ofSeconds(30), Duration.ofSeconds(2), 20));
		// 2 requests x 3 attempts = 6 failed calls: the circuit opens along the way
		for (int i = 0; i < 2; i++) {
			assertThatThrownBy(() -> client.capture("capture:x", "acq_1", 100)).isInstanceOf(AcquirerUnavailableException.class);
		}
		assertThat(client.health().circuit()).isEqualTo("OPEN");
		int before = bank.calls.get();

		assertThatThrownBy(() -> client.capture("capture:x", "acq_1", 100)).isInstanceOf(AcquirerUnavailableException.class);
		assertThat(bank.calls.get()).isEqualTo(before);
	}

	@Test
	void declinesDoNotOpenTheCircuit() {
		ScriptedBank bank = new ScriptedBank();
		bank.behaviour = () -> new Declined("insufficient_funds", "no");
		ResilientAcquirerClient client = new ResilientAcquirerClient(bank,
				props(1, 6, 4, 50, Duration.ofSeconds(30), Duration.ofSeconds(2), 20));
		for (int i = 0; i < 30; i++) {
			client.capture("capture:x", "acq_1", 100);
		}
		assertThat(client.health().circuit()).isEqualTo("CLOSED");
		assertThat(bank.calls.get()).isEqualTo(30);
	}

	@Test
	void afterTheWaitTheCircuitTestsTheBankAndClosesWhenItRecovered() throws Exception {
		ScriptedBank bank = new ScriptedBank();
		bank.behaviour = ResilientAcquirerClientTests::timeout;
		ResilientAcquirerClient client = new ResilientAcquirerClient(bank,
				props(1, 4, 4, 50, Duration.ofMillis(300), Duration.ofSeconds(2), 20));
		for (int i = 0; i < 4; i++) {
			assertThatThrownBy(() -> client.capture("capture:x", "acq_1", 100)).isInstanceOf(AcquirerTimeoutException.class);
		}
		assertThat(client.health().circuit()).isEqualTo("OPEN");

		bank.behaviour = () -> new Approved("acq_back"); // the bank recovers
		TimeUnit.MILLISECONDS.sleep(400);

		// Half-open: a few trial calls are let through; success closes the circuit.
		assertThat(client.capture("capture:x", "acq_1", 100)).isInstanceOf(Approved.class);
		assertThat(client.capture("capture:x", "acq_1", 100)).isInstanceOf(Approved.class);
		assertThat(client.health().circuit()).isEqualTo("CLOSED");
	}

	@Test
	void ifTheTrialCallsFailTheCircuitOpensAgain() throws Exception {
		ScriptedBank bank = new ScriptedBank();
		bank.behaviour = ResilientAcquirerClientTests::timeout;
		ResilientAcquirerClient client = new ResilientAcquirerClient(bank,
				props(1, 4, 4, 50, Duration.ofMillis(200), Duration.ofSeconds(2), 20));
		for (int i = 0; i < 4; i++) {
			assertThatThrownBy(() -> client.capture("capture:x", "acq_1", 100)).isInstanceOf(AcquirerTimeoutException.class);
		}
		TimeUnit.MILLISECONDS.sleep(300);
		for (int i = 0; i < 2; i++) { // the 2 trial calls, both still failing
			assertThatThrownBy(() -> client.capture("capture:x", "acq_1", 100)).isInstanceOf(AcquirerTimeoutException.class);
		}
		assertThat(client.health().circuit()).isEqualTo("OPEN");
	}

	// ---------- bulkhead ----------

	@Test
	void callsBeyondTheBulkheadAreRefusedAtOnceWhileTheOthersKeepRunning() throws Exception {
		ScriptedBank bank = new ScriptedBank();
		CountDownLatch release = new CountDownLatch(1);
		CountDownLatch started = new CountDownLatch(2);
		bank.behaviour = () -> {
			started.countDown();
			try {
				release.await(5, TimeUnit.SECONDS);
			}
			catch (InterruptedException ex) {
				Thread.currentThread().interrupt();
			}
			return new Approved("acq_1");
		};
		ResilientAcquirerClient client = new ResilientAcquirerClient(bank,
				props(1, 10, 5, 50, Duration.ofSeconds(30), Duration.ofSeconds(10), 2));
		ExecutorService pool = Executors.newFixedThreadPool(2);
		try {
			List<Future<AcquirerResult>> running = new ArrayList<>();
			for (int i = 0; i < 2; i++) {
				running.add(pool.submit(() -> client.capture("capture:x", "acq_1", 100)));
			}
			started.await(2, TimeUnit.SECONDS);

			// Third concurrent call: refused immediately, never reaches the bank.
			long t0 = System.nanoTime();
			assertThatThrownBy(() -> client.capture("capture:y", "acq_1", 100)).isInstanceOf(AcquirerUnavailableException.class)
				.hasMessageContaining("in progress");
			assertThat((System.nanoTime() - t0) / 1_000_000).isLessThan(300);
			assertThat(bank.calls.get()).isEqualTo(2);

			release.countDown();
			for (Future<AcquirerResult> f : running) {
				assertThat(f.get(3, TimeUnit.SECONDS)).isInstanceOf(Approved.class);
			}
			assertThat(client.health().freeBulkheadSlots()).isEqualTo(2);
		}
		finally {
			release.countDown();
			pool.shutdownNow();
		}
	}

	@Test
	void statusQueriesGoThroughTheSameProtection() {
		ScriptedBank bank = new ScriptedBank();
		ResilientAcquirerClient client = new ResilientAcquirerClient(bank, defaults());
		assertThat(client.status("capture:1")).isEmpty();
		assertThat(bank.calls.get()).isEqualTo(1);
	}

}
