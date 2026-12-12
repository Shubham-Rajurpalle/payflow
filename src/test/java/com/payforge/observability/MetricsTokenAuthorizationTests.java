package com.payforge.observability;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.web.access.intercept.RequestAuthorizationContext;

class MetricsTokenAuthorizationTests {

	private boolean allowed(String configured, String sent) {
		MockHttpServletRequest request = new MockHttpServletRequest();
		if (sent != null) {
			request.addHeader("X-Metrics-Token", sent);
		}
		return new MetricsTokenAuthorization(new MetricsProperties(configured, false))
			.authorize(() -> null, new RequestAuthorizationContext(request))
			.isGranted();
	}

	@Test
	void theMatchingTokenIsAllowed() {
		assertThat(allowed("s3cret-scrape-token", "s3cret-scrape-token")).isTrue();
	}

	@Test
	void aDifferentOrMissingTokenIsDenied() {
		assertThat(allowed("s3cret-scrape-token", "s3cret-scrape-tokeN")).isFalse();
		assertThat(allowed("s3cret-scrape-token", "short")).isFalse();
		assertThat(allowed("s3cret-scrape-token", null)).isFalse();
	}

	@Test
	void anUnsetTokenDeniesEveryoneEvenAnEmptyHeader() {
		assertThat(allowed("", "")).isFalse();
		assertThat(allowed("   ", "   ")).isFalse();
		assertThat(allowed(null, "anything")).isFalse();
	}

}
