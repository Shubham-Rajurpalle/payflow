package com.payforge.auth;

import java.util.UUID;

/**
 * "Who is calling", after the credentials have been checked. Controllers receive it
 * with {@code @AuthenticationPrincipal MerchantPrincipal principal} and pass
 * {@code principal.merchantId()} to the service, which uses it in every query. That is
 * how one merchant can never read another merchant's data.
 *
 * @param merchantId the merchant the request acts for
 * @param method how the caller proved it
 * @param apiKeyId the key used, or null for a dashboard login
 */
public record MerchantPrincipal(UUID merchantId, AuthMethod method, UUID apiKeyId) {

	public enum AuthMethod {

		/** A person logged in to the dashboard (JWT access token). */
		DASHBOARD_SESSION,

		/** A merchant's server, using an API key. */
		API_KEY

	}

	public static MerchantPrincipal dashboard(UUID merchantId) {
		return new MerchantPrincipal(merchantId, AuthMethod.DASHBOARD_SESSION, null);
	}

	public static MerchantPrincipal apiKey(UUID merchantId, UUID apiKeyId) {
		return new MerchantPrincipal(merchantId, AuthMethod.API_KEY, apiKeyId);
	}

}
