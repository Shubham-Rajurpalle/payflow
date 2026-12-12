package com.payforge.idempotency;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.regex.Pattern;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;

import com.payforge.common.error.IdempotencyConflictException;
import com.payforge.common.error.IdempotencyInProgressException;
import com.payforge.common.error.ValidationException;

import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Makes "send this request again" safe.
 *
 * Networks lose responses. A client that never got the answer to "charge ₹499" cannot
 * know whether the charge happened, so it sends the request again. Without protection
 * the customer is charged twice. With an Idempotency-Key header the client says "this
 * is request #X"; the server runs it once and answers every repeat with the stored result.
 *
 * <pre>
 * claim the key (INSERT ... ON CONFLICT DO NOTHING, committed)
 *   we created the row  -> run the action, store its response, return it
 *   row already existed -> same fingerprint + COMPLETED  -> replay the stored response
 *                          same fingerprint + PROCESSING -> 409 "in progress"
 *                          same fingerprint + FAILED     -> take it over and run again
 *                          different fingerprint         -> 422 "key reused"
 * </pre>
 *
 * This class has no @Transactional. The claim, the business action and the "store the
 * response" step are three separate transactions. That is deliberate, see IdempotencyStore.
 */
@Service
@Slf4j
public class IdempotencyService {

	// Printable, no spaces: the key ends up in logs and in a database index.
	private static final Pattern VALID_KEY = Pattern.compile("[A-Za-z0-9_.:\\-]{1,100}");

	private final IdempotencyStore store;

	private final IdempotencyProperties properties;

	private final IdempotentResourceResolver resolver;

	private final JsonMapper json;

	private final Clock clock;

	private final byte[] hashKey;

	IdempotencyService(IdempotencyStore store, IdempotencyProperties properties,
			IdempotentResourceResolver resolver, JsonMapper json, Clock clock) {
		this.store = store;
		this.properties = properties;
		this.resolver = resolver;
		this.json = json;
		this.clock = clock;
		this.hashKey = properties.hashSecret().getBytes(StandardCharsets.UTF_8);
	}

	/**
	 * @param key the Idempotency-Key header (null if it was missing)
	 * @param method HTTP method of the request
	 * @param path the request path, including ids
	 * @param requestBody the parsed body, or null
	 * @param action the real work; receives a context to bind the resource it touches
	 */
	public ResponseEntity<JsonNode> execute(UUID merchantId, String key, String method, String path,
			Object requestBody, Function<IdempotencyContext, Reply> action) {
		validate(key);
		String fingerprint = fingerprint(method, path, requestBody);

		// A short loop instead of recursion: the row can vanish between "insert refused" and
		// "read it" (the cleanup job), in which case we just try to claim again.
		for (int attempt = 0; attempt < 3; attempt++) {
			Instant now = clock.instant();
			Optional<UUID> claimed = store.claim(merchantId, key, fingerprint, now, now.plus(properties.ttl()));
			if (claimed.isPresent()) {
				return run(claimed.get(), action);
			}
			StoredKey existing = store.find(merchantId, key).orElse(null);
			if (existing == null) {
				continue;
			}
			if (existing.expiresAt().toInstant().isBefore(now)) {
				store.deleteIfExpired(existing.id(), now);
				continue;
			}
			// MessageDigest.isEqual-style constant-time compare is unnecessary here: the
			// fingerprint is an HMAC under a server secret, not something a caller can probe.
			if (!existing.requestHash().equals(fingerprint)) {
				throw new IdempotencyConflictException();
			}
			switch (existing.status()) {
				case StoredKey.COMPLETED -> {
					return replay(existing);
				}
				case StoredKey.FAILED -> {
					// The earlier attempt threw before finishing. Exactly one of the retrying
					// callers wins this UPDATE and runs again; the others see "in progress".
					if (store.reclaimFailed(existing.id(), now, now.plus(properties.ttl()))) {
						return run(existing.id(), action);
					}
					throw new IdempotencyInProgressException();
				}
				default -> throw new IdempotencyInProgressException();
			}
		}
		throw new IdempotencyInProgressException();
	}

	private ResponseEntity<JsonNode> run(UUID id, Function<IdempotencyContext, Reply> action) {
		Reply reply;
		try {
			reply = action.apply(resourceId -> store.bindResource(id, resourceId));
		}
		catch (RuntimeException ex) {
			// The action ended with an error answer (404, 409, 422...). Nothing is stored as
			// "the answer": those errors are not facts about the world, they depend on the
			// state at that moment. Marking FAILED lets the client retry with the same key.
			store.fail(id);
			throw ex;
		}
		// Outside the try on purpose: if storing the response fails, the action DID happen,
		// so the key must not be marked FAILED. It stays PROCESSING, and the recovery job
		// (recoverStuck) completes it from the payment's real state.
		String body = json.writeValueAsString(reply.body());
		store.complete(id, reply.status(), body, reply.location());
		return response(reply.status(), json.readTree(body), reply.location(), false);
	}

	private ResponseEntity<JsonNode> replay(StoredKey stored) {
		return response(stored.responseStatus(), json.readTree(stored.responseBody()), stored.responseLocation(),
				true);
	}

	private ResponseEntity<JsonNode> response(int status, JsonNode body, String location, boolean replayed) {
		ResponseEntity.BodyBuilder builder = ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON);
		if (location != null) {
			builder.header(HttpHeaders.LOCATION, location);
		}
		if (replayed) {
			// Lets a client (and our tests) tell "this ran now" from "this is the stored answer".
			builder.header("Idempotent-Replayed", "true");
		}
		return builder.body(body);
	}

	// ---------- recovery and cleanup (called by IdempotencyMaintenance) ----------

	/**
	 * Resolves keys whose request never finished (the process died, or storing the
	 * response failed). Looks at the real state of the resource instead of guessing.
	 *
	 * @return how many keys were resolved
	 */
	public int recoverStuck() {
		Instant cutoff = clock.instant().minus(properties.stuckAfter());
		int resolved = 0;
		for (StoredKey stuck : store.findStuck(cutoff)) {
			if (stuck.resourceId() == null) {
				// The request died before it did anything we can see. Releasing the key lets
				// the client try again; there is no half-done work to protect.
				store.delete(stuck.id());
			}
			else {
				resolver.currentState(stuck.merchantId(), stuck.resourceId()).ifPresentOrElse(
						reply -> store.complete(stuck.id(), reply.status(), json.writeValueAsString(reply.body()),
								reply.location()),
						() -> store.delete(stuck.id()));
			}
			log.warn("Resolved stuck idempotency key {} (resource {})", stuck.id(), stuck.resourceId());
			resolved++;
		}
		return resolved;
	}

	public int deleteExpired() {
		return store.deleteExpired(clock.instant());
	}

	// ---------- helpers ----------

	private static void validate(String key) {
		if (key == null || key.isBlank()) {
			throw new ValidationException("idempotency_key_required",
					"The Idempotency-Key header is required on this request. Send a unique value (a UUID) per operation.");
		}
		if (!VALID_KEY.matcher(key).matches()) {
			throw new ValidationException("idempotency_key_invalid",
					"Idempotency-Key must be 1 to 100 characters from A-Z a-z 0-9 _ . : -");
		}
	}

	/**
	 * A fingerprint of the request: HMAC-SHA256 over "METHOD path\n body-as-JSON".
	 *
	 * Two details matter:
	 * <ul>
	 * <li>The method and path are part of it, so reusing a key for "capture payment A"
	 * on "capture payment B" is caught (known issue 2).</li>
	 * <li>It is an HMAC with a server secret, not a plain SHA-256. The body of a create-payment
	 * request contains a card number; a plain hash of a 16-digit number can be reversed by
	 * trying all of them. Without the secret the stored fingerprint reveals nothing.</li>
	 * </ul>
	 * The body is serialised by the same Jackson mapper every time and records keep their
	 * field order, so the same request always gives the same text.
	 */
	String fingerprint(String method, String path, Object body) {
		try {
			Mac mac = Mac.getInstance("HmacSHA256");
			mac.init(new SecretKeySpec(hashKey, "HmacSHA256"));
			String canonical = method + " " + path + "\n" + (body == null ? "" : json.writeValueAsString(body));
			return HexFormat.of().formatHex(mac.doFinal(canonical.getBytes(StandardCharsets.UTF_8)));
		}
		catch (java.security.GeneralSecurityException ex) {
			throw new IllegalStateException(ex);
		}
	}

}
