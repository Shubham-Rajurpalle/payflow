package com.payforge.payment;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.assertj.MvcTestResult;

import com.payforge.acquirer.TestCard;
import com.payforge.support.IntegrationTest;
import com.payforge.support.TestApi;
import com.payforge.support.TestApi.Session;

import tools.jackson.databind.JsonNode;

/** The payments API end to end: HTTP, security, service, real database, the fake bank. */
@IntegrationTest
class PaymentApiTests {

	static final String OK_CARD = TestCard.APPROVED.number();

	@Autowired
	TestApi api;

	@Autowired
	JdbcTemplate jdbc;

	// ---------- create + authorize ----------

	@Test
	void creatingAPaymentAuthorizesItAndReturns201() {
		Session session = api.signup();

		MvcTestResult result = api.createPayment(session, OK_CARD, 49_900L);

		assertThat(result).hasStatus(201);
		JsonNode payment = api.body(result);
		assertThat(result).hasHeader("Location", "/api/v1/payments/" + payment.get("id").asString());
		assertThat(payment.get("status").asString()).isEqualTo("AUTHORIZED");
		assertThat(payment.get("awaitingBank").asBoolean()).isFalse();
		assertThat(payment.get("amountPaise").asLong()).isEqualTo(49_900L);
		assertThat(payment.get("amountRefundedPaise").asLong()).isZero();
		assertThat(payment.get("currency").asString()).isEqualTo("INR");
		assertThat(payment.get("card").get("brand").asString()).isEqualTo("visa");
		assertThat(payment.get("card").get("last4").asString()).isEqualTo("1111");
	}

	@Test
	void theCardNumberAndCvvAreNeverStoredOrReturned() throws Exception {
		Session session = api.signup();

		MvcTestResult result = api.createPayment(session, OK_CARD, 49_900L);

		assertThat(result.getResponse().getContentAsString()).doesNotContain(OK_CARD);
		Map<String, Object> row = jdbc.queryForMap("select * from payments where id = ?",
				UUID.fromString(api.body(result).get("id").asString()));
		assertThat(row.get("card_last4")).isEqualTo("1111");
		assertThat(row.values()).doesNotContain(OK_CARD).doesNotContain("123");
		assertThat(row.keySet()).noneMatch(column -> column.contains("cvv") || column.contains("number"));
	}

	@Test
	void aDeclinedCardGivesAFailedPaymentWithTheBanksReason() {
		Session session = api.signup();

		MvcTestResult result = api.createPayment(session, TestCard.INSUFFICIENT_FUNDS.number(), 49_900L);

		// Still 201: the payment resource was created. Its status says how it went.
		assertThat(result).hasStatus(201);
		assertThat(result).bodyJson().extractingPath("$.status").isEqualTo("FAILED");
		assertThat(result).bodyJson().extractingPath("$.failureReason").isEqualTo("insufficient_funds");
	}

	@Test
	void invalidInputIsRejectedBeforeAnythingIsCreated() {
		Session session = api.signup();
		Map<String, Object> card = Map.of("number", "4111111111111112", "expMonth", 13, "expYear", 2035, "cvv", "12");
		Map<String, Object> body = new HashMap<>();
		body.put("amountPaise", 0);
		body.put("currency", "inr");
		body.put("card", card);

		MvcTestResult result = api.post("/api/v1/payments", session.bearer(), body);

		assertThat(result).hasStatus(400);
		assertThat(result).bodyJson().extractingPath("$.code").isEqualTo("validation_failed");
		assertThat(result).bodyJson().extractingPath("$.errors[*].field").asArray()
			.contains("amountPaise", "currency", "card.number", "card.expMonth", "card.cvv");
		assertThat(jdbc.queryForObject("select count(*) from payments where merchant_id = ?", Integer.class,
				session.merchantId()))
			.isZero();
	}

	@Test
	void theMaximumAmountIsOneLakhRupees() {
		Session session = api.signup();

		// 1,00,000 rupees = 1,00,00,000 paise: allowed. One paisa more: rejected.
		assertThat(api.createPayment(session, OK_CARD, 1_00_000L * 100)).hasStatus(201);
		MvcTestResult tooMuch = api.createPayment(session, OK_CARD, 1_00_000L * 100 + 1);
		assertThat(tooMuch).hasStatus(400);
		assertThat(tooMuch).bodyJson().extractingPath("$.errors[0].field").isEqualTo("amountPaise");
	}

	@Test
	void aMissingAmountOrCardIsAValidationErrorNotACrash() {
		Session session = api.signup();

		MvcTestResult result = api.post("/api/v1/payments", session.bearer(), Map.of("currency", "INR"));

		assertThat(result).hasStatus(400);
		assertThat(result).bodyJson().extractingPath("$.errors[*].field").asArray().contains("amountPaise", "card");
	}

	// ---------- get + history ----------

	@Test
	void aPaymentCanBeFetchedWithItsHistory() {
		Session session = api.signup();
		UUID id = api.capturedPayment(session, OK_CARD, 49_900L);

		assertThat(api.get("/api/v1/payments/" + id, session.bearer())).hasStatusOk()
			.bodyJson()
			.extractingPath("$.status")
			.isEqualTo("CAPTURED");

		MvcTestResult history = api.get("/api/v1/payments/" + id + "/history", session.bearer());
		assertThat(history).hasStatusOk();
		assertThat(history).bodyJson().extractingPath("$[*].to").asArray()
			.containsExactly("INITIATED", "PROCESSING", "AUTHORIZED", "CAPTURE_PENDING", "CAPTURED");
		assertThat(history).bodyJson().extractingPath("$[0].from").isNull();
	}

	// ---------- capture ----------

	@Test
	void capturingAnAuthorizedPaymentTakesTheMoney() {
		Session session = api.signup();
		UUID id = api.authorizedPayment(session, OK_CARD, 49_900L);

		MvcTestResult result = api.post("/api/v1/payments/" + id + "/capture", session.bearer(), Map.of());

		assertThat(result).hasStatusOk();
		assertThat(result).bodyJson().extractingPath("$.status").isEqualTo("CAPTURED");
	}

	@Test
	void capturingTwiceIs409() {
		Session session = api.signup();
		UUID id = api.capturedPayment(session, OK_CARD, 49_900L);

		MvcTestResult again = api.post("/api/v1/payments/" + id + "/capture", session.bearer(), Map.of());

		assertThat(again).hasStatus(409);
		assertThat(again).hasContentType("application/problem+json");
		assertThat(again).bodyJson().extractingPath("$.code").isEqualTo("illegal_transition");
		assertThat(statusOf(id)).isEqualTo("CAPTURED");
	}

	@Test
	void aFailedPaymentCannotBeCaptured() {
		Session session = api.signup();
		UUID id = UUID.fromString(
				api.body(api.createPayment(session, TestCard.DECLINED.number(), 49_900L)).get("id").asString());

		assertThat(api.post("/api/v1/payments/" + id + "/capture", session.bearer(), Map.of())).hasStatus(409);
	}

	// ---------- void ----------

	@Test
	void voidingAnAuthorizedPaymentReleasesIt() {
		Session session = api.signup();
		UUID id = api.authorizedPayment(session, OK_CARD, 49_900L);

		MvcTestResult result = api.post("/api/v1/payments/" + id + "/void", session.bearer(), Map.of());

		assertThat(result).hasStatusOk();
		assertThat(result).bodyJson().extractingPath("$.status").isEqualTo("VOIDED");
	}

	@Test
	void aCapturedPaymentCannotBeVoidedAndAVoidedOneCannotBeCaptured() {
		Session session = api.signup();
		UUID captured = api.capturedPayment(session, OK_CARD, 49_900L);
		UUID voided = api.authorizedPayment(session, OK_CARD, 49_900L);
		api.post("/api/v1/payments/" + voided + "/void", session.bearer(), Map.of());

		// Money already taken: the way back is a refund, not a void.
		assertThat(api.post("/api/v1/payments/" + captured + "/void", session.bearer(), Map.of())).hasStatus(409);
		assertThat(api.post("/api/v1/payments/" + voided + "/capture", session.bearer(), Map.of())).hasStatus(409);
	}

	// ---------- refunds ----------

	@Test
	void aFullRefundReturnsEverything() {
		Session session = api.signup();
		UUID id = api.capturedPayment(session, OK_CARD, 49_900L);

		// No amount in the body = everything that is left.
		MvcTestResult refund = api.post("/api/v1/payments/" + id + "/refunds", session.bearer(),
				Map.of("reason", "customer returned the item"));

		assertThat(refund).hasStatus(201);
		assertThat(refund).bodyJson().extractingPath("$.status").isEqualTo("SUCCEEDED");
		assertThat(refund).bodyJson().extractingPath("$.amountPaise").isEqualTo(49_900);
		assertThat(refund).bodyJson().extractingPath("$.paymentId").isEqualTo(id.toString());
		JsonNode payment = api.body(api.get("/api/v1/payments/" + id, session.bearer()));
		assertThat(payment.get("status").asString()).isEqualTo("REFUNDED");
		assertThat(payment.get("amountRefundedPaise").asLong()).isEqualTo(49_900L);
	}

	@Test
	void partialRefundsAddUpAndTheLastOneCompletesTheRefund() {
		Session session = api.signup();
		UUID id = api.capturedPayment(session, OK_CARD, 50_000L);
		String url = "/api/v1/payments/" + id + "/refunds";

		assertThat(api.post(url, session.bearer(), Map.of("amountPaise", 20_000))).hasStatus(201);
		assertThat(statusOf(id)).isEqualTo("PARTIALLY_REFUNDED");
		assertThat(api.post(url, session.bearer(), Map.of("amountPaise", 10_000))).hasStatus(201);
		assertThat(statusOf(id)).isEqualTo("PARTIALLY_REFUNDED");
		assertThat(api.post(url, session.bearer(), Map.of("amountPaise", 20_000))).hasStatus(201);
		assertThat(statusOf(id)).isEqualTo("REFUNDED");

		MvcTestResult list = api.get(url, session.bearer());
		assertThat(list).hasStatusOk();
		assertThat(list).bodyJson().extractingPath("$[*].amountPaise").asArray().containsExactly(20_000, 10_000, 20_000);
		assertThat(jdbc.queryForObject("select amount_refunded_paise from payments where id = ?", Long.class, id))
			.isEqualTo(50_000L);
	}

	@Test
	void aRefundLargerThanWhatIsLeftIsRejectedAndChangesNothing() {
		Session session = api.signup();
		UUID id = api.capturedPayment(session, OK_CARD, 50_000L);
		String url = "/api/v1/payments/" + id + "/refunds";
		api.post(url, session.bearer(), Map.of("amountPaise", 30_000));

		// 30,000 already refunded, 20,000 left: 20,001 is one paisa too many.
		MvcTestResult tooMuch = api.post(url, session.bearer(), Map.of("amountPaise", 20_001));

		assertThat(tooMuch).hasStatus(400);
		assertThat(tooMuch).bodyJson().extractingPath("$.code").isEqualTo("refund_exceeds_captured_amount");
		assertThat(statusOf(id)).isEqualTo("PARTIALLY_REFUNDED");
		assertThat(jdbc.queryForObject("select count(*) from refunds where payment_id = ?", Integer.class, id))
			.isEqualTo(1);
		// Exactly what is left is still fine.
		assertThat(api.post(url, session.bearer(), Map.of("amountPaise", 20_000))).hasStatus(201);
	}

	@Test
	void onlyCapturedMoneyCanBeRefunded() {
		Session session = api.signup();
		UUID authorizedOnly = api.authorizedPayment(session, OK_CARD, 49_900L);
		UUID fullyRefunded = api.capturedPayment(session, OK_CARD, 49_900L);
		api.post("/api/v1/payments/" + fullyRefunded + "/refunds", session.bearer(), Map.of());

		MvcTestResult notCaptured = api.post("/api/v1/payments/" + authorizedOnly + "/refunds", session.bearer(),
				Map.of());
		assertThat(notCaptured).hasStatus(409);
		assertThat(notCaptured).bodyJson().extractingPath("$.code").isEqualTo("illegal_transition");
		assertThat(api.post("/api/v1/payments/" + fullyRefunded + "/refunds", session.bearer(), Map.of()))
			.hasStatus(409);
	}

	@Test
	void aRefundTheBankRefusesIsRecordedAsFailedAndThePaymentIsUnchanged() {
		Session session = api.signup();
		UUID id = api.capturedPayment(session, TestCard.REFUND_DECLINED.number(), 49_900L);

		MvcTestResult refund = api.post("/api/v1/payments/" + id + "/refunds", session.bearer(), Map.of());

		assertThat(refund).hasStatus(201);
		assertThat(refund).bodyJson().extractingPath("$.status").isEqualTo("FAILED");
		assertThat(refund).bodyJson().extractingPath("$.failureReason").isEqualTo("refund_declined");
		// Back to CAPTURED (not FAILED: the customer's money was taken and still is).
		assertThat(statusOf(id)).isEqualTo("CAPTURED");
		assertThat(jdbc.queryForObject("select amount_refunded_paise from payments where id = ?", Long.class, id))
			.isZero();
	}

	@Test
	void aZeroOrNegativeRefundAmountIsAValidationError() {
		Session session = api.signup();
		UUID id = api.capturedPayment(session, OK_CARD, 49_900L);

		assertThat(api.post("/api/v1/payments/" + id + "/refunds", session.bearer(), Map.of("amountPaise", 0)))
			.hasStatus(400);
		assertThat(api.post("/api/v1/payments/" + id + "/refunds", session.bearer(), Map.of("amountPaise", -5)))
			.hasStatus(400);
	}

	// ---------- ownership on the write endpoints ----------

	@Test
	void anotherMerchantCannotCaptureVoidOrRefund() {
		Session owner = api.signup();
		Session other = api.signup();
		UUID authorized = api.authorizedPayment(owner, OK_CARD, 49_900L);
		UUID captured = api.capturedPayment(owner, OK_CARD, 49_900L);

		assertThat(api.post("/api/v1/payments/" + authorized + "/capture", other.bearer(), Map.of())).hasStatus(404);
		assertThat(api.post("/api/v1/payments/" + authorized + "/void", other.bearer(), Map.of())).hasStatus(404);
		assertThat(api.post("/api/v1/payments/" + captured + "/refunds", other.bearer(), Map.of())).hasStatus(404);
		assertThat(api.get("/api/v1/payments/" + captured + "/refunds", other.bearer())).hasStatus(404);
		assertThat(api.get("/api/v1/payments/" + captured + "/history", other.bearer())).hasStatus(404);
		assertThat(statusOf(authorized)).isEqualTo("AUTHORIZED");
		assertThat(statusOf(captured)).isEqualTo("CAPTURED");
	}

	@Test
	void anApiKeyCanDriveTheWholeFlow() {
		Session session = api.signup();
		String key = "Bearer " + api.createApiKey(session, "server").get("secret").asString();
		Map<String, Object> body = Map.of("amountPaise", 25_000, "currency", "INR", "card",
				Map.of("number", OK_CARD, "expMonth", 12, "expYear", 2035, "cvv", "123"));

		String id = api.body(api.post("/api/v1/payments", key, body)).get("id").asString();

		assertThat(api.post("/api/v1/payments/" + id + "/capture", key, Map.of())).hasStatusOk();
		assertThat(api.post("/api/v1/payments/" + id + "/refunds", key, Map.of("amountPaise", 5_000))).hasStatus(201);
		assertThat(api.get("/api/v1/payments/" + id, key)).bodyJson()
			.extractingPath("$.status")
			.isEqualTo("PARTIALLY_REFUNDED");
	}

	@Test
	void theTestCardsAreListedPublicly() {
		MvcTestResult cards = api.get("/api/v1/test-cards", null);

		assertThat(cards).hasStatusOk();
		assertThat(cards).bodyJson().extractingPath("$[0].number").isEqualTo(OK_CARD);
		assertThat(cards).bodyJson().extractingPath("$[*].name").asArray().hasSize(TestCard.values().length);
	}

	private String statusOf(UUID paymentId) {
		return jdbc.queryForObject("select status from payments where id = ?", String.class, paymentId);
	}

}
