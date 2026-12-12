package com.payforge.observability;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;

import com.payforge.acquirer.TestCard;
import com.payforge.support.IntegrationTest;
import com.payforge.support.TestApi;
import com.payforge.support.TestApi.Session;

import tools.jackson.databind.JsonNode;

/** Phase 13 acceptance: /actuator/prometheus shows the custom metrics, and the trace id reaches the caller. */
@IntegrationTest
class ObservabilityTests {

	private static final String TOKEN = "test-metrics-token";

	@Autowired
	MockMvcTester mvc;

	@Autowired
	TestApi api;

	private MvcTestResult scrape(String token) {
		var request = mvc.get().uri("/actuator/prometheus");
		if (token != null) {
			request = request.header("X-Metrics-Token", token);
		}
		return request.exchange();
	}

	private String metrics() throws Exception {
		MvcTestResult result = scrape(TOKEN);
		assertThat(result).hasStatusOk();
		return result.getResponse().getContentAsString();
	}

	// ---------- who may read the metrics ----------

	@Test
	void metricsAreClosedWithoutTheTokenAndWithAWrongOne() {
		assertThat(scrape(null).getResponse().getStatus()).isIn(401, 403);
		assertThat(scrape("wrong-token").getResponse().getStatus()).isIn(401, 403);
		assertThat(scrape("").getResponse().getStatus()).isIn(401, 403);
	}

	@Test
	void aMerchantLoginDoesNotOpenTheMetrics() {
		Session s = api.signup();

		assertThat(mvc.get().uri("/actuator/prometheus").header("Authorization", s.bearer()).exchange().getResponse().getStatus())
			.isIn(401, 403);
	}

	@Test
	void metricsAreServedAsPrometheusTextWithTheCorrectToken() throws Exception {
		MvcTestResult result = scrape(TOKEN);

		assertThat(result).hasStatusOk();
		assertThat(result.getResponse().getContentType()).startsWith("text/plain");
		assertThat(result.getResponse().getContentAsString()).contains("# HELP").contains("jvm_memory_used_bytes");
	}

	// ---------- the custom metrics ----------

	@Test
	void theBusinessAndOperationalMetricsAreThere() throws Exception {
		Session s = api.signup();
		api.capturedPayment(s, TestCard.APPROVED.number(), 100_000);

		String body = metrics();

		assertThat(body).contains("payments_initiated_total{").contains("status=\"AUTHORIZED\"");
		assertThat(body).contains("payments_capture_duration_seconds_bucket{").contains("outcome=\"captured\"");
		assertThat(body).contains("payments_capture_duration_seconds_count{");
		assertThat(body).contains("outbox_lag_seconds").contains("outbox_events_pending");
		assertThat(body).contains("acquirer_circuit_state");
		assertThat(body).contains("acquirer_circuit_failure_rate").contains("acquirer_calls_refused_total");
		// The three webhook results exist from start-up, at 0, so a graph has a line before the first delivery.
		assertThat(body).contains("webhook_deliveries_total{").contains("result=\"delivered\"").contains("result=\"retry\"")
			.contains("result=\"failed\"");
		assertThat(body).contains("http_server_requests_seconds_count");
	}

	@Test
	void theCircuitIsClosedInTheTests() throws Exception {
		String line = metrics().lines().filter(l -> l.startsWith("acquirer_circuit_state")).findFirst().orElseThrow();

		assertThat(line).endsWith(" 0.0");
	}

	@Test
	void aCreatedPaymentIncreasesTheCounterOfItsStatus() throws Exception {
		Session s = api.signup();
		double before = counter(metrics(), "payments_initiated_total", "FAILED");

		api.createPayment(s, TestCard.INSUFFICIENT_FUNDS.number(), 50_000);

		assertThat(counter(metrics(), "payments_initiated_total", "FAILED")).isEqualTo(before + 1);
	}

	@Test
	void noIdentifierAndNoCardNumberEverBecomesALabel() throws Exception {
		Session s = api.signup();
		UUID payment = api.capturedPayment(s, TestCard.APPROVED.number(), 100_000);
		api.get("/api/v1/payments/" + payment, s.bearer());

		String body = metrics();

		// Per-payment ids in a label would create one time series per payment: the classic way to kill a metrics system.
		assertThat(body).doesNotContain(payment.toString()).doesNotContain(s.merchantId().toString())
			.doesNotContain(s.email()).doesNotContain(TestCard.APPROVED.number());
		assertThat(body).contains("uri=\"/api/v1/payments/{id}\"");
	}

	private static double counter(String body, String name, String status) {
		return body.lines()
			.filter(l -> l.startsWith(name + "{") && l.contains("status=\"" + status + "\""))
			.mapToDouble(l -> Double.parseDouble(l.substring(l.lastIndexOf(' ') + 1)))
			.sum();
	}

	// ---------- the dashboard digest ----------

	@Test
	void theDigestNeedsALoginAndShowsTheNumbers() {
		assertThat(api.get("/api/v1/ops/metrics", null)).hasStatus(401);
		Session s = api.signup();
		api.capturedPayment(s, TestCard.APPROVED.number(), 100_000);

		JsonNode digest = api.body(api.get("/api/v1/ops/metrics", s.bearer()));

		assertThat(digest.get("paymentsCreated").get("AUTHORIZED").asDouble()).isGreaterThanOrEqualTo(1);
		assertThat(digest.get("captureLatency").get("count").asLong()).isGreaterThanOrEqualTo(1);
		assertThat(digest.get("circuit").asString()).isEqualTo("CLOSED");
		assertThat(digest.has("webhookDeliveries")).isTrue();
		assertThat(digest.has("outboxLagSeconds")).isTrue();
	}

	// ---------- tracing ----------

	@Test
	void everyResponseNamesItsTraceAndALoggingCallerKeepsItsOwnTraceId() {
		MvcTestResult plain = mvc.get().uri("/api/v1/meta").exchange();
		assertThat(plain.getResponse().getHeader("X-Trace-Id")).matches("[0-9a-f]{16,32}");

		String callerTrace = "4bf92f3577b34da6a3ce929d0e0e4736";
		MvcTestResult continued = mvc.get().uri("/api/v1/meta")
			.header("traceparent", "00-" + callerTrace + "-00f067aa0ba902b7-01").exchange();

		assertThat(continued.getResponse().getHeader("X-Trace-Id")).isEqualTo(callerTrace);
	}

	@Test
	void anErrorResponseAlsoCarriesTheTraceId() {
		MvcTestResult missing = mvc.get().uri("/api/v1/payments/" + UUID.randomUUID()).exchange();

		assertThat(missing.getResponse().getStatus()).isEqualTo(401);
		assertThat(missing.getResponse().getHeader("X-Trace-Id")).isNotBlank();
	}

}
