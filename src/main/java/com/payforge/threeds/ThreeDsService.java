package com.payforge.threeds;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.payforge.acquirer.CardDetails;
import com.payforge.common.crypto.AesGcm;
import com.payforge.common.error.ConflictException;
import com.payforge.common.error.NotFoundException;

import lombok.extern.slf4j.Slf4j;

/**
 * The challenge sessions: open one, let the customer try codes, expire the ones nobody finished.
 *
 * This class knows nothing about payments (it has no dependency on the payment module): it stores a payment id
 * and says how the challenge ended. {@link ChallengeCoordinator} turns those endings into payment changes.
 *
 * The card is held ENCRYPTED in the session row only while the challenge is open, because the payment cannot go
 * to the bank until the cardholder has proved who they are, and that happens in a later request. It is set to
 * NULL the moment the challenge ends in any way (ADR 008).
 */
@Service
@Slf4j
public class ThreeDsService {

	/** What the payment module puts in the API response so the merchant can send the customer to the challenge. */
	public record Opened(String token, Instant expiresAt) {
	}

	/** How one attempt at the code ended. */
	public sealed interface Attempt {

		/** Correct code. The card is handed over so the payment can now go to the bank. */
		record Verified(UUID sessionId, UUID paymentId, CardDetails card) implements Attempt {
		}

		/** Wrong code; the customer may try again. */
		record Wrong(int attemptsLeft) implements Attempt {
		}

		/** Wrong code and no attempts left: the challenge failed. */
		record TooManyAttempts(UUID sessionId, UUID paymentId) implements Attempt {
		}

		/** The time ran out before this attempt. */
		record Expired(UUID sessionId, UUID paymentId) implements Attempt {
		}

	}

	/** What the challenge page shows. */
	public record Info(String status, long amountPaise, String currency, String cardLast4, Instant expiresAt,
			int attemptsLeft) {
	}

	/** A session whose ending has not yet been applied to its payment. */
	public record Unsettled(UUID sessionId, UUID paymentId, String status, CardDetails card) {
	}

	private final JdbcTemplate jdbc;

	private final ThreeDsProperties properties;

	private final Clock clock;

	private final AesGcm cipher;

	private final SecureRandom random = new SecureRandom();

	ThreeDsService(JdbcTemplate jdbc, ThreeDsProperties properties, Clock clock) {
		this.jdbc = jdbc;
		this.properties = properties;
		this.clock = clock;
		this.cipher = new AesGcm(properties.cardKey(), "payforge.threeds.card-key");
	}

	/**
	 * Called inside the transaction that creates the payment: the session and the payment appear together.
	 */
	@Transactional(propagation = Propagation.MANDATORY)
	public Opened open(UUID paymentId, long amountPaise, String currency, CardDetails card) {
		byte[] bytes = new byte[16];
		random.nextBytes(bytes); // 128 random bits: the link is the only credential the customer has
		String token = HexFormat.of().formatHex(bytes);
		Instant expiresAt = clock.instant().plus(properties.ttl());
		jdbc.update("""
				INSERT INTO three_ds_sessions
				  (token, payment_id, amount_paise, currency, card_last4, status, card_cipher, expires_at)
				VALUES (?, ?, ?, ?, ?, 'PENDING', ?, ?)
				""", token, paymentId, amountPaise, currency, card.last4(), cipher.encrypt(pack(card)),
				java.sql.Timestamp.from(expiresAt));
		return new Opened(token, expiresAt);
	}

	/** For GET /payments/{id} while the payment is waiting: the link is still valid. */
	@Transactional(readOnly = true)
	public Optional<Opened> openFor(UUID paymentId) {
		return jdbc.query("SELECT token, expires_at FROM three_ds_sessions WHERE payment_id = ? AND status = 'PENDING'",
				(rs, n) -> new Opened(rs.getString("token"), rs.getTimestamp("expires_at").toInstant()), paymentId)
			.stream()
			.findFirst();
	}

	@Transactional(readOnly = true)
	public Info info(String token) {
		return jdbc.query("""
				SELECT status, amount_paise, currency, card_last4, expires_at, attempts
				FROM three_ds_sessions WHERE token = ?
				""", (rs, n) -> new Info(rs.getString("status"), rs.getLong("amount_paise"), rs.getString("currency"),
				rs.getString("card_last4"), rs.getTimestamp("expires_at").toInstant(),
				Math.max(0, properties.maxAttempts() - rs.getInt("attempts"))), token)
			.stream()
			.findFirst()
			.orElseThrow(() -> new NotFoundException("Challenge"));
	}

	/**
	 * One try at the code. The row is locked for the duration, so two requests for the same challenge (a double
	 * click, or an attacker racing the customer) are handled one after the other: exactly one can succeed and the
	 * attempt counter cannot be bypassed by sending the guesses in parallel.
	 */
	@Transactional
	public Attempt attempt(String token, String code) {
		Row row = jdbc.query("""
				SELECT id, payment_id, status, attempts, card_cipher, expires_at
				FROM three_ds_sessions WHERE token = ? FOR UPDATE
				""", (rs, n) -> new Row(rs.getObject("id", UUID.class), rs.getObject("payment_id", UUID.class),
				rs.getString("status"), rs.getInt("attempts"), rs.getString("card_cipher"),
				rs.getTimestamp("expires_at").toInstant()), token).stream().findFirst()
			.orElseThrow(() -> new NotFoundException("Challenge"));
		if (!"PENDING".equals(row.status())) {
			throw new ConflictException("three_ds_not_pending", "This challenge has already ended");
		}
		if (!row.expiresAt().isAfter(clock.instant())) {
			finish(row.id(), "EXPIRED");
			return new Attempt.Expired(row.id(), row.paymentId());
		}
		if (FakeIssuer.accepts(code)) {
			// Keep the card until the payment has actually been resumed (markSettled), in case we crash in between.
			jdbc.update("UPDATE three_ds_sessions SET status = 'VERIFIED', updated_at = now() WHERE id = ?", row.id());
			return new Attempt.Verified(row.id(), row.paymentId(), unpack(cipher.decrypt(row.cardCipher())));
		}
		int attempts = row.attempts() + 1;
		if (attempts >= properties.maxAttempts()) {
			jdbc.update("UPDATE three_ds_sessions SET attempts = ? WHERE id = ?", attempts, row.id());
			finish(row.id(), "FAILED");
			return new Attempt.TooManyAttempts(row.id(), row.paymentId());
		}
		jdbc.update("UPDATE three_ds_sessions SET attempts = ?, updated_at = now() WHERE id = ?", attempts, row.id());
		return new Attempt.Wrong(properties.maxAttempts() - attempts);
	}

	/**
	 * Closes every challenge whose time has run out. The UPDATE re-checks the status after waiting for any row lock,
	 * so a challenge that is being verified at this very moment is not expired under it.
	 */
	@Transactional
	public List<Unsettled> expireDue() {
		return jdbc.query("""
				UPDATE three_ds_sessions SET status = 'EXPIRED', card_cipher = NULL, updated_at = now()
				WHERE status = 'PENDING' AND expires_at <= ?
				RETURNING id, payment_id
				""", (rs, n) -> new Unsettled(rs.getObject("id", UUID.class), rs.getObject("payment_id", UUID.class),
				"EXPIRED", null), java.sql.Timestamp.from(clock.instant()));
	}

	/** Challenges that ended but whose payment has not been told yet (a crash between the two steps). */
	@Transactional(readOnly = true)
	public List<Unsettled> unsettled() {
		// updated_at is written by the DATABASE clock (now()), so it is compared with the database clock too. Mixing it
		// with this application's clock made the test flaky: a database container whose clock runs a few ms ahead of the
		// host made a just-finished session look "from the future" and the safety net skipped it.
		return jdbc.query("""
				SELECT id, payment_id, status, card_cipher FROM three_ds_sessions
				WHERE NOT settled AND status <> 'PENDING' AND updated_at <= now() - ? * interval '1 millisecond'
				""", (rs, n) -> {
			String stored = rs.getString("card_cipher");
			return new Unsettled(rs.getObject("id", UUID.class), rs.getObject("payment_id", UUID.class),
					rs.getString("status"), stored == null ? null : unpack(cipher.decrypt(stored)));
		}, properties.recoveryGrace().toMillis());
	}

	/** The payment now reflects the ending: forget the card for good. */
	@Transactional
	public void markSettled(UUID sessionId) {
		jdbc.update("UPDATE three_ds_sessions SET settled = TRUE, card_cipher = NULL, updated_at = now() WHERE id = ?",
				sessionId);
	}

	private void finish(UUID sessionId, String status) {
		jdbc.update("UPDATE three_ds_sessions SET status = ?, card_cipher = NULL, updated_at = now() WHERE id = ?", status,
				sessionId);
	}

	private record Row(UUID id, UUID paymentId, String status, int attempts, String cardCipher, Instant expiresAt) {
	}

	private static String pack(CardDetails card) {
		return card.number() + ":" + card.expMonth() + ":" + card.expYear() + ":" + card.cvv();
	}

	private static CardDetails unpack(String packed) {
		String[] p = packed.split(":");
		return new CardDetails(p[0], Integer.parseInt(p[1]), Integer.parseInt(p[2]), p[3]);
	}

}
