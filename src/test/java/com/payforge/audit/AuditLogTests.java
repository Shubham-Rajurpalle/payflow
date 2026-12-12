package com.payforge.audit;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import com.payforge.acquirer.TestCard;
import com.payforge.support.IntegrationTest;
import com.payforge.support.TestApi;
import com.payforge.support.TestApi.Session;

import tools.jackson.databind.JsonNode;

/** The aspect wired into the real application: who did what, whether it worked, and what is never written. */
@IntegrationTest
class AuditLogTests {

	@Autowired
	TestApi api;

	@Autowired
	JdbcTemplate jdbc;

	private List<Map<String, Object>> rows(UUID merchantId, String action) {
		return jdbc.queryForList("SELECT * FROM audit_logs WHERE merchant_id = ? AND action = ? ORDER BY id", merchantId, action);
	}

	@Test
	void creatingAnApiKeyIsAuditedAndTheSecretIsNowhereInTheLog() {
		Session s = api.signup();

		JsonNode key = api.createApiKey(s, "production server");

		Map<String, Object> row = rows(s.merchantId(), "API_KEY_CREATE").get(0);
		assertThat(row).containsEntry("outcome", "SUCCESS").containsEntry("actor_type", "DASHBOARD")
			.containsEntry("actor_id", s.merchantId()).containsEntry("resource_type", "api_key")
			.containsEntry("resource_id", key.get("id").asString()).containsEntry("details", "name=production server");
		assertThat(row.get("ip")).isNotNull();
		// The whole table, every column: the secret must not be in it anywhere.
		assertThat(jdbc.queryForList("SELECT * FROM audit_logs WHERE merchant_id = ?", s.merchantId()).toString())
			.doesNotContain(key.get("secret").asString());
	}

	@Test
	void aFailedOperationLeavesAFailureRowEvenThoughItsOwnTransactionRolledBack() {
		Session s = api.signup();
		UUID id = api.capturedPayment(s, TestCard.APPROVED.number(), 100_000);

		// A captured payment cannot be voided: the transition is refused inside a transaction that then rolls back.
		assertThat(api.post("/api/v1/payments/" + id + "/void", s.bearer(), Map.of())).hasStatus(409);

		Map<String, Object> row = rows(s.merchantId(), "PAYMENT_VOID").get(0);
		assertThat(row).containsEntry("outcome", "FAILURE").containsEntry("resource_id", id.toString());
		assertThat(row.get("error_code")).isNotNull();
	}

	@Test
	void anUnknownPaymentIsAuditedAsFailureNotFound() {
		Session s = api.signup();
		UUID missing = UUID.randomUUID();

		assertThat(api.post("/api/v1/payments/" + missing + "/capture", s.bearer(), Map.of())).hasStatus(404);

		assertThat(rows(s.merchantId(), "PAYMENT_CAPTURE")).singleElement()
			.satisfies(r -> assertThat(r).containsEntry("outcome", "FAILURE").containsEntry("error_code", "not_found")
				.containsEntry("resource_id", missing.toString()));
	}

	@Test
	void aCallMadeWithAnApiKeyIsAttributedToThatKeyNotToTheMerchant() {
		Session s = api.signup();
		JsonNode key = api.createApiKey(s, "server");

		assertThat(api.createPayment(new Session(s.merchantId(), s.email(), key.get("secret").asString(), null), TestCard.APPROVED.number(), 50_000))
			.hasStatus(201);

		Map<String, Object> row = rows(s.merchantId(), "PAYMENT_CREATE").get(0);
		assertThat(row).containsEntry("actor_type", "API_KEY").containsEntry("actor_id", UUID.fromString(key.get("id").asString()))
			.containsEntry("details", "50000 INR");
	}

	@Test
	void aFailedLoginIsRecordedWithoutAnyAccountDetails() {
		String email = "nobody-" + UUID.randomUUID() + "@example.com";

		assertThat(api.post("/api/v1/auth/login", null, Map.of("email", email, "password", "wrong-password-123"))).hasStatus(401);

		List<Map<String, Object>> failures = jdbc.queryForList(
				"SELECT * FROM audit_logs WHERE action = 'LOGIN' AND outcome = 'FAILURE' AND error_code = 'invalid_credentials' ORDER BY id DESC LIMIT 1");
		assertThat(failures).hasSize(1);
		assertThat(failures.get(0).toString()).doesNotContain(email).doesNotContain("wrong-password-123");
		assertThat(failures.get(0)).containsEntry("actor_type", "ANONYMOUS");
	}

	@Test
	void aMerchantReadsOnlyItsOwnTrailNewestFirstAndCanFilterByAction() {
		Session mine = api.signup();
		Session other = api.signup();
		api.createApiKey(mine, "a");
		api.createApiKey(mine, "b");
		api.createApiKey(other, "theirs");
		api.capturedPayment(mine, TestCard.APPROVED.number(), 20_000);

		JsonNode all = api.body(api.get("/api/v1/audit-logs", mine.bearer()));
		JsonNode keysOnly = api.body(api.get("/api/v1/audit-logs?action=API_KEY_CREATE", mine.bearer()));

		assertThat(all.size()).isGreaterThanOrEqualTo(4); // 2 keys + create + capture
		for (JsonNode entry : all) {
			assertThat(entry.get("merchantId").asString()).isEqualTo(mine.merchantId().toString());
		}
		assertThat(keysOnly).hasSize(2);
		assertThat(keysOnly.get(0).get("details").asString()).isEqualTo("name=b"); // newest first
		assertThat(api.get("/api/v1/audit-logs", null)).hasStatus(401);
	}

}
