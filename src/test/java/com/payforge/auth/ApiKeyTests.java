package com.payforge.auth;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.assertj.MvcTestResult;

import com.payforge.support.IntegrationTest;
import com.payforge.support.TestApi;
import com.payforge.support.TestApi.Session;

import tools.jackson.databind.JsonNode;

/** API keys: creation, the three ways to send one, revocation, and what a key is NOT allowed to do. */
@IntegrationTest
class ApiKeyTests {

	static final String ME = "/api/v1/merchants/me";

	@Autowired
	TestApi api;

	@Autowired
	JdbcTemplate jdbc;

	@Test
	void creatingAKeyShowsTheSecretOnceAndStoresOnlyItsHash() {
		Session session = api.signup();

		MvcTestResult created = api.post("/api/v1/api-keys", session.bearer(), Map.of("name", "production server"));

		assertThat(created).hasStatus(201);
		JsonNode key = api.body(created);
		String secret = key.get("secret").asString();
		assertThat(key.get("keyId").asString()).startsWith("pk_live_");
		assertThat(secret).startsWith("sk_live_").hasSizeGreaterThan(40);

		Map<String, Object> row = jdbc.queryForMap("select * from api_keys where key_id = ?",
				key.get("keyId").asString());
		assertThat(row.get("secret_hash")).isEqualTo(SecretTokens.sha256Hex(secret));
		assertThat(row.values()).doesNotContain(secret);

		// The list never contains a secret: the server could not show it even if it wanted to.
		MvcTestResult list = api.get("/api/v1/api-keys", session.bearer());
		assertThat(list).hasStatusOk();
		assertThat(list).bodyJson().extractingPath("$[0].keyId").isEqualTo(key.get("keyId").asString());
		assertThat(list).bodyJson().extractingPath("$[0].name").isEqualTo("production server");
		assertThat(list).bodyJson().doesNotHavePath("$[0].secret");
		assertThat(list).bodyJson().doesNotHavePath("$[0].secretHash");
	}

	@Test
	void aKeyAuthenticatesAsBearerAndAsBasic() {
		Session session = api.signup();
		JsonNode key = api.createApiKey(session, "server");
		String keyId = key.get("keyId").asString();
		String secret = key.get("secret").asString();

		assertThat(api.get(ME, "Bearer " + secret)).hasStatusOk()
			.bodyJson()
			.extractingPath("$.id")
			.isEqualTo(session.merchantId().toString());
		// curl -u pk_live_...:sk_live_...
		assertThat(api.get(ME, basic(keyId + ":" + secret))).hasStatusOk();
		// curl -u sk_live_...:   (Stripe's style: secret as user name, empty password)
		assertThat(api.get(ME, basic(secret + ":"))).hasStatusOk();
		// Scheme names are case-insensitive.
		assertThat(api.get(ME, "bearer " + secret)).hasStatusOk();
	}

	@Test
	void aWrongKeyIdOrAnUnknownSecretIsRejected() {
		Session session = api.signup();
		String secret = api.createApiKey(session, "server").get("secret").asString();

		assertThat(api.get(ME, basic("pk_live_someone-else:" + secret))).hasStatus(401);
		assertThat(api.get(ME, "Bearer sk_live_this-secret-was-never-issued")).hasStatus(401);
		assertThat(api.get(ME, "Basic !!!not-base64!!!")).hasStatus(401);
		assertThat(api.get(ME, basic("no-colon-here"))).hasStatus(401);
	}

	@Test
	void usingAKeyRecordsWhenItWasLastUsed() {
		Session session = api.signup();
		JsonNode key = api.createApiKey(session, "server");
		UUID id = UUID.fromString(key.get("id").asString());
		assertThat(lastUsedAt(id)).isNull();

		api.get(ME, "Bearer " + key.get("secret").asString());
		Timestamp first = lastUsedAt(id);
		api.get(ME, "Bearer " + key.get("secret").asString());

		assertThat(first).isNotNull();
		// The second call is within the same minute, so it did not write again.
		assertThat(lastUsedAt(id)).isEqualTo(first);
	}

	@Test
	void aRevokedKeyIsRejected() {
		Session session = api.signup();
		JsonNode key = api.createApiKey(session, "old server");
		String secret = key.get("secret").asString();
		String url = "/api/v1/api-keys/" + key.get("id").asString();
		assertThat(api.get(ME, "Bearer " + secret)).hasStatusOk();

		assertThat(api.delete(url, session.bearer())).hasStatus(204);

		MvcTestResult afterRevoke = api.get(ME, "Bearer " + secret);
		assertThat(afterRevoke).hasStatus(401);
		assertThat(afterRevoke).bodyJson().extractingPath("$.code").isEqualTo("unauthenticated");
		// Still listed, marked as revoked (a soft delete), and revoking again is fine.
		assertThat(api.get("/api/v1/api-keys", session.bearer())).bodyJson().extractingPath("$[0].revokedAt").isNotNull();
		assertThat(api.delete(url, session.bearer())).hasStatus(204);
	}

	@Test
	void anApiKeyCannotManageApiKeys() {
		Session session = api.signup();
		JsonNode key = api.createApiKey(session, "server");
		String asKey = "Bearer " + key.get("secret").asString();

		// 403, not 401: we know exactly who this is, and the answer is no.
		MvcTestResult list = api.get("/api/v1/api-keys", asKey);
		assertThat(list).hasStatus(403);
		assertThat(list).hasContentType("application/problem+json");
		assertThat(list).bodyJson().extractingPath("$.code").isEqualTo("forbidden");
		assertThat(api.post("/api/v1/api-keys", asKey, Map.of("name", "more keys"))).hasStatus(403);
		assertThat(api.delete("/api/v1/api-keys/" + key.get("id").asString(), asKey)).hasStatus(403);
	}

	@Test
	void aMerchantCannotSeeOrRevokeAnotherMerchantsKey() {
		Session owner = api.signup();
		Session other = api.signup();
		JsonNode key = api.createApiKey(owner, "owner's key");

		MvcTestResult revoke = api.delete("/api/v1/api-keys/" + key.get("id").asString(), other.bearer());

		// 404, not 403: "not yours" and "does not exist" must look the same.
		assertThat(revoke).hasStatus(404);
		assertThat(revoke).bodyJson().extractingPath("$.code").isEqualTo("not_found");
		assertThat(api.get("/api/v1/api-keys", other.bearer())).bodyJson().extractingPath("$").asArray().isEmpty();
		assertThat(api.get(ME, "Bearer " + key.get("secret").asString())).hasStatusOk();
	}

	@Test
	void aSuspendedMerchantsKeyStopsWorking() {
		Session session = api.signup();
		String secret = api.createApiKey(session, "server").get("secret").asString();
		jdbc.update("update merchants set status = 'SUSPENDED' where id = ?", session.merchantId());

		assertThat(api.get(ME, "Bearer " + secret)).hasStatus(401);
	}

	@Test
	void aKeyNeedsAName() {
		Session session = api.signup();

		MvcTestResult result = api.post("/api/v1/api-keys", session.bearer(), Map.of("name", " "));

		assertThat(result).hasStatus(400);
		assertThat(result).bodyJson().extractingPath("$.errors[0].field").isEqualTo("name");
	}

	private Timestamp lastUsedAt(UUID id) {
		return jdbc.queryForObject("select last_used_at from api_keys where id = ?", Timestamp.class, id);
	}

	private static String basic(String userAndPassword) {
		return "Basic " + Base64.getEncoder().encodeToString(userAndPassword.getBytes(StandardCharsets.UTF_8));
	}

}
