package com.payforge.fraud;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;

import com.payforge.acquirer.FakeAcquirer;
import com.payforge.acquirer.TestCard;
import com.payforge.support.IntegrationTest;
import com.payforge.support.TestApi;
import com.payforge.support.TestApi.Session;

import tools.jackson.databind.JsonNode;

/** Phase 10: the fraud check inside the real payment flow (real Postgres, Redis, and the fake bank). */
@IntegrationTest
@TestPropertySource(properties = "payforge.fraud.enabled=true")
class FraudFlowTests {

	private static final String CARD = TestCard.APPROVED.number();

	private static final String OTHER_CARD = "5555555555554444";

	private static final long BIG = 6_000_000L; // over the platform's 50,000 rupee line

	@Autowired
	TestApi api;

	@Autowired
	FakeAcquirer bank;

	@Autowired
	JdbcTemplate jdbc;

	private JsonNode pay(Session s, String card, long amount) {
		return api.body(api.createPayment(s, card, amount));
	}

	private void addRule(Session s, Map<String, Object> rule) {
		assertThat(api.post("/api/v1/fraud/rules", s.bearer(), rule)).hasStatus(201);
	}

	@Test
	void anOrdinaryPaymentIsAuthorizedExactlyAsBefore() {
		Session s = api.signup();

		JsonNode payment = pay(s, CARD, 50_000);

		assertThat(payment.get("status").asString()).isEqualTo("AUTHORIZED");
		assertThat(payment.get("nextAction").isNull()).isTrue();
		// No signal, no row: nothing to explain.
		assertThat(api.get("/api/v1/fraud/assessments/" + payment.get("id").asString(), s.bearer())).hasStatus(404);
	}

	@Test
	void aLargePaymentNeedsAChallengeAndNeverReachesTheBank() {
		Session s = api.signup();

		JsonNode payment = pay(s, CARD, BIG);
		String id = payment.get("id").asString();

		assertThat(payment.get("status").asString()).isEqualTo("REQUIRES_ACTION");
		assertThat(payment.get("awaitingBank").asBoolean()).isFalse();
		assertThat(payment.get("nextAction").get("type").asString()).isEqualTo("three_ds");
		assertThat(payment.get("nextAction").get("token").asString()).matches("[0-9a-f]{32}");
		assertThat(bank.callCount("auth:" + id)).as("the bank is not asked before the cardholder is verified").isZero();

		JsonNode why = api.body(api.get("/api/v1/fraud/assessments/" + id, s.bearer()));
		assertThat(why.get("decision").asString()).isEqualTo("REVIEW");
		assertThat(why.get("score").asInt()).isEqualTo(60);
		assertThat(why.get("reasons").get(0).asString()).contains("50,000").contains("+60");
		assertThat(why.toString()).doesNotContain(CARD);
	}

	@Test
	void theMerchantCanFetchTheChallengeLinkAgainWhileTheCardholderHasNotFinished() {
		Session s = api.signup();
		JsonNode created = pay(s, CARD, BIG);

		JsonNode fetched = api.body(api.get("/api/v1/payments/" + created.get("id").asString(), s.bearer()));

		assertThat(fetched.get("status").asString()).isEqualTo("REQUIRES_ACTION");
		assertThat(fetched.get("nextAction").get("token").asString())
			.isEqualTo(created.get("nextAction").get("token").asString());
	}

	@Test
	void aPaymentWaitingForTheChallengeCannotBeCapturedOrVoided() {
		Session s = api.signup();
		String id = pay(s, CARD, BIG).get("id").asString();

		assertThat(api.post("/api/v1/payments/" + id + "/capture", s.bearer(), Map.of())).hasStatus(409);
		assertThat(api.post("/api/v1/payments/" + id + "/void", s.bearer(), Map.of())).hasStatus(409);
	}

	@Test
	void aMerchantBinRuleBlocksThatMerchantOnly() {
		Session strict = api.signup();
		Session other = api.signup();
		addRule(strict, Map.of("type", "BIN_BLOCKLIST", "binPrefix", CARD.substring(0, 6), "score", 100,
				"description", "Block this card programme"));

		JsonNode blocked = pay(strict, CARD, 50_000);

		assertThat(blocked.get("status").asString()).isEqualTo("FAILED");
		assertThat(blocked.get("failureReason").asString()).isEqualTo("blocked_by_risk_rules");
		assertThat(bank.callCount("auth:" + blocked.get("id").asString())).isZero();
		assertThat(api.body(api.get("/api/v1/fraud/assessments/" + blocked.get("id").asString(), strict.bearer()))
			.get("decision").asString()).isEqualTo("BLOCK");
		// The same card at another merchant is untouched: rules belong to the merchant that made them.
		assertThat(pay(other, CARD, 50_000).get("status").asString()).isEqualTo("AUTHORIZED");
		// ...and a different card at the strict merchant is fine.
		assertThat(pay(strict, OTHER_CARD, 50_000).get("status").asString()).isEqualTo("AUTHORIZED");
	}

	@Test
	void cardVelocityBlocksTheUseThatCrossesTheLimitAndNotOtherCards() {
		Session s = api.signup();
		addRule(s, Map.of("type", "CARD_VELOCITY", "threshold", 2, "windowSeconds", 60, "score", 100, "description",
				"Same card more than twice a minute"));

		assertThat(pay(s, CARD, 10_000).get("status").asString()).isEqualTo("AUTHORIZED");
		assertThat(pay(s, CARD, 10_000).get("status").asString()).isEqualTo("AUTHORIZED");
		JsonNode third = pay(s, CARD, 10_000);

		assertThat(third.get("status").asString()).isEqualTo("FAILED");
		assertThat(third.get("failureReason").asString()).isEqualTo("blocked_by_risk_rules");
		assertThat(pay(s, OTHER_CARD, 10_000).get("status").asString()).as("another card has its own count")
			.isEqualTo("AUTHORIZED");
	}

	@Test
	void theBlockedPaymentIsInTheMerchantsHistoryAndItsEventsAreRecorded() {
		Session s = api.signup();
		addRule(s, Map.of("type", "AMOUNT_OVER", "threshold", 1, "score", 150, "description", "Everything is too big"));

		UUID id = UUID.fromString(pay(s, CARD, 50_000).get("id").asString());

		assertThat(jdbc.queryForList("SELECT event_type FROM outbox_events WHERE aggregate_id = ? ORDER BY seq", String.class, id))
			.containsExactly("payment.failed");
		assertThat(jdbc.queryForList("SELECT to_status FROM payment_status_history WHERE payment_id = ? ORDER BY id",
				String.class, id)).containsExactly("INITIATED", "FAILED");
	}

	@Test
	void rulesAreValidatedAndOnlyTheOwnerCanRemoveThem() {
		Session s = api.signup();
		Session other = api.signup();

		assertThat(api.post("/api/v1/fraud/rules", s.bearer(),
				Map.of("type", "BIN_BLOCKLIST", "score", 50, "description", "no prefix"))).hasStatus(400);
		assertThat(api.post("/api/v1/fraud/rules", s.bearer(),
				Map.of("type", "CARD_VELOCITY", "threshold", 3, "score", 50, "description", "no window"))).hasStatus(400);
		assertThat(api.post("/api/v1/fraud/rules", s.bearer(),
				Map.of("type", "AMOUNT_OVER", "threshold", 100, "score", 500, "description", "score too high"))).hasStatus(400);

		JsonNode created = api.body(api.post("/api/v1/fraud/rules", s.bearer(),
				Map.of("type", "AMOUNT_OVER", "threshold", 100, "score", 50, "description", "mine")));
		String ruleId = created.get("id").asString();
		assertThat(api.delete("/api/v1/fraud/rules/" + ruleId, other.bearer())).hasStatus(404);

		JsonNode visible = api.body(api.get("/api/v1/fraud/rules", s.bearer()));
		assertThat(visible.toString()).contains(ruleId).contains("\"platformRule\":true");
		String platformRule = jdbc.queryForObject("SELECT id::text FROM fraud_rules WHERE merchant_id IS NULL LIMIT 1", String.class);
		assertThat(api.delete("/api/v1/fraud/rules/" + platformRule, s.bearer())).as("platform rules are read-only").hasStatus(404);
		assertThat(api.delete("/api/v1/fraud/rules/" + ruleId, s.bearer())).hasStatus(204);
	}

	@Test
	void replayingTheCreateRequestReturnsTheSameChallengeNotANewOne() {
		Session s = api.signup();
		String key = UUID.randomUUID().toString();

		JsonNode first = api.body(api.postWithKey("/api/v1/payments", s.bearer(), TestApi.paymentBody(CARD, BIG), key));
		JsonNode replay = api.body(api.postWithKey("/api/v1/payments", s.bearer(), TestApi.paymentBody(CARD, BIG), key));

		assertThat(replay.get("id").asString()).isEqualTo(first.get("id").asString());
		assertThat(replay.get("nextAction").get("token").asString()).isEqualTo(first.get("nextAction").get("token").asString());
		assertThat(jdbc.queryForObject("SELECT count(*) FROM three_ds_sessions WHERE payment_id = ?::uuid", Integer.class,
				first.get("id").asString())).isEqualTo(1);
	}

}
