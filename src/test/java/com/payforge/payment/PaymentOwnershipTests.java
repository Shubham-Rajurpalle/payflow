package com.payforge.payment;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.assertj.MvcTestResult;

import com.payforge.merchant.MerchantRepository;
import com.payforge.support.IntegrationTest;
import com.payforge.support.TestApi;
import com.payforge.support.TestApi.Session;

/**
 * The most important access rule of a multi-tenant API: merchant B can never read
 * merchant A's payment, even with a perfectly valid login and the exact id.
 */
@IntegrationTest
class PaymentOwnershipTests {

	@Autowired
	TestApi api;

	@Autowired
	MerchantRepository merchants;

	@Autowired
	PaymentRepository payments;

	@Test
	void theOwnerCanReadThePayment() {
		Session owner = api.signup();
		UUID paymentId = paymentOf(owner);

		MvcTestResult result = api.get("/api/v1/payments/" + paymentId, owner.bearer());

		assertThat(result).hasStatusOk();
		assertThat(result).bodyJson().extractingPath("$.id").isEqualTo(paymentId.toString());
		assertThat(result).bodyJson().extractingPath("$.amountPaise").isEqualTo(49_900);
		assertThat(result).bodyJson().extractingPath("$.currency").isEqualTo("INR");
		assertThat(result).bodyJson().extractingPath("$.status").isEqualTo("INITIATED");
		// The DTO is a chosen list of fields; internals such as the lock version stay inside.
		assertThat(result).bodyJson().doesNotHavePath("$.version");
		assertThat(result).bodyJson().doesNotHavePath("$.merchant");
	}

	@Test
	void anotherMerchantGets404ForTheSamePayment() {
		Session owner = api.signup();
		Session other = api.signup();
		UUID paymentId = paymentOf(owner);

		MvcTestResult result = api.get("/api/v1/payments/" + paymentId, other.bearer());

		assertThat(result).hasStatus(404);
		assertThat(result).hasContentType("application/problem+json");
		assertThat(result).bodyJson().extractingPath("$.code").isEqualTo("not_found");
	}

	@Test
	void aForeignPaymentAndAMissingPaymentLookExactlyTheSame() throws Exception {
		Session owner = api.signup();
		Session other = api.signup();

		String foreign = api.get("/api/v1/payments/" + paymentOf(owner), other.bearer())
			.getResponse()
			.getContentAsString();
		String missing = api.get("/api/v1/payments/" + UUID.randomUUID(), other.bearer())
			.getResponse()
			.getContentAsString();

		// If the two differed, the difference itself would confirm that an id exists.
		assertThat(foreign).isEqualTo(missing);
	}

	@Test
	void ownershipHoldsForApiKeysToo() {
		Session owner = api.signup();
		Session other = api.signup();
		UUID paymentId = paymentOf(owner);
		String ownersKey = "Bearer " + api.createApiKey(owner, "server").get("secret").asString();
		String othersKey = "Bearer " + api.createApiKey(other, "server").get("secret").asString();

		assertThat(api.get("/api/v1/payments/" + paymentId, ownersKey)).hasStatusOk();
		assertThat(api.get("/api/v1/payments/" + paymentId, othersKey)).hasStatus(404);
	}

	@Test
	void withoutCredentialsThePaymentIs401NotARevealing404() {
		Session owner = api.signup();

		assertThat(api.get("/api/v1/payments/" + paymentOf(owner), null)).hasStatus(401);
	}

	// There is no "create payment" endpoint until Phase 3, so the row is written directly.
	private UUID paymentOf(Session session) {
		return payments
			.save(new Payment(merchants.getReferenceById(session.merchantId()), 49_900L, "INR", "Order #1001"))
			.getId();
	}

}
