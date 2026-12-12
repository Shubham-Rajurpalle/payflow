package com.payforge.common.error;

/**
 * The caller is sending requests faster than its plan allows. Maps to HTTP 429 with a
 * Retry-After header (not 422 or 403: 429 is the status clients and proxies understand as "slow down").
 */
public class RateLimitedException extends DomainException {

	private final long retryAfterSeconds;

	public RateLimitedException(long retryAfterSeconds) {
		super("rate_limited", "Too many requests. Retry after " + retryAfterSeconds + " second(s).");
		this.retryAfterSeconds = retryAfterSeconds;
	}

	public long getRetryAfterSeconds() {
		return retryAfterSeconds;
	}

}
