package com.payforge.acquirer;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeoutException;

import io.github.resilience4j.bulkhead.Bulkhead;
import io.github.resilience4j.bulkhead.BulkheadConfig;
import io.github.resilience4j.bulkhead.BulkheadFullException;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.retry.Retry;
import io.github.resilience4j.retry.RetryConfig;
import io.github.resilience4j.timelimiter.TimeLimiter;
import io.github.resilience4j.timelimiter.TimeLimiterConfig;
import lombok.extern.slf4j.Slf4j;

/**
 * Wraps the real bank client with four protections. The order matters, outermost first:
 *
 * <pre>
 * Bulkhead  ->  Retry  ->  CircuitBreaker  ->  TimeLimiter  ->  the call
 * </pre>
 *
 * <ul>
 * <li><b>Time limit.</b> Stop waiting after {@code timeout}. This produces {@link AcquirerTimeoutException},
 * the UNKNOWN outcome: we stopped waiting, the bank may have finished. It is never turned into a failure.</li>
 * <li><b>Circuit breaker.</b> If most of the last calls failed, stop calling for a while and fail at once
 * ("fail fast"): a bank that is down should not also tie up our threads and make every request wait for
 * its timeout. After {@code openFor} a few trial calls test it; success closes the circuit again.</li>
 * <li><b>Retry, only when it is safe.</b> Only {@link AcquirerUnavailableException} is retried: the request never
 * reached the bank, so nothing happened and a second try cannot do harm (and it carries the same
 * reference, so even a doubt is harmless). A timeout is NEVER retried: a second capture might charge the
 * customer twice. A decline is an answer, not an error, and is never retried.</li>
 * <li><b>Bulkhead.</b> At most N calls to the bank at once. If the bank is slow, requests pile up; without a limit
 * they would use up every thread of the application. The extra ones are refused immediately.</li>
 * </ul>
 *
 * Why Bulkhead outside Retry: a request keeps its single slot across all its attempts. Why the breaker inside
 * Retry: every attempt is judged by the breaker, and a refused call ("circuit open") is not retried.
 *
 * What counts as a failure for the breaker: timeouts and unavailable. Declines are normal business answers
 * (the bank is healthy and said no), so a wave of declined cards must not open the circuit.
 */
@Slf4j
public class ResilientAcquirerClient implements AcquirerClient {

	/** A snapshot for the status endpoint and the dashboard. */
	public record Health(String circuit, float failureRatePercent, int callsInWindow, long refusedByCircuit,
			int freeBulkheadSlots) {
	}

	private final AcquirerClient delegate;

	private final ResilienceProperties properties;

	private final Bulkhead bulkhead;

	private final CircuitBreaker breaker;

	private final Retry retry;

	private final TimeLimiter timeLimiter;

	// Virtual threads: the call blocks on network I/O, which is what they are for. The bulkhead (not the
	// thread count) is what bounds the load on the bank.
	private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

	public ResilientAcquirerClient(AcquirerClient delegate, ResilienceProperties p) {
		this.delegate = delegate;
		this.properties = p;
		this.timeLimiter = TimeLimiter.of("acquirer",
				TimeLimiterConfig.custom().timeoutDuration(p.timeout()).cancelRunningFuture(true).build());
		this.breaker = CircuitBreaker.of("acquirer",
				CircuitBreakerConfig.custom()
					.slidingWindowType(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED)
					.slidingWindowSize(p.windowSize())
					.minimumNumberOfCalls(p.minimumCalls())
					.failureRateThreshold(p.failureRatePercent())
					.waitDurationInOpenState(p.openFor())
					.permittedNumberOfCallsInHalfOpenState(p.halfOpenCalls())
					.recordException(ex -> ex instanceof AcquirerTimeoutException
							|| ex instanceof AcquirerUnavailableException)
					.build());
		this.retry = Retry.of("acquirer",
				RetryConfig.custom()
					.maxAttempts(p.retryAttempts())
					.waitDuration(p.retryWait())
					// The ONLY retried exception. Everything else, including timeouts, passes straight through.
					.retryExceptions(AcquirerUnavailableException.class)
					.build());
		this.bulkhead = Bulkhead.of("acquirer",
				BulkheadConfig.custom().maxConcurrentCalls(p.maxConcurrentCalls()).maxWaitDuration(Duration.ZERO).build());
	}

	@Override
	public AcquirerResult authorize(AuthorizationRequest request) {
		return protect(() -> delegate.authorize(request));
	}

	@Override
	public AcquirerResult capture(String reference, String acquirerRef, long amountPaise) {
		return protect(() -> delegate.capture(reference, acquirerRef, amountPaise));
	}

	@Override
	public AcquirerResult voidAuthorization(String reference, String acquirerRef) {
		return protect(() -> delegate.voidAuthorization(reference, acquirerRef));
	}

	@Override
	public AcquirerResult refund(String reference, String acquirerRef, long amountPaise) {
		return protect(() -> delegate.refund(reference, acquirerRef, amountPaise));
	}

	/** Asking what happened is read-only, so it is also protected, but the same rules apply. */
	@Override
	public Optional<AcquirerResult> status(String reference) {
		return protectOptional(() -> delegate.status(reference));
	}

	public Health health() {
		float rate = breaker.getMetrics().getFailureRate();
		return new Health(breaker.getState().name(), rate < 0 ? 0 : rate,
				breaker.getMetrics().getNumberOfBufferedCalls(), breaker.getMetrics().getNumberOfNotPermittedCalls(),
				bulkhead.getMetrics().getAvailableConcurrentCalls());
	}

	private AcquirerResult protect(Callable<AcquirerResult> call) {
		return run(call);
	}

	private Optional<AcquirerResult> protectOptional(Callable<Optional<AcquirerResult>> call) {
		return run(call);
	}

	private <T> T run(Callable<T> call) {
		Callable<T> timed = () -> TimeLimiter.decorateFutureSupplier(timeLimiter, () -> executor.submit(call)).call();
		Callable<T> guarded = Bulkhead.decorateCallable(bulkhead,
				Retry.decorateCallable(retry, CircuitBreaker.decorateCallable(breaker, timed)));
		try {
			return guarded.call();
		}
		catch (BulkheadFullException ex) {
			throw new AcquirerUnavailableException("Too many calls to the bank are already in progress");
		}
		catch (CallNotPermittedException ex) {
			throw new AcquirerUnavailableException("The bank circuit is open: not calling it for now");
		}
		catch (TimeoutException ex) {
			throw new AcquirerTimeoutException(
					"No answer from the bank within " + properties.timeout().toMillis() + " ms");
		}
		catch (ExecutionException ex) {
			throw unwrap(ex.getCause() == null ? ex : ex.getCause());
		}
		catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
			throw new AcquirerTimeoutException("Interrupted while waiting for the bank");
		}
		catch (Exception ex) {
			throw unwrap(ex);
		}
	}

	private static RuntimeException unwrap(Throwable ex) {
		if (ex instanceof RuntimeException runtime) {
			return runtime;
		}
		return new IllegalStateException(ex);
	}

}
