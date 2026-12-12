package com.payforge.acquirer;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;

/**
 * Puts the protection in front of whatever bank client exists. {@code @Primary} means "when someone
 * asks for an AcquirerClient, give them this one": PaymentService is never aware of the wrapping.
 */
@Configuration
class ResilienceConfig {

	@Bean
	@Primary
	ResilientAcquirerClient resilientAcquirer(@Qualifier("fakeAcquirer") AcquirerClient bank,
			ResilienceProperties properties) {
		return new ResilientAcquirerClient(bank, properties);
	}

}
