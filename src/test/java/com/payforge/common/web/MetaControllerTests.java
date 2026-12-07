package com.payforge.common.web;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.assertj.MockMvcTester;

import com.payforge.support.IntegrationTest;

@IntegrationTest
class MetaControllerTests {

	@Autowired
	MockMvcTester mvc;

	@Test
	void metaIsPublicAndDescribesTheApp() {
		var result = mvc.get().uri("/api/v1/meta");

		assertThat(result).hasStatusOk();
		assertThat(result).bodyJson().extractingPath("$.name").isEqualTo("payforge");
		assertThat(result).bodyJson().extractingPath("$.activeProfiles[0]").isEqualTo("test");
		assertThat(result).bodyJson().hasPath("$.version").hasPath("$.serverTime");
	}

	@Test
	void anythingNotOnTheAllowListNeedsAuthentication() {
		// Deny by default: this path does not even exist, and the caller still gets
		// 401 rather than 404, so anonymous users cannot map the API.
		assertThat(mvc.get().uri("/api/v1/payments")).hasStatus(401);
	}

	@Test
	void actuatorEndpointsThatAreNotAllowListedAreNotReachable() {
		assertThat(mvc.get().uri("/actuator/env")).hasStatus(401);
	}

}
