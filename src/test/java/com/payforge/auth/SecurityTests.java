package com.payforge.auth;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;

import com.payforge.support.IntegrationTest;
import com.payforge.support.TestApi;
import com.payforge.support.TestApi.Session;

/** The filter chain as a whole: what gets a 401, the shape of every error, and CORS. */
@IntegrationTest
class SecurityTests {

	static final String ME = "/api/v1/merchants/me";

	@Autowired
	TestApi api;

	@Autowired
	MockMvcTester mvc;

	@Autowired
	SecurityProperties properties;

	// ---------- 401 ----------

	@Test
	void noCredentialsIs401AsProblemJson() {
		MvcTestResult result = api.get(ME, null);

		assertThat(result).hasStatus(401);
		assertThat(result).hasContentType("application/problem+json");
		assertThat(result).hasHeader("WWW-Authenticate", "Bearer");
		assertThat(result).bodyJson().extractingPath("$.code").isEqualTo("unauthenticated");
		assertThat(result).bodyJson().extractingPath("$.type").isEqualTo("urn:payforge:problem:unauthenticated");
		assertThat(result).bodyJson().extractingPath("$.status").isEqualTo(401);
		assertThat(result).bodyJson().extractingPath("$.detail").isEqualTo("Authentication is required");
	}

	@Test
	void aTokenThatIsNotOursIs401() {
		assertThat(api.get(ME, "Bearer not-a-jwt")).hasStatus(401);
		assertThat(api.get(ME, "Bearer a.b.c")).hasStatus(401);
		assertThat(api.get(ME, "Digest whatever")).hasStatus(401);

		// Well-formed and unexpired, but signed with a key that is not ours.
		SecurityProperties otherKey = new SecurityProperties(
				new SecurityProperties.Jwt(JwtServiceTests.OTHER_SECRET, Duration.ofMinutes(15)),
				Duration.ofDays(14), 4, List.of());
		String forged = new JwtService(otherKey, Clock.systemUTC()).issue(UUID.randomUUID());
		MvcTestResult result = api.get(ME, "Bearer " + forged);
		assertThat(result).hasStatus(401);
		assertThat(result).bodyJson().extractingPath("$.detail").isEqualTo("The credentials are invalid or expired");
	}

	@Test
	void anExpiredAccessTokenIs401() {
		Session session = api.signup();
		// Signed with the real key, but by a clock that is an hour slow: it expired 45 minutes ago.
		Clock anHourAgo = Clock.fixed(Instant.now().minus(Duration.ofHours(1)), ZoneOffset.UTC);
		String expired = new JwtService(properties, anHourAgo).issue(session.merchantId());

		assertThat(api.get(ME, "Bearer " + expired)).hasStatus(401);
		assertThat(api.get(ME, session.bearer())).hasStatusOk();
	}

	@Test
	void aBrokenTokenIsRejectedEvenOnAPublicEndpoint() {
		assertThat(api.get("/api/v1/meta", null)).hasStatusOk();
		assertThat(api.get("/api/v1/meta", "Bearer broken")).hasStatus(401);
	}

	@Test
	void aStaleAuthorizationHeaderDoesNotBlockLogin() {
		Session session = api.signup();

		MvcTestResult login = api.post("/api/v1/auth/login", "Bearer expired-or-garbage",
				Map.of("email", session.email(), "password", TestApi.PASSWORD));

		assertThat(login).hasStatusOk();
	}

	// ---------- one error shape for everything ----------

	@Test
	void frameworkErrorsHaveTheSameShapeAsOurOwn() {
		Session session = api.signup();

		MvcTestResult unknownPath = api.get("/api/v1/does-not-exist", session.bearer());
		assertThat(unknownPath).hasStatus(404);
		assertThat(unknownPath).hasContentType("application/problem+json");
		assertThat(unknownPath).bodyJson().extractingPath("$.code").isEqualTo("not_found");

		MvcTestResult wrongMethod = api.post(ME, session.bearer(), Map.of());
		assertThat(wrongMethod).hasStatus(405);
		assertThat(wrongMethod).bodyJson().extractingPath("$.code").isEqualTo("method_not_allowed");

		MvcTestResult malformedJson = mvc.post()
			.uri("/api/v1/auth/login")
			.contentType(MediaType.APPLICATION_JSON)
			.content("{ this is not json")
			.exchange();
		assertThat(malformedJson).hasStatus(400);
		assertThat(malformedJson).bodyJson().extractingPath("$.code").isEqualTo("bad_request");

		MvcTestResult notAUuid = api.get("/api/v1/payments/12345", session.bearer());
		assertThat(notAUuid).hasStatus(400);
		assertThat(notAUuid).bodyJson().extractingPath("$.code").isEqualTo("bad_request");
	}

	// ---------- CORS ----------

	@Test
	void preflightFromTheDashboardOriginIsAllowed() {
		MvcTestResult preflight = mvc.options()
			.uri(ME)
			.header("Origin", "http://localhost:5173")
			.header("Access-Control-Request-Method", "GET")
			.header("Access-Control-Request-Headers", "authorization")
			.exchange();

		// No Authorization header on a preflight, and still 200: CORS runs before authentication.
		assertThat(preflight).hasStatusOk();
		assertThat(preflight).hasHeader("Access-Control-Allow-Origin", "http://localhost:5173");
		assertThat(preflight.getResponse().getHeader("Access-Control-Allow-Headers")).containsIgnoringCase("authorization");
		assertThat(preflight).doesNotContainHeader("Access-Control-Allow-Credentials");
	}

	@Test
	void preflightFromAnyOtherOriginIsRefused() {
		MvcTestResult preflight = mvc.options()
			.uri(ME)
			.header("Origin", "https://evil.example")
			.header("Access-Control-Request-Method", "GET")
			.exchange();

		assertThat(preflight).hasStatus(403);
		assertThat(preflight).doesNotContainHeader("Access-Control-Allow-Origin");
	}

}
