package com.payforge.auth;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.payforge.audit.Auditable;
import com.payforge.common.error.InvalidCredentialsException;
import com.payforge.common.error.ValidationException;
import com.payforge.merchant.MerchantCredentials;
import com.payforge.merchant.MerchantResponse;
import com.payforge.merchant.MerchantService;

/** Signup, login, token refresh and logout for dashboard users. */
@Service
public class AuthService {

	private static final String REFRESH_PREFIX = "rt_";

	// BCrypt reads only the first 72 bytes of its input. Rather than silently ignore the
	// rest of a longer password, we refuse it.
	private static final int BCRYPT_MAX_BYTES = 72;

	private final MerchantService merchants;

	private final RefreshTokenRepository refreshTokens;

	private final PasswordEncoder passwordEncoder;

	private final JwtService jwt;

	private final SecurityProperties properties;

	private final Clock clock;

	// The hash of a password nobody has. See login() for why it exists.
	private final String dummyHash;

	public AuthService(MerchantService merchants, RefreshTokenRepository refreshTokens,
			PasswordEncoder passwordEncoder, JwtService jwt, SecurityProperties properties, Clock clock) {
		this.merchants = merchants;
		this.refreshTokens = refreshTokens;
		this.passwordEncoder = passwordEncoder;
		this.jwt = jwt;
		this.properties = properties;
		this.clock = clock;
		this.dummyHash = passwordEncoder.encode(SecretTokens.random("", 16));
	}

	/**
	 * Not @Transactional on purpose. Hashing the password takes about 100 ms of CPU by
	 * design; doing that inside a transaction would hold a database connection idle for
	 * the whole time. So: hash first, then two short transactions (create the merchant,
	 * store the refresh token). If the second one fails the account still exists and the
	 * user simply logs in.
	 */
	@Auditable("SIGNUP")
	public TokenPair signup(String email, String password, String businessName) {
		if (password.getBytes(StandardCharsets.UTF_8).length > BCRYPT_MAX_BYTES) {
			throw new ValidationException("password must be at most 72 bytes");
		}
		String passwordHash = passwordEncoder.encode(password);
		MerchantResponse merchant = merchants.register(email, passwordHash, businessName);
		return issueTokens(merchant.id(), UUID.randomUUID());
	}

	// No details on purpose: people sometimes type their password into the e-mail box.
	@Auditable("LOGIN")
	public TokenPair login(String email, String password) {
		Optional<MerchantCredentials> found = merchants.findCredentialsByEmail(email);
		// When the e-mail is unknown we still run BCrypt, against a dummy hash. Otherwise
		// "unknown e-mail" would answer in 1 ms and "wrong password" in 100 ms, and an
		// attacker could tell which e-mails have an account just by timing the reply.
		String hash = found.map(MerchantCredentials::passwordHash).orElse(dummyHash);
		boolean passwordMatches = password.getBytes(StandardCharsets.UTF_8).length <= BCRYPT_MAX_BYTES
				&& passwordEncoder.matches(password, hash);
		if (found.isEmpty() || !passwordMatches || !found.get().active()) {
			// One message for every reason, for the same "do not reveal which" reason.
			throw new InvalidCredentialsException("Email or password is incorrect");
		}
		return issueTokens(found.get().merchantId(), UUID.randomUUID());
	}

	/**
	 * Swaps a refresh token for a new access token AND a new refresh token ("rotation").
	 * The old refresh token stops working the moment it is used.
	 *
	 * Why rotate? A refresh token lives for days. If one is stolen and both the thief and
	 * the real user try to use it, the second attempt arrives with a token that is already
	 * revoked. That can only mean two parties hold the same token, so we end the whole
	 * session (the "family") and force a fresh login. Without rotation the theft would go
	 * unnoticed for the token's full lifetime.
	 *
	 * noRollbackFor: the family revocation below happens right before we throw. A normal
	 * exception would roll the transaction back and undo it.
	 */
	@Transactional(noRollbackFor = InvalidCredentialsException.class)
	public TokenPair refresh(String rawRefreshToken) {
		String tokenHash = SecretTokens.sha256Hex(rawRefreshToken);
		Instant now = clock.instant();

		// Atomic "check and use up" (see the repository). Exactly one concurrent caller gets 1.
		if (refreshTokens.revokeIfUsable(tokenHash, now) == 1) {
			RefreshToken used = refreshTokens.findByTokenHash(tokenHash).orElseThrow();
			if (!merchants.isActive(used.getMerchantId())) {
				// A suspended merchant keeps at most the 15 minutes left on the access token.
				throw new InvalidCredentialsException("Refresh token is invalid or expired");
			}
			return issueTokens(used.getMerchantId(), used.getFamilyId());
		}

		// Not usable: unknown, expired, or already used. Already used = reuse = possible theft.
		refreshTokens.findByTokenHash(tokenHash)
			.filter(RefreshToken::isRevoked)
			.ifPresent(reused -> refreshTokens.revokeFamily(reused.getFamilyId(), now));
		throw new InvalidCredentialsException("Refresh token is invalid or expired");
	}

	/** Ends the session the token belongs to. Unknown or already-revoked tokens are ignored: logout is idempotent. */
	@Transactional
	public void logout(String rawRefreshToken) {
		refreshTokens.findByTokenHash(SecretTokens.sha256Hex(rawRefreshToken))
			.ifPresent(token -> refreshTokens.revokeFamily(token.getFamilyId(), clock.instant()));
	}

	private TokenPair issueTokens(UUID merchantId, UUID familyId) {
		String rawRefreshToken = SecretTokens.random(REFRESH_PREFIX, 32);
		Instant expiresAt = clock.instant().plus(properties.refreshTokenTtl());
		// Only the hash is stored. The raw token exists in this method and in the response, nowhere else.
		refreshTokens.save(new RefreshToken(merchantId, familyId, SecretTokens.sha256Hex(rawRefreshToken), expiresAt));
		return new TokenPair(jwt.issue(merchantId), jwt.accessTokenTtl().toSeconds(), rawRefreshToken);
	}

}
