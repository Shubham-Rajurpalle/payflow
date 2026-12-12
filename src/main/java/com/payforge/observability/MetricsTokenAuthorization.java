package com.payforge.observability;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.function.Supplier;

import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.authorization.AuthorizationManager;
import org.springframework.security.authorization.AuthorizationResult;
import org.springframework.security.core.Authentication;
import org.springframework.security.web.access.intercept.RequestAuthorizationContext;
import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;

/**
 * Lets /actuator/prometheus through only when the request carries the configured token. A custom header, not
 * "Authorization": that header is the merchants' (JWT or API key) and the authentication filter would try to
 * interpret it.
 */
@Component
@RequiredArgsConstructor
public class MetricsTokenAuthorization implements AuthorizationManager<RequestAuthorizationContext> {

	static final String HEADER = "X-Metrics-Token";

	private final MetricsProperties properties;

	@Override
	public AuthorizationResult authorize(Supplier<? extends Authentication> authentication,
			RequestAuthorizationContext context) {
		String expected = properties.token();
		String sent = context.getRequest().getHeader(HEADER);
		// No token configured: deny everyone (an unset secret must never mean "open").
		if (expected == null || expected.isBlank() || sent == null) {
			return new AuthorizationDecision(false);
		}
		// Hash both first so the comparison takes the same time whatever the lengths, and compare in constant time.
		return new AuthorizationDecision(MessageDigest.isEqual(sha256(expected), sha256(sent)));
	}

	private static byte[] sha256(String text) {
		try {
			return MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
		}
		catch (NoSuchAlgorithmException ex) {
			throw new IllegalStateException(ex);
		}
	}

}
