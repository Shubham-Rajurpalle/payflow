package com.payforge.webhook;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadLocalRandom;

import org.springframework.stereotype.Component;

import com.payforge.common.error.ValidationException;
import com.payforge.webhook.WebhookStore.Due;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;

/**
 * Sends due deliveries. Nothing here runs inside a database transaction: the store leases rows in
 * one short transaction, the HTTP call happens with none open, and the result is written in another.
 *
 * Retry schedule (default): 1 min, 5 min, 30 min, 2 h, 6 h, each with up to +-10 % random jitter so a
 * thousand deliveries that failed together do not all retry in the same second. After the last wait
 * the delivery is FAILED; the merchant can replay it by hand.
 *
 * Only 2xx counts as success. Redirects are NOT followed (a Location header is a way around the SSRF guard),
 * so a 301/302 is a failure.
 */
@Component
@Slf4j
public class WebhookDispatcher {

	/** At most this many requests at once, whatever the batch size: bounded, not one thread per delivery. */
	private static final int MAX_PARALLEL = 10;

	private final WebhookStore store;

	private final SecretCipher cipher;

	private final UrlGuard urlGuard;

	private final WebhookProperties properties;

	private final Clock clock;

	private final MeterRegistry meters;

	private final HttpClient http;

	private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

	private final Semaphore parallel = new Semaphore(MAX_PARALLEL);

	WebhookDispatcher(WebhookStore store, SecretCipher cipher, UrlGuard urlGuard, WebhookProperties properties,
			Clock clock, MeterRegistry meters) {
		this.meters = meters;
		this.store = store;
		this.cipher = cipher;
		this.urlGuard = urlGuard;
		this.properties = properties;
		this.clock = clock;
		this.http = HttpClient.newBuilder()
			.followRedirects(HttpClient.Redirect.NEVER)
			.connectTimeout(Duration.ofSeconds(3))
			.build();
	}

	@PreDestroy
	void close() {
		executor.shutdownNow();
	}

	private record Outcome(boolean ok, Integer statusCode, String error) {
	}

	/** Sends everything that is due now. Returns how many deliveries were attempted. */
	public int dispatchDue() {
		Instant now = clock.instant();
		List<Due> due = store.lease(now, now.plus(properties.lease()), properties.batchSize());
		List<Future<?>> running = new ArrayList<>();
		for (Due delivery : due) {
			running.add(executor.submit(() -> {
				parallel.acquireUninterruptibly();
				try {
					attempt(delivery);
				}
				finally {
					parallel.release();
				}
			}));
		}
		for (Future<?> future : running) {
			try {
				future.get();
			}
			catch (Exception ex) {
				log.error("Webhook dispatch task failed", ex);
			}
		}
		return due.size();
	}

	private void attempt(Due delivery) {
		Outcome outcome = send(delivery);
		Instant now = clock.instant();
		if (outcome.ok()) {
			store.markDelivered(delivery.id(), outcome.statusCode(), now);
			count("delivered");
			return;
		}
		int attemptNumber = delivery.attempts() + 1;
		List<Duration> delays = properties.retryDelays();
		if (attemptNumber > delays.size()) {
			store.markFailed(delivery.id(), outcome.statusCode(), outcome.error());
			count("failed");
			// The endpoint id, never the URL or body: URLs can carry tokens, bodies carry payment data.
			log.warn("Webhook delivery {} to endpoint {} given up after {} attempts: {}", delivery.id(),
					delivery.endpointId(), attemptNumber, outcome.error());
			return;
		}
		Duration delay = withJitter(delays.get(attemptNumber - 1));
		store.markRetry(delivery.id(), outcome.statusCode(), outcome.error(), now.plus(delay));
		count("retry");
	}

	/** result: delivered, retry (will be tried again) or failed (given up; the merchant can replay it). */
	private void count(String result) {
		Counter.builder("webhook.deliveries").description("Webhook delivery attempts, by result").tag("result", result)
			.register(meters).increment();
	}

	/** Registered at start-up so the series exist (at 0) before the first delivery: a graph needs a line to draw. */
	@PostConstruct
	void registerMeters() {
		List.of("delivered", "retry", "failed").forEach(r -> Counter.builder("webhook.deliveries").tag("result", r)
			.description("Webhook delivery attempts, by result").register(meters));
	}

	private Outcome send(Due delivery) {
		try {
			URI uri = urlGuard.recheck(delivery.url());
			String secret = cipher.decrypt(delivery.secretCiphertext());
			long timestamp = clock.instant().getEpochSecond();
			HttpRequest request = HttpRequest.newBuilder(uri)
				.timeout(properties.timeout())
				.header("Content-Type", "application/json")
				.header("User-Agent", "PayForge-Webhooks/1.0")
				.header("PayForge-Event-Id", delivery.eventId().toString())
				.header("PayForge-Event-Type", delivery.eventType())
				// A new timestamp (and so a new signature) on every attempt; the body is byte-for-byte the same.
				.header("PayForge-Signature", WebhookSignature.header(secret, timestamp, delivery.body()))
				.POST(HttpRequest.BodyPublishers.ofString(delivery.body()))
				.build();
			HttpResponse<Void> response = http.send(request, HttpResponse.BodyHandlers.discarding());
			int code = response.statusCode();
			if (code >= 200 && code < 300) {
				return new Outcome(true, code, null);
			}
			return new Outcome(false, code, "The endpoint answered HTTP " + code);
		}
		catch (ValidationException ex) {
			return new Outcome(false, null, "Blocked: " + ex.getMessage());
		}
		catch (java.net.http.HttpTimeoutException ex) {
			return new Outcome(false, null, "Timed out after " + properties.timeout().toSeconds() + " s");
		}
		catch (IOException ex) {
			return new Outcome(false, null, "Connection failed: " + ex.getClass().getSimpleName());
		}
		catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
			return new Outcome(false, null, "Interrupted");
		}
		catch (RuntimeException ex) {
			return new Outcome(false, null, "Could not send: " + ex.getClass().getSimpleName());
		}
	}

	private static Duration withJitter(Duration base) {
		double factor = 0.9 + ThreadLocalRandom.current().nextDouble() * 0.2;
		return Duration.ofMillis((long) (base.toMillis() * factor));
	}

}
