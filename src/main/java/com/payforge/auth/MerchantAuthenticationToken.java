package com.payforge.auth;

import java.util.List;

import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

/**
 * Spring Security's record of an authenticated request: it wraps our MerchantPrincipal
 * and lists what the caller may do. It is stored in the SecurityContext for the length
 * of one request only (the API is stateless).
 */
class MerchantAuthenticationToken extends AbstractAuthenticationToken {

	static final String ROLE_MERCHANT = "ROLE_MERCHANT";

	/** Only for people logged in to the dashboard. Guards the endpoints that manage API keys. */
	static final String ROLE_DASHBOARD = "ROLE_DASHBOARD";

	private final MerchantPrincipal principal;

	MerchantAuthenticationToken(MerchantPrincipal principal) {
		super(authoritiesFor(principal));
		this.principal = principal;
		setAuthenticated(true);
	}

	private static List<GrantedAuthority> authoritiesFor(MerchantPrincipal principal) {
		// An API key gets fewer rights than a login. If a key leaks from a merchant's
		// server, the thief can call the payments API but cannot mint more keys.
		return principal.method() == MerchantPrincipal.AuthMethod.DASHBOARD_SESSION
				? List.of(new SimpleGrantedAuthority(ROLE_MERCHANT), new SimpleGrantedAuthority(ROLE_DASHBOARD))
				: List.of(new SimpleGrantedAuthority(ROLE_MERCHANT));
	}

	@Override
	public MerchantPrincipal getPrincipal() {
		return principal;
	}

	/** The token or key itself is not kept after it has been checked. */
	@Override
	public Object getCredentials() {
		return null;
	}

}
