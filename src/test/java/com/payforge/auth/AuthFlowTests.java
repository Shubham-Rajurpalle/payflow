package com.payforge.auth;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.assertj.MvcTestResult;

import com.payforge.support.IntegrationTest;
import com.payforge.support.TestApi;
import com.payforge.support.TestApi.Session;

import tools.jackson.databind.JsonNode;

/** Signup, login, refresh-token rotation and logout, through the real HTTP layer and a real database. */
@IntegrationTest
class AuthFlowTests {

	@Autowired
	TestApi api;

	@Autowired
	JdbcTemplate jdbc;

	// ---------- signup ----------

	@Test
	void signupReturnsTokensAndTheAccessTokenWorks() {
		String email = "new-" + java.util.UUID.randomUUID() + "@example.com";

		MvcTestResult signup = api.post("/api/v1/auth/signup", null,
				Map.of("email", email, "password", TestApi.PASSWORD, "businessName", "  Chai Point  "));

		assertThat(signup).hasStatus(201);
		JsonNode tokens = api.body(signup);
		assertThat(tokens.get("tokenType").asString()).isEqualTo("Bearer");
		assertThat(tokens.get("expiresIn").asLong()).isEqualTo(900);
		assertThat(tokens.get("refreshToken").asString()).startsWith("rt_");

		MvcTestResult me = api.get("/api/v1/merchants/me", "Bearer " + tokens.get("accessToken").asString());
		assertThat(me).hasStatusOk();
		assertThat(me).bodyJson().extractingPath("$.email").isEqualTo(email);
		assertThat(me).bodyJson().extractingPath("$.businessName").isEqualTo("Chai Point");
		assertThat(me).bodyJson().extractingPath("$.status").isEqualTo("ACTIVE");
		// The entity is never serialised: nothing about the password leaves the server.
		assertThat(me).bodyJson().doesNotHavePath("$.passwordHash");
	}

	@Test
	void thePasswordIsStoredAsABcryptHashNeverAsText() {
		Session session = api.signup();

		String stored = jdbc.queryForObject("select password_hash from merchants where id = ?", String.class,
				session.merchantId());

		// $2a$ = BCrypt, 04 = the work factor configured for tests, then salt + hash.
		assertThat(stored).startsWith("$2a$04$").hasSize(60).doesNotContain(TestApi.PASSWORD);
	}

	@Test
	void signupWithAnEmailThatIsTakenIs409EvenInAnotherCase() {
		Session existing = api.signup();

		MvcTestResult again = api.post("/api/v1/auth/signup", null, Map.of("email",
				existing.email().toUpperCase(), "password", TestApi.PASSWORD, "businessName", "Copycat"));

		assertThat(again).hasStatus(409);
		assertThat(again).bodyJson().extractingPath("$.code").isEqualTo("email_taken");
	}

	@Test
	void signupWithBadInputIs400AndListsEveryBrokenField() {
		MvcTestResult result = api.post("/api/v1/auth/signup", null,
				Map.of("email", "not-an-email", "password", "short", "businessName", ""));

		assertThat(result).hasStatus(400);
		assertThat(result).hasContentType("application/problem+json");
		assertThat(result).bodyJson().extractingPath("$.code").isEqualTo("validation_failed");
		assertThat(result).bodyJson().extractingPath("$.errors[*].field").asArray()
			.contains("email", "password", "businessName");
	}

	// ---------- login ----------

	@Test
	void loginWithTheRightPasswordReturnsWorkingTokens() {
		Session session = api.signup();

		MvcTestResult login = api.post("/api/v1/auth/login", null,
				Map.of("email", session.email(), "password", TestApi.PASSWORD));

		assertThat(login).hasStatusOk();
		String accessToken = api.body(login).get("accessToken").asString();
		assertThat(api.get("/api/v1/merchants/me", "Bearer " + accessToken)).hasStatusOk();
	}

	@Test
	void wrongPasswordAndUnknownEmailGiveTheSameAnswer() throws Exception {
		Session session = api.signup();

		MvcTestResult wrongPassword = api.post("/api/v1/auth/login", null,
				Map.of("email", session.email(), "password", "wrong-password-123"));
		MvcTestResult unknownEmail = api.post("/api/v1/auth/login", null,
				Map.of("email", "nobody-" + session.email(), "password", TestApi.PASSWORD));

		assertThat(wrongPassword).hasStatus(401);
		assertThat(wrongPassword).bodyJson().extractingPath("$.code").isEqualTo("invalid_credentials");
		// Byte-for-byte identical, so the reply cannot be used to test which e-mails have an account.
		assertThat(unknownEmail).hasStatus(401);
		assertThat(unknownEmail.getResponse().getContentAsString())
			.isEqualTo(wrongPassword.getResponse().getContentAsString());
	}

	@Test
	void aSuspendedMerchantCannotLogIn() {
		Session session = api.signup();
		jdbc.update("update merchants set status = 'SUSPENDED' where id = ?", session.merchantId());

		MvcTestResult login = api.post("/api/v1/auth/login", null,
				Map.of("email", session.email(), "password", TestApi.PASSWORD));

		assertThat(login).hasStatus(401);
	}

	// ---------- refresh ----------

	@Test
	void refreshReturnsANewPairAndTheOldRefreshTokenStopsWorking() {
		Session session = api.signup();

		MvcTestResult refreshed = refresh(session.refreshToken());

		assertThat(refreshed).hasStatusOk();
		JsonNode tokens = api.body(refreshed);
		assertThat(tokens.get("refreshToken").asString()).isNotEqualTo(session.refreshToken());
		assertThat(api.get("/api/v1/merchants/me", "Bearer " + tokens.get("accessToken").asString())).hasStatusOk();

		// Rotation: the token that was just used is dead.
		MvcTestResult reuse = refresh(session.refreshToken());
		assertThat(reuse).hasStatus(401);
		assertThat(reuse).bodyJson().extractingPath("$.code").isEqualTo("invalid_credentials");
	}

	@Test
	void reusingARotatedTokenEndsTheWholeSession() {
		Session session = api.signup();
		String second = api.body(refresh(session.refreshToken())).get("refreshToken").asString();

		// Someone presents the first token again: two parties hold the same token.
		assertThat(refresh(session.refreshToken())).hasStatus(401);

		// So the newest token of that session is revoked too, whoever holds it.
		assertThat(refresh(second)).hasStatus(401);
	}

	@Test
	void aSessionOnAnotherDeviceIsNotAffectedByReuseElsewhere() {
		Session laptop = api.signup();
		String phone = api.body(api.post("/api/v1/auth/login", null,
				Map.of("email", laptop.email(), "password", TestApi.PASSWORD)))
			.get("refreshToken")
			.asString();
		refresh(laptop.refreshToken());
		refresh(laptop.refreshToken()); // reuse: kills the laptop's family only

		assertThat(refresh(phone)).hasStatusOk();
	}

	@Test
	void onlyTheHashOfARefreshTokenIsStored() {
		Session session = api.signup();

		Integer raw = jdbc.queryForObject("select count(*) from refresh_tokens where token_hash = ?", Integer.class,
				session.refreshToken());
		Integer hashed = jdbc.queryForObject("select count(*) from refresh_tokens where token_hash = ?", Integer.class,
				SecretTokens.sha256Hex(session.refreshToken()));

		assertThat(raw).isZero();
		assertThat(hashed).isOne();
	}

	@Test
	void anExpiredRefreshTokenIsRejected() {
		Session session = api.signup();
		jdbc.update("update refresh_tokens set expires_at = now() - interval '1 second' where token_hash = ?",
				SecretTokens.sha256Hex(session.refreshToken()));

		assertThat(refresh(session.refreshToken())).hasStatus(401);
	}

	@Test
	void anUnknownRefreshTokenIsRejected() {
		assertThat(refresh("rt_this-token-was-never-issued")).hasStatus(401);
	}

	@Test
	void whenTheSameTokenIsUsedTenTimesAtOnceExactlyOneRequestWins() throws Exception {
		Session session = api.signup();
		int threads = 10;
		ExecutorService pool = Executors.newFixedThreadPool(threads);
		// All threads wait on this latch and are released together, so the requests
		// really do overlap instead of running one after another.
		CountDownLatch start = new CountDownLatch(1);
		List<Future<Integer>> futures = new ArrayList<>();
		try {
			for (int i = 0; i < threads; i++) {
				futures.add(pool.submit(() -> {
					start.await();
					return refresh(session.refreshToken()).getResponse().getStatus();
				}));
			}
			start.countDown();

			List<Integer> statuses = new ArrayList<>();
			for (Future<Integer> future : futures) {
				statuses.add(future.get(30, TimeUnit.SECONDS));
			}

			// The single UPDATE ... WHERE revoked_at IS NULL lets one caller through.
			assertThat(statuses).filteredOn(status -> status == 200).hasSize(1);
			assertThat(statuses).filteredOn(status -> status == 401).hasSize(threads - 1);
		}
		finally {
			pool.shutdownNow();
		}
	}

	// ---------- logout ----------

	@Test
	void logoutRevokesTheRefreshTokenAndCanBeRepeated() {
		Session session = api.signup();

		assertThat(api.post("/api/v1/auth/logout", null, Map.of("refreshToken", session.refreshToken())))
			.hasStatus(204);

		assertThat(refresh(session.refreshToken())).hasStatus(401);
		// Idempotent: logging out twice (a double click, a retry) is not an error.
		assertThat(api.post("/api/v1/auth/logout", null, Map.of("refreshToken", session.refreshToken())))
			.hasStatus(204);
	}

	private MvcTestResult refresh(String refreshToken) {
		return api.post("/api/v1/auth/refresh", null, Map.of("refreshToken", refreshToken));
	}

}
