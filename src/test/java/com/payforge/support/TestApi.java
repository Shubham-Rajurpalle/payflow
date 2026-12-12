package com.payforge.support;

import java.io.UnsupportedEncodingException;
import java.util.Map;
import java.util.UUID;

import org.springframework.boot.test.context.TestComponent;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Small helper for integration tests: signs merchants up and makes JSON calls
 * through the real HTTP layer (filters, security, controllers), so tests read like
 * a client using the API.
 */
@TestComponent
public class TestApi {

	public static final String PASSWORD = "correct-horse-battery";

	private final MockMvcTester mvc;

	private final JsonMapper json;

	public TestApi(MockMvcTester mvc, JsonMapper json) {
		this.mvc = mvc;
		this.json = json;
	}

	/** A logged-in merchant, as a client would hold it. */
	public record Session(UUID merchantId, String email, String accessToken, String refreshToken) {

		public String bearer() {
			return "Bearer " + accessToken;
		}

	}

	/** Signs up a brand-new merchant with a random e-mail, so tests never share data. */
	public Session signup() {
		String email = "shop-" + UUID.randomUUID() + "@example.com";
		JsonNode tokens = body(post("/api/v1/auth/signup", null,
				Map.of("email", email, "password", PASSWORD, "businessName", "Test Shop")));
		String accessToken = tokens.get("accessToken").asString();
		JsonNode me = body(get("/api/v1/merchants/me", "Bearer " + accessToken));
		return new Session(UUID.fromString(me.get("id").asString()), email, accessToken,
				tokens.get("refreshToken").asString());
	}

	/** Creates an API key for the session's merchant and returns the JSON ({id, keyId, secret, ...}). */
	public JsonNode createApiKey(Session session, String name) {
		return body(post("/api/v1/api-keys", session.bearer(), Map.of("name", name)));
	}

	/** POST /payments with the given test card. Returns the raw result so tests can check the status code. */
	public MvcTestResult createPayment(Session session, String cardNumber, long amountPaise) {
		return post("/api/v1/payments", session.bearer(), paymentBody(cardNumber, amountPaise));
	}

	/** Creates a payment that must end AUTHORIZED and returns its id. */
	public UUID authorizedPayment(Session session, String cardNumber, long amountPaise) {
		JsonNode payment = body(createPayment(session, cardNumber, amountPaise));
		if (!"AUTHORIZED".equals(payment.get("status").asString())) {
			throw new IllegalStateException("Expected AUTHORIZED but got " + payment);
		}
		return UUID.fromString(payment.get("id").asString());
	}

	/** Creates a payment, captures it, and returns its id. */
	public UUID capturedPayment(Session session, String cardNumber, long amountPaise) {
		UUID id = authorizedPayment(session, cardNumber, amountPaise);
		post("/api/v1/payments/" + id + "/capture", session.bearer(), Map.of());
		return id;
	}

	/**
	 * Every call comes from a different pretend client IP. The login/signup limit is per IP, and
	 * hundreds of tests signing up from the one address MockMvc uses by default would trip it.
	 * Tests that need ONE address use {@link #postFromIp}.
	 */
	private static String randomIp() {
		var r = java.util.concurrent.ThreadLocalRandom.current();
		return "10." + r.nextInt(256) + "." + r.nextInt(256) + "." + (1 + r.nextInt(254));
	}

	public MvcTestResult postFromIp(String ip, String uri, String authorization, Object body) {
		var request = mvc.post().uri(uri).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body))
			.with(r -> {
				r.setRemoteAddr(ip);
				return r;
			});
		if (authorization != null) {
			request = request.header(HttpHeaders.AUTHORIZATION, authorization);
		}
		return request.exchange();
	}

	public MvcTestResult get(String uri, String authorization) {
		var request = mvc.get().uri(uri).with(r -> {
			r.setRemoteAddr(randomIp());
			return r;
		});
		if (authorization != null) {
			request = request.header(HttpHeaders.AUTHORIZATION, authorization);
		}
		return request.exchange();
	}

	/** POSTs to a payments path get a fresh Idempotency-Key automatically, like a careful client would. */
	public MvcTestResult post(String uri, String authorization, Object body) {
		String key = uri.startsWith("/api/v1/payments") ? UUID.randomUUID().toString() : null;
		return postWithKey(uri, authorization, body, key);
	}

	/** @param idempotencyKey null sends no Idempotency-Key header at all */
	public MvcTestResult postWithKey(String uri, String authorization, Object body, String idempotencyKey) {
		var request = mvc.post().uri(uri).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body))
			.with(r -> {
				r.setRemoteAddr(randomIp());
				return r;
			});
		if (authorization != null) {
			request = request.header(HttpHeaders.AUTHORIZATION, authorization);
		}
		if (idempotencyKey != null) {
			request = request.header("Idempotency-Key", idempotencyKey);
		}
		return request.exchange();
	}

	public static Map<String, Object> paymentBody(String cardNumber, long amountPaise) {
		return Map.of("amountPaise", amountPaise, "currency", "INR", "description", "Order #1001", "card",
				Map.of("number", cardNumber, "expMonth", 12, "expYear", 2035, "cvv", "123"));
	}

	public MvcTestResult delete(String uri, String authorization) {
		var request = mvc.delete().uri(uri).with(r -> {
			r.setRemoteAddr(randomIp());
			return r;
		});
		if (authorization != null) {
			request = request.header(HttpHeaders.AUTHORIZATION, authorization);
		}
		return request.exchange();
	}

	public JsonNode body(MvcTestResult result) {
		try {
			return json.readTree(result.getResponse().getContentAsString());
		}
		catch (UnsupportedEncodingException ex) {
			throw new IllegalStateException(ex);
		}
	}

}
