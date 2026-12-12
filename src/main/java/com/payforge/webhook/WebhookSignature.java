package com.payforge.webhook;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * The signature that proves a webhook came from PayForge and was not changed or replayed.
 *
 * <pre>
 * PayForge-Signature: t=1700000000,v1=5257a869e7ecebeda32affa62cdca3fa51cad7e77a0e56ff536d0ce8e108d8bd
 *                     v1 = hex( HMAC-SHA256( secret, t + "." + rawBody ) )
 * </pre>
 *
 * Known issue 7: the timestamp is INSIDE the signed text. A signature over the body alone could
 * be captured and replayed forever; with the timestamp, a receiver rejects anything older than
 * a few minutes. The comparison is constant-time so an attacker cannot learn the signature
 * byte by byte from how fast the check fails.
 */
public final class WebhookSignature {

	private WebhookSignature() {
	}

	public static String header(String secret, long timestampSeconds, String body) {
		return "t=" + timestampSeconds + ",v1=" + hmacHex(secret, timestampSeconds + "." + body);
	}

	/**
	 * What a receiver does. Several v1= parts are allowed (used while a secret is being rotated).
	 *
	 * @return true only if the timestamp is within tolerance (past or future) AND some v1 matches
	 */
	public static boolean verify(String secret, String headerValue, String body, Duration tolerance, Instant now) {
		if (headerValue == null) {
			return false;
		}
		Long timestamp = null;
		java.util.List<String> signatures = new java.util.ArrayList<>();
		for (String part : headerValue.split(",")) {
			String[] kv = part.trim().split("=", 2);
			if (kv.length != 2) {
				continue;
			}
			if (kv[0].equals("t")) {
				try {
					timestamp = Long.parseLong(kv[1]);
				}
				catch (NumberFormatException ex) {
					return false;
				}
			}
			else if (kv[0].equals("v1")) {
				signatures.add(kv[1]);
			}
		}
		if (timestamp == null || signatures.isEmpty()) {
			return false;
		}
		long age = Math.abs(now.getEpochSecond() - timestamp);
		if (age > tolerance.toSeconds()) {
			return false;
		}
		byte[] expected = hmacHex(secret, timestamp + "." + body).getBytes(StandardCharsets.UTF_8);
		boolean match = false;
		for (String candidate : signatures) {
			// Constant time. Do not stop at the first match, so the time does not depend on which one matched.
			match |= MessageDigest.isEqual(expected, candidate.getBytes(StandardCharsets.UTF_8));
		}
		return match;
	}

	private static String hmacHex(String secret, String text) {
		try {
			Mac mac = Mac.getInstance("HmacSHA256");
			mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
			return HexFormat.of().formatHex(mac.doFinal(text.getBytes(StandardCharsets.UTF_8)));
		}
		catch (GeneralSecurityException ex) {
			throw new IllegalStateException(ex);
		}
	}

}
