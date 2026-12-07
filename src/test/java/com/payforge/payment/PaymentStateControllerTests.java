package com.payforge.payment;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.assertj.MockMvcTester;

import com.payforge.support.IntegrationTest;

@IntegrationTest
class PaymentStateControllerTests {

	@Autowired
	MockMvcTester mvc;

	@Test
	void theStateMachineIsPublishedWithoutAuthentication() {
		var result = mvc.get().uri("/api/v1/payment-states");

		assertThat(result).hasStatusOk();
		assertThat(result).bodyJson().extractingPath("$.length()").isEqualTo(PaymentStatus.values().length);
		// JSONPath filter: "the element whose status is CAPTURED".
		assertThat(result).bodyJson()
			.extractingPath("$[?(@.status == 'CAPTURED')].next[*]")
			.asArray()
			.containsExactlyInAnyOrder("REFUND_INITIATED", "SETTLED", "DISPUTED");
		assertThat(result).bodyJson()
			.extractingPath("$[?(@.status == 'CAPTURED')].terminal")
			.asArray()
			.containsExactly(false);
		assertThat(result).bodyJson()
			.extractingPath("$[?(@.status == 'VOIDED')].terminal")
			.asArray()
			.containsExactly(true);
	}

}
