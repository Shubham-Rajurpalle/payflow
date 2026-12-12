package com.payforge.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.assertj.MvcTestResult;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.payforge.acquirer.AcquirerResult.Approved;
import com.payforge.acquirer.FakeAcquirer;
import com.payforge.acquirer.TestCard;
import com.payforge.support.IntegrationTest;
import com.payforge.support.TestApi;
import com.payforge.support.TestApi.Session;

import tools.jackson.databind.JsonNode;

/**
 * What happens when the bank does not behave. These are the tests behind known
 * issue 8: a timeout is an UNKNOWN outcome, so the payment must stay in a pending
 * state, must not become FAILED, and the request must not be sent a second time.
 */
@IntegrationTest
class PaymentBankFailureTests {

	@Autowired
	TestApi api;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	FakeAcquirer bank;

	@Autowired
	PaymentService payments;

	@Autowired
	PlatformTransactionManager transactionManager;

	// ---------- timeouts: unknown outcome ----------

	@Test
	void anAuthorizationTimeoutLeavesThePaymentProcessing() {
		Session session = api.signup();

		MvcTestResult result = api.createPayment(session, TestCard.AUTHORIZE_TIMEOUT_APPROVED.number(), 49_900L);

		// 202 Accepted: we took the request, the answer is not known yet.
		assertThat(result).hasStatus(202);
		JsonNode payment = api.body(result);
		UUID id = UUID.fromString(payment.get("id").asString());
		assertThat(payment.get("status").asString()).isEqualTo("PROCESSING");
		assertThat(payment.get("awaitingBank").asBoolean()).isTrue();
		assertThat(payment.get("failureReason").isNull()).isTrue();
		assertThat(statusOf(id)).isEqualTo("PROCESSING");
		// Sent to the bank exactly once: no blind retry.
		assertThat(bank.callCount("auth:" + id)).isEqualTo(1);
		// And the bank really did approve it. Marking it FAILED would have been wrong.
		assertThat(bank.status("auth:" + id)).get().isInstanceOf(Approved.class);
	}

	@Test
	void aCaptureTimeoutLeavesThePaymentCapturePending() {
		Session session = api.signup();
		UUID id = api.authorizedPayment(session, TestCard.CAPTURE_TIMEOUT.number(), 49_900L);

		MvcTestResult result = api.post("/api/v1/payments/" + id + "/capture", session.bearer(), Map.of());

		assertThat(result).hasStatus(202);
		assertThat(result).bodyJson().extractingPath("$.status").isEqualTo("CAPTURE_PENDING");
		assertThat(statusOf(id)).isEqualTo("CAPTURE_PENDING");
		assertThat(bank.callCount("capture:" + id)).isEqualTo(1);
		// The customer WAS charged at the bank; our state says "we don't know yet", which is true.
		assertThat(bank.status("capture:" + id)).get().isInstanceOf(Approved.class);
	}

	@Test
	void whileACaptureIsPendingNothingElseCanBeDoneToThePayment() {
		Session session = api.signup();
		UUID id = api.authorizedPayment(session, TestCard.CAPTURE_TIMEOUT.number(), 49_900L);
		api.post("/api/v1/payments/" + id + "/capture", session.bearer(), Map.of());

		// A second capture, a void, a refund: all 409. The pending state protects the
		// payment until the first capture's real outcome is known.
		assertThat(api.post("/api/v1/payments/" + id + "/capture", session.bearer(), Map.of())).hasStatus(409);
		assertThat(api.post("/api/v1/payments/" + id + "/void", session.bearer(), Map.of())).hasStatus(409);
		assertThat(api.post("/api/v1/payments/" + id + "/refunds", session.bearer(), Map.of())).hasStatus(409);
		assertThat(bank.callCount("capture:" + id)).isEqualTo(1);
	}

	@Test
	void aVoidTimeoutLeavesThePaymentVoidPending() {
		Session session = api.signup();
		UUID id = api.authorizedPayment(session, TestCard.VOID_TIMEOUT.number(), 49_900L);

		MvcTestResult result = api.post("/api/v1/payments/" + id + "/void", session.bearer(), Map.of());

		assertThat(result).hasStatus(202);
		assertThat(statusOf(id)).isEqualTo("VOID_PENDING");
		assertThat(bank.callCount("void:" + id)).isEqualTo(1);
	}

	@Test
	void aRefundTimeoutLeavesTheRefundPendingAndThePaymentRefundInitiated() {
		Session session = api.signup();
		UUID id = api.capturedPayment(session, TestCard.REFUND_TIMEOUT.number(), 49_900L);

		MvcTestResult result = api.post("/api/v1/payments/" + id + "/refunds", session.bearer(),
				Map.of("amountPaise", 10_000));

		assertThat(result).hasStatus(202);
		JsonNode refund = api.body(result);
		assertThat(refund.get("status").asString()).isEqualTo("PENDING");
		assertThat(statusOf(id)).isEqualTo("REFUND_INITIATED");
		// Not counted as refunded until the bank confirms it.
		assertThat(jdbc.queryForObject("select amount_refunded_paise from payments where id = ?", Long.class, id))
			.isZero();
		assertThat(bank.callCount("refund:" + refund.get("id").asString())).isEqualTo(1);
		// A second refund cannot start while the first is unresolved.
		assertThat(api.post("/api/v1/payments/" + id + "/refunds", session.bearer(), Map.of())).hasStatus(409);
	}

	// ---------- the bank said no ----------

	@Test
	void aCaptureTheBankRefusesIs422AndThePaymentIsAuthorizedAgain() {
		Session session = api.signup();
		UUID id = api.authorizedPayment(session, TestCard.CAPTURE_DECLINED.number(), 49_900L);

		MvcTestResult result = api.post("/api/v1/payments/" + id + "/capture", session.bearer(), Map.of());

		assertThat(result).hasStatus(422);
		assertThat(result).bodyJson().extractingPath("$.code").isEqualTo("capture_declined");
		assertThat(statusOf(id)).isEqualTo("AUTHORIZED");
		// The refusal is in the history, with the bank's reason.
		assertThat(jdbc.queryForList(
				"select to_status || ':' || coalesce(reason, '') from payment_status_history where payment_id = ? order by id",
				String.class, id))
			.endsWith("CAPTURE_PENDING:", "AUTHORIZED:capture_declined");
		// It can still be voided.
		assertThat(api.post("/api/v1/payments/" + id + "/void", session.bearer(), Map.of())).hasStatusOk();
	}

	// ---------- the bank could not be reached: certain that nothing happened ----------

	@Test
	void anUnreachableBankDuringAuthorizeFailsThePayment() {
		Session session = api.signup();

		MvcTestResult result = api.createPayment(session, TestCard.BANK_UNAVAILABLE.number(), 49_900L);

		// Unlike a timeout, here we KNOW the bank did nothing, so FAILED is the truth.
		assertThat(result).hasStatus(201);
		assertThat(result).bodyJson().extractingPath("$.status").isEqualTo("FAILED");
		assertThat(result).bodyJson().extractingPath("$.failureReason").isEqualTo("acquirer_unavailable");
	}

	@Test
	void anUnreachableBankDuringCaptureIs503AndThePaymentIsAuthorizedAgain() {
		Session session = api.signup();
		UUID id = api.authorizedPayment(session, TestCard.APPROVED.number(), 49_900L);
		bank.setFailureRate(1.0);
		try {
			MvcTestResult result = api.post("/api/v1/payments/" + id + "/capture", session.bearer(), Map.of());

			assertThat(result).hasStatus(503);
			assertThat(result).hasHeader("Retry-After", "5");
			assertThat(result).bodyJson().extractingPath("$.code").isEqualTo("acquirer_unavailable");
			assertThat(statusOf(id)).isEqualTo("AUTHORIZED");
		}
		finally {
			// The bank is one shared bean for all tests: always put it back.
			bank.setFailureRate(0);
		}

		// Safe to try again, and now it works.
		assertThat(api.post("/api/v1/payments/" + id + "/capture", session.bearer(), Map.of())).hasStatusOk();
	}

	@Test
	void anUnreachableBankDuringRefundFailsTheRefundAndKeepsThePaymentCaptured() {
		Session session = api.signup();
		UUID id = api.capturedPayment(session, TestCard.APPROVED.number(), 49_900L);
		bank.setFailureRate(1.0);
		try {
			assertThat(api.post("/api/v1/payments/" + id + "/refunds", session.bearer(), Map.of())).hasStatus(503);
		}
		finally {
			bank.setFailureRate(0);
		}

		assertThat(statusOf(id)).isEqualTo("CAPTURED");
		assertThat(jdbc.queryForObject("select status from refunds where payment_id = ?", String.class, id))
			.isEqualTo("FAILED");
	}

	// ---------- the rule itself ----------

	@Test
	void theBankIsNeverCalledInsideADatabaseTransaction() {
		Session session = api.signup();
		UUID id = api.authorizedPayment(session, TestCard.APPROVED.number(), 49_900L);
		TransactionTemplate tx = new TransactionTemplate(transactionManager);

		// Simulate the mistake: someone wraps the whole capture in one transaction.
		assertThatThrownBy(() -> tx.executeWithoutResult(status -> payments.capture(session.merchantId(), id)))
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("never be called inside a database transaction");

		// The guard fired before the bank was contacted, and the transaction rolled back.
		assertThat(bank.callCount("capture:" + id)).isZero();
		assertThat(statusOf(id)).isEqualTo("AUTHORIZED");
	}

	private String statusOf(UUID paymentId) {
		return jdbc.queryForObject("select status from payments where id = ?", String.class, paymentId);
	}

}
