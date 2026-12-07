package com.payforge.auth;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Optional;
import java.util.UUID;

import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.JwtIssuerValidator;
import org.springframework.security.oauth2.jwt.JwtTimestampValidator;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.stereotype.Service;

/**
 * Issues and checks access tokens.
 *
 * A JWT is three Base64 parts: header.payload.signature. The payload is readable by
 * anyone (it is encoded, NOT encrypted), so it carries only the merchant id and times.
 * The signature is an HMAC-SHA256 of the first two parts with a key only this server
 * knows: change one character of the payload and the signature no longer matches.
 * That is why we can trust the merchant id in it without a database lookup.
 */
@Service
public class JwtService {

	static final String ISSUER = "payforge";

	private static final int MIN_SECRET_BYTES = 32;

	private final JwtEncoder encoder;

	private final JwtDecoder decoder;

	private final Duration accessTokenTtl;

	private final Clock clock;

	public JwtService(SecurityProperties properties, Clock clock) {
		SecretKey key = new SecretKeySpec(decodeSecret(properties.jwt().secret()), "HmacSHA256");
		this.encoder = NimbusJwtEncoder.withSecretKey(key).algorithm(MacAlgorithm.HS256).build();

		// The decoder is pinned to HS256. It must never trust the "alg" field of the token
		// it is checking: classic attacks send alg=none, or a different algorithm, and hope
		// the server goes along with it.
		NimbusJwtDecoder nimbus = NimbusJwtDecoder.withSecretKey(key).macAlgorithm(MacAlgorithm.HS256).build();
		// A valid signature is not enough: the token must also be unexpired and issued by us.
		// Zero leeway, so "15 minutes" means exactly that.
		JwtTimestampValidator notExpired = new JwtTimestampValidator(Duration.ZERO);
		notExpired.setClock(clock);
		nimbus.setJwtValidator(new DelegatingOAuth2TokenValidator<>(notExpired, new JwtIssuerValidator(ISSUER)));
		this.decoder = nimbus;

		this.accessTokenTtl = properties.jwt().accessTokenTtl();
		this.clock = clock;
	}

	public String issue(UUID merchantId) {
		Instant now = clock.instant();
		JwtClaimsSet claims = JwtClaimsSet.builder()
			.issuer(ISSUER)
			.subject(merchantId.toString())
			.issuedAt(now)
			.expiresAt(now.plus(accessTokenTtl))
			// A unique id per token. Not used yet; it is what a deny-list would key on.
			.id(UUID.randomUUID().toString())
			.build();
		JwsHeader header = JwsHeader.with(MacAlgorithm.HS256).build();
		return encoder.encode(JwtEncoderParameters.from(header, claims)).getTokenValue();
	}

	/** The merchant id inside the token, or empty if the token is forged, expired or malformed. */
	public Optional<UUID> verify(String token) {
		try {
			Jwt jwt = decoder.decode(token);
			return Optional.of(UUID.fromString(jwt.getSubject()));
		}
		catch (JwtException | IllegalArgumentException | NullPointerException ex) {
			// No logging of the token or the reason at a level that is on in production:
			// failed tokens are attacker-controlled input.
			return Optional.empty();
		}
	}

	public Duration accessTokenTtl() {
		return accessTokenTtl;
	}

	private static byte[] decodeSecret(String base64) {
		byte[] secret;
		try {
			secret = Base64.getDecoder().decode(base64.trim());
		}
		catch (IllegalArgumentException ex) {
			throw new IllegalStateException("payforge.security.jwt.secret must be Base64 (openssl rand -base64 32)");
		}
		// HS256 is only as strong as its key. RFC 7518 requires at least 256 bits; a short
		// key can be brute-forced offline from any single token.
		if (secret.length < MIN_SECRET_BYTES) {
			throw new IllegalStateException(
					"payforge.security.jwt.secret must decode to at least %d bytes".formatted(MIN_SECRET_BYTES));
		}
		return secret;
	}

}
