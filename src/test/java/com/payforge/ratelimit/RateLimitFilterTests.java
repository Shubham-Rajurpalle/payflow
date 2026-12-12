package com.payforge.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.assertj.MvcTestResult;

import com.payforge.support.IntegrationTest;
import com.payforge.support.TestApi;
import com.payforge.support.TestApi.Session;

import tools.jackson.databind.JsonNode;

/** The limits as a client sees them: status codes and headers. In the test profile PRO is 5 burst + 2 per second. */
@IntegrationTest
class RateLimitFilterTests {

	@Autowired
	TestApi api;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	PlanLookup plans;

	private Session proMerchant() {
		Session s = api.signup();
		jdbc.update("UPDATE merchants SET plan = 'PRO' WHERE id = ?", s.merchantId());
		plans.forget(s.merchantId());
		return s;
	}

	private String newKey(Session s) {
		return api.createApiKey(s, "k-" + UUID.randomUUID()).get("secret").asString();
	}

	private MvcTestResult me(String secret) {
		return api.get("/api/v1/merchants/me", "Bearer " + secret);
	}

	@Test
	void anApiKeyGetsItsBurstThenA429WithRetryAfter() {
		Session s = proMerchant();
		String key = newKey(s);

		long started = System.nanoTime();
		int allowed = 0;
		MvcTestResult firstRefused = null;
		for (int i = 0; i < 14; i++) {
			MvcTestResult result = me(key);
			if (i == 0) {
				assertThat(result.getResponse().getHeader("RateLimit-Limit")).isEqualTo("5");
				assertThat(result.getResponse().getHeader("RateLimit-Remaining")).isEqualTo("4");
				assertThat(Integer.parseInt(result.getResponse().getHeader("RateLimit-Reset"))).isPositive();
			}
			if (result.getResponse().getStatus() == 200) {
				allowed++;
			}
			else if (firstRefused == null) {
				firstRefused = result;
			}
		}
		double elapsedSeconds = (System.nanoTime() - started) / 1e9;

		assertThat(firstRefused).isNotNull();
		assertThat(firstRefused).hasStatus(429);
		assertThat(Integer.parseInt(firstRefused.getResponse().getHeader(HttpHeaders.RETRY_AFTER))).isBetween(1, 2);
		assertThat(firstRefused.getResponse().getHeader("RateLimit-Remaining")).isEqualTo("0");
		JsonNode body = api.body(firstRefused);
		assertThat(body.get("code").asString()).isEqualTo("rate_limited");
		assertThat(body.get("status").asInt()).isEqualTo(429);
		// The first 5 are the burst; after that only the refill (2 per second) can add more.
		assertThat(allowed).isBetween(5, 5 + (int) Math.ceil(2 * elapsedSeconds) + 1);
	}

	@Test
	void afterWaitingTheRetryAfterTimeTheKeyWorksAgain() {
		Session s = proMerchant();
		String key = newKey(s);
		for (int i = 0; i < 8; i++) {
			me(key);
		}
		assertThat(me(key)).hasStatus(429);

		await().atMost(Duration.ofSeconds(4)).pollInterval(Duration.ofMillis(150))
			.until(() -> me(key).getResponse().getStatus() == 200);
	}

	@Test
	void everyKeyHasItsOwnBucketAndSoDoesEveryMerchant() {
		Session s = proMerchant();
		String keyA = newKey(s);
		String keyB = newKey(s);
		for (int i = 0; i < 10; i++) {
			me(keyA);
		}
		assertThat(me(keyA)).hasStatus(429);
		assertThat(me(keyB)).hasStatus(200);

		Session other = proMerchant();
		assertThat(me(newKey(other))).hasStatus(200);
	}

	@Test
	void theLimitFollowsThePlan() {
		Session starter = api.signup(); // STARTER is huge in tests
		String key = newKey(starter);
		assertThat(me(key).getResponse().getHeader("RateLimit-Limit")).isEqualTo("100000");

		Session pro = proMerchant();
		assertThat(me(newKey(pro)).getResponse().getHeader("RateLimit-Limit")).isEqualTo("5");
	}

	@Test
	void aDashboardSessionIsLimitedPerMerchant() {
		Session s = proMerchant();
		int refused = 0;
		for (int i = 0; i < 15; i++) {
			if (api.get("/api/v1/merchants/me", s.bearer()).getResponse().getStatus() == 429) {
				refused++;
			}
		}
		assertThat(refused).isPositive();
	}

	@Test
	void publicEndpointsAndHealthAreNotLimited() {
		for (int i = 0; i < 12; i++) {
			MvcTestResult states = api.get("/api/v1/payment-states", null);
			assertThat(states).hasStatus(200);
			assertThat(states.getResponse().getHeader("RateLimit-Limit")).isNull();
		}
		assertThat(api.get("/actuator/health", null).getResponse().getHeader("RateLimit-Limit")).isNull();
	}

	@Test
	void anUnauthenticatedCallToAPrivateEndpointIsStill401NotLimited() {
		assertThat(api.get("/api/v1/payments", null)).hasStatus(401);
	}

	// ---------- credential endpoints: per IP ----------

	private MvcTestResult badLogin(String ip) {
		return api.postFromIp(ip, "/api/v1/auth/login", null,
				Map.of("email", "nobody-" + UUID.randomUUID() + "@example.com", "password", "wrong-password-123"));
	}

	@Test
	void loginAttemptsAreLimitedPerIpAddress() {
		String attacker = "203.0.113." + (1 + (int) (Math.random() * 250));
		for (int i = 0; i < 5; i++) {
			assertThat(badLogin(attacker)).as("attempt %d", i + 1).hasStatus(401);
		}
		MvcTestResult blocked = badLogin(attacker);
		assertThat(blocked).hasStatus(429);
		assertThat(blocked.getResponse().getHeader(HttpHeaders.RETRY_AFTER)).isNotNull();

		// The same bucket covers signup and refresh from that address...
		Map<String, Object> signup = new HashMap<>(Map.of("email", "x-" + UUID.randomUUID() + "@example.com", "password",
				TestApi.PASSWORD, "businessName", "Shop"));
		assertThat(api.postFromIp(attacker, "/api/v1/auth/signup", null, signup)).hasStatus(429);
		// ...and a different address is not affected.
		assertThat(badLogin("198.51.100." + (1 + (int) (Math.random() * 250)))).hasStatus(401);
	}

	@Test
	void aBlockedIpDoesNotSlowTheRestOfTheApi() throws Exception {
		String attacker = "192.0.2." + (1 + (int) (Math.random() * 250));
		for (int i = 0; i < 6; i++) {
			badLogin(attacker);
		}
		TimeUnit.MILLISECONDS.sleep(10);
		Session honest = api.signup();
		assertThat(api.get("/api/v1/merchants/me", honest.bearer())).hasStatus(200);
	}

}
