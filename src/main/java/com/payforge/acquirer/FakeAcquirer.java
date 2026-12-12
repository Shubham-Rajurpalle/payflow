package com.payforge.acquirer;

import java.time.Clock;
import java.time.Duration;
import java.time.YearMonth;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import com.payforge.acquirer.AcquirerResult.Approved;
import com.payforge.acquirer.AcquirerResult.Declined;

import lombok.extern.slf4j.Slf4j;

/**
 * A pretend bank that lives inside the application. No real bank is ever called and
 * no real money exists anywhere in this project.
 *
 * It behaves like a real one in the ways that matter for the code around it:
 * <ul>
 * <li>it takes time ({@code latency});</li>
 * <li>it can be unreachable ({@code failureRate}) or lose its answer ({@code timeoutRate});</li>
 * <li>specific card numbers trigger specific outcomes (see {@link TestCard});</li>
 * <li>it is <b>idempotent per reference</b>: the same reference sent twice is processed
 * once and gets the same answer, and {@link #status} reports that answer.</li>
 * </ul>
 *
 * Its memory is a map in this JVM: it forgets everything on restart and is not shared
 * between instances. Fine for a fake; a real bank is the durable system of record.
 *
 * The profile list is an allow-list. "demo" is the public demo deployment, which has
 * no real bank either. Under plain "prod" this bean does not exist, so the
 * application refuses to start rather than quietly approve payments with fake money.
 */
@Component
@Profile({ "dev", "test", "demo" })
@Slf4j
public class FakeAcquirer implements AcquirerClient {

	/** What kind of timeout a call should simulate. */
	private enum Lost {

		/** Nothing is lost. */
		NOTHING,
		/** The request never arrives: the bank does nothing. */
		REQUEST,
		/** The bank does the work; its answer never arrives. */
		RESPONSE

	}

	private final Clock clock;

	// The bank's ledger: reference -> what the bank decided. ConcurrentHashMap because
	// many request threads use the same instance at once.
	private final Map<String, AcquirerResult> ledger = new ConcurrentHashMap<>();

	// How often each reference was sent. Tests use it to prove "not retried".
	private final Map<String, AtomicInteger> calls = new ConcurrentHashMap<>();

	/** A capture the bank really performed: the source of the settlement file. */
	public record Capture(String reference, String acquirerRef, long amountPaise, java.time.LocalDate capturedOn) {
	}

	private final java.util.concurrent.CopyOnWriteArrayList<Capture> captures = new java.util.concurrent.CopyOnWriteArrayList<>();

	// Which test card an authorization belongs to, so that capture and refund
	// (which do not carry the card number) can still follow the card's script.
	private final Map<String, TestCard> cardByAcquirerRef = new ConcurrentHashMap<>();

	// volatile: changed by one thread (a test, an admin) and read by request threads;
	// without it a reader may keep seeing a stale value.
	private volatile Duration latency;

	private volatile double failureRate;

	private volatile double timeoutRate;

	public FakeAcquirer(FakeAcquirerProperties properties, Clock clock) {
		this.clock = clock;
		this.latency = properties.latency();
		this.failureRate = properties.failureRate();
		this.timeoutRate = properties.timeoutRate();
	}

	@Override
	public AcquirerResult authorize(AuthorizationRequest request) {
		CardDetails card = request.card();
		TestCard script = TestCard.of(card.number());
		if (script == TestCard.BANK_UNAVAILABLE) {
			count(request.reference());
			throw new AcquirerUnavailableException("Simulated: connection refused");
		}
		Lost lost = switch (script) {
			case AUTHORIZE_TIMEOUT_APPROVED -> Lost.RESPONSE;
			case AUTHORIZE_TIMEOUT_LOST -> Lost.REQUEST;
			default -> Lost.NOTHING;
		};
		return call(request.reference(), lost, () -> {
			if (YearMonth.of(card.expYear(), card.expMonth()).isBefore(YearMonth.now(clock))) {
				return new Declined("expired_card", "The card has expired");
			}
			return switch (script) {
				case DECLINED -> new Declined("card_declined", "The card was declined");
				case INSUFFICIENT_FUNDS -> new Declined("insufficient_funds", "The card has insufficient funds");
				case EXPIRED -> new Declined("expired_card", "The card has expired");
				default -> {
					String acquirerRef = newRef("auth");
					cardByAcquirerRef.put(acquirerRef, script);
					yield new Approved(acquirerRef);
				}
			};
		});
	}

	@Override
	public AcquirerResult capture(String reference, String acquirerRef, long amountPaise) {
		TestCard script = scriptOf(acquirerRef);
		return call(reference, script == TestCard.CAPTURE_TIMEOUT ? Lost.RESPONSE : Lost.NOTHING,
				() -> {
					if (script == TestCard.CAPTURE_DECLINED) {
						return new Declined("capture_declined", "The authorization can no longer be captured");
					}
					// Runs once per reference (computeIfAbsent), so a capture is listed exactly once.
					String capRef = newRef("cap");
					captures.add(new Capture(reference, capRef, amountPaise,
							java.time.LocalDate.now(clock.withZone(java.time.ZoneOffset.UTC))));
					return new Approved(capRef);
				});
	}

	@Override
	public AcquirerResult voidAuthorization(String reference, String acquirerRef) {
		TestCard script = scriptOf(acquirerRef);
		return call(reference, script == TestCard.VOID_TIMEOUT ? Lost.RESPONSE : Lost.NOTHING,
				() -> new Approved(newRef("void")));
	}

	@Override
	public AcquirerResult refund(String reference, String acquirerRef, long amountPaise) {
		TestCard script = scriptOf(acquirerRef);
		return call(reference, script == TestCard.REFUND_TIMEOUT ? Lost.RESPONSE : Lost.NOTHING,
				() -> script == TestCard.REFUND_DECLINED
						? new Declined("refund_declined", "The bank refused the refund")
						: new Approved(newRef("ref")));
	}

	@Override
	public Optional<AcquirerResult> status(String reference) {
		return Optional.ofNullable(ledger.get(reference));
	}

	// ---- controls for tests and demos ----

	/** How many times an operation with this reference was sent to the bank. */
	public int callCount(String reference) {
		AtomicInteger count = calls.get(reference);
		return count == null ? 0 : count.get();
	}

	/** Every capture the bank performed, oldest first. */
	public java.util.List<Capture> captures() {
		return captures;
	}

	public void setLatency(Duration latency) {
		this.latency = latency;
	}

	public void setFailureRate(double failureRate) {
		this.failureRate = failureRate;
	}

	public void setTimeoutRate(double timeoutRate) {
		this.timeoutRate = timeoutRate;
	}

	// ---- the simulation itself ----

	private AcquirerResult call(String reference, Lost lost, Supplier<AcquirerResult> bankDecision) {
		count(reference);
		sleep(latency);
		if (chance(failureRate)) {
			throw new AcquirerUnavailableException("Simulated: connection refused");
		}
		if (lost == Lost.REQUEST) {
			throw new AcquirerTimeoutException("Simulated: no answer (the request was lost)");
		}
		// computeIfAbsent is atomic per key: even if the same reference arrives twice at
		// the same moment, the bank decides (and "moves money") exactly once.
		AcquirerResult result = ledger.computeIfAbsent(reference, key -> bankDecision.get());
		if (lost == Lost.RESPONSE || chance(timeoutRate)) {
			// The dangerous case: the bank did it, and we will never be told by this call.
			throw new AcquirerTimeoutException("Simulated: no answer (the response was lost)");
		}
		log.debug("Fake acquirer: {} -> {}", reference, result);
		return result;
	}

	private void count(String reference) {
		calls.computeIfAbsent(reference, key -> new AtomicInteger()).incrementAndGet();
	}

	// An authorization from before a restart is unknown here; treat it as a normal card
	// so that payments in a developer's database stay usable.
	private TestCard scriptOf(String acquirerRef) {
		return acquirerRef == null ? TestCard.APPROVED : cardByAcquirerRef.getOrDefault(acquirerRef, TestCard.APPROVED);
	}

	private static String newRef(String kind) {
		return "fake_" + kind + "_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
	}

	// ThreadLocalRandom: java.util.Random shared between threads makes them queue for it.
	// (Not SecureRandom: nothing here is a secret.)
	private static boolean chance(double probability) {
		return probability > 0 && ThreadLocalRandom.current().nextDouble() < probability;
	}

	private static void sleep(Duration duration) {
		if (duration.isZero() || duration.isNegative()) {
			return;
		}
		try {
			Thread.sleep(duration);
		}
		catch (InterruptedException ex) {
			// Restore the flag so whoever interrupted us (a shutdown) is not ignored.
			Thread.currentThread().interrupt();
			throw new AcquirerUnavailableException("Interrupted while waiting for the bank");
		}
	}

}
