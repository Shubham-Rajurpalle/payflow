package com.payforge.ratelimit;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerExceptionResolver;

/**
 * Builds the filter for SecurityConfig, which sits in another package and cannot see the package-private PlanLookup.
 */
@Component
public class RateLimitFilterFactory {

	private final RateLimiter limiter;

	private final RateLimitProperties properties;

	private final PlanLookup plans;

	private final HandlerExceptionResolver resolver;

	RateLimitFilterFactory(RateLimiter limiter, RateLimitProperties properties, PlanLookup plans,
			@Qualifier("handlerExceptionResolver") HandlerExceptionResolver resolver) {
		this.limiter = limiter;
		this.properties = properties;
		this.plans = plans;
		this.resolver = resolver;
	}

	public RateLimitFilter create() {
		return new RateLimitFilter(limiter, properties, plans, resolver);
	}

}
