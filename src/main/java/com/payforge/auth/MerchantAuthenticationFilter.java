package com.payforge.auth;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Optional;

import org.springframework.http.HttpHeaders;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.web.filter.OncePerRequestFilter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * Reads the Authorization header and works out who is calling. Three forms are accepted:
 *
 * <pre>
 * Authorization: Bearer eyJhbGciOi...        a dashboard access token (JWT)
 * Authorization: Bearer sk_live_...          an API-key secret
 * Authorization: Basic base64(pk_live_...:sk_live_...)   the same key, as HTTP Basic
 *                                            (what `curl -u pk:sk` sends)
 * </pre>
 *
 * It only establishes identity. Whether that identity may call the endpoint is decided
 * afterwards by the authorizeHttpRequests rules in SecurityConfig.
 *
 * Not a @Component: Spring Boot registers every Filter bean with the servlet container
 * as well, so it would run twice (once there, once inside the security chain).
 * SecurityConfig creates it with "new" and adds it to the chain only.
 */
class MerchantAuthenticationFilter extends OncePerRequestFilter {

	private static final String BEARER = "Bearer ";

	private static final String BASIC = "Basic ";

	private final JwtService jwt;

	private final ApiKeyService apiKeys;

	private final AuthenticationEntryPoint entryPoint;

	MerchantAuthenticationFilter(JwtService jwt, ApiKeyService apiKeys, AuthenticationEntryPoint entryPoint) {
		this.jwt = jwt;
		this.apiKeys = apiKeys;
		this.entryPoint = entryPoint;
	}

	/** Login, signup, refresh and logout take their credentials in the body; a stale header must not block them. */
	@Override
	protected boolean shouldNotFilter(HttpServletRequest request) {
		return request.getRequestURI().startsWith(request.getContextPath() + "/api/v1/auth/");
	}

	@Override
	protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
			throws ServletException, IOException {
		String header = request.getHeader(HttpHeaders.AUTHORIZATION);
		if (header == null || header.isBlank()) {
			// No credentials at all. Carry on as anonymous: public endpoints still work, and
			// for the rest the authorization rules answer 401.
			chain.doFilter(request, response);
			return;
		}

		Optional<MerchantPrincipal> principal = resolve(header.trim());
		if (principal.isEmpty()) {
			// Credentials were sent and they are wrong. Stop here with 401, even for a public
			// endpoint: a client with a broken token should find out, not silently become anonymous.
			SecurityContextHolder.clearContext();
			entryPoint.commence(request, response, new BadCredentialsException("Invalid credentials"));
			return;
		}

		// Tell the rest of the request who the caller is. The SecurityContext is per thread
		// and Spring Security clears it when the request ends; nothing is kept in a session.
		SecurityContext context = SecurityContextHolder.createEmptyContext();
		context.setAuthentication(new MerchantAuthenticationToken(principal.get()));
		SecurityContextHolder.setContext(context);
		chain.doFilter(request, response);
	}

	private Optional<MerchantPrincipal> resolve(String header) {
		if (hasScheme(header, BEARER)) {
			String token = header.substring(BEARER.length()).trim();
			// The prefix tells the two kinds of bearer token apart without trying both.
			if (token.startsWith(ApiKeyService.SECRET_PREFIX)) {
				return apiKeys.authenticate(token, null);
			}
			return jwt.verify(token).map(MerchantPrincipal::dashboard);
		}
		if (hasScheme(header, BASIC)) {
			return resolveBasic(header.substring(BASIC.length()).trim());
		}
		return Optional.empty();
	}

	private Optional<MerchantPrincipal> resolveBasic(String encoded) {
		String decoded;
		try {
			decoded = new String(Base64.getDecoder().decode(encoded), StandardCharsets.UTF_8);
		}
		catch (IllegalArgumentException ex) {
			return Optional.empty();
		}
		int colon = decoded.indexOf(':');
		if (colon < 0) {
			return Optional.empty();
		}
		String username = decoded.substring(0, colon);
		String password = decoded.substring(colon + 1);
		// "pk:sk" (key id as user name), or Stripe's habit "sk:" (secret as user name, empty password).
		if (password.isEmpty()) {
			return username.startsWith(ApiKeyService.SECRET_PREFIX) ? apiKeys.authenticate(username, null)
					: Optional.empty();
		}
		return password.startsWith(ApiKeyService.SECRET_PREFIX) ? apiKeys.authenticate(password, username)
				: Optional.empty();
	}

	// Scheme names are case-insensitive (RFC 9110): "bearer x" is as valid as "Bearer x".
	private static boolean hasScheme(String header, String scheme) {
		return header.regionMatches(true, 0, scheme, 0, scheme.length());
	}

}
