package com.payforge.auth;

import java.time.Duration;
import java.util.List;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;

import com.payforge.observability.MetricsTokenAuthorization;
import com.payforge.ratelimit.RateLimitFilterFactory;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

/**
 * Who may call what. One filter chain for the whole API:
 *
 * <pre>
 * request -> CORS -> MerchantAuthenticationFilter (who are you?)
 *         -> RateLimitFilter (how fast may you go?)
 *         -> authorization rules below (may you?) -> controller
 * </pre>
 */
@Configuration
public class SecurityConfig {

	@Bean
	SecurityFilterChain securityFilterChain(HttpSecurity http, JwtService jwt, ApiKeyService apiKeys,
			ProblemDetailSecurityHandlers problemHandlers, RateLimitFilterFactory rateLimit,
			MetricsTokenAuthorization metricsAccess) throws Exception {
		MerchantAuthenticationFilter authentication = new MerchantAuthenticationFilter(jwt, apiKeys, problemHandlers);
		return http
			// CSRF attacks ride on cookies the browser attaches automatically. This API
			// never authenticates with cookies: credentials travel in the Authorization
			// header, which a browser does not add by itself, so there is nothing for CSRF to abuse.
			.csrf(AbstractHttpConfigurer::disable)
			// Uses the corsConfigurationSource bean below. Must run before authentication:
			// the browser's "preflight" OPTIONS request carries no credentials.
			.cors(Customizer.withDefaults())
			// No HttpSession: every request must carry its own credentials. This is what
			// lets us run several instances behind a load balancer with no shared session store.
			.sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
			.httpBasic(AbstractHttpConfigurer::disable)
			.formLogin(AbstractHttpConfigurer::disable)
			.authorizeHttpRequests(auth -> auth
				// A live stream ends with an ASYNC dispatch that carries no credentials of its own; it is the tail of a
				// request that was already authorized, so letting it through opens nothing.
				.dispatcherTypeMatchers(jakarta.servlet.DispatcherType.ASYNC).permitAll()
				// Rules are checked top to bottom; the first match wins.
				.requestMatchers("/actuator/health", "/actuator/health/**", "/actuator/info").permitAll()
				// Metrics describe the whole system: only a scraper that knows the token may read them.
				.requestMatchers("/actuator/prometheus").access(metricsAccess)
				.requestMatchers(HttpMethod.GET, "/api/v1/meta", "/api/v1/payment-states", "/api/v1/test-cards")
				.permitAll()
				.requestMatchers("/swagger-ui", "/swagger-ui/**", "/v3/api-docs", "/v3/api-docs/**").permitAll()
				// The dashboard (static files) when it is served by this application. Public by nature: it is code,
				// no data. Its pages use #-routes, so there is no other path to open.
				.requestMatchers(HttpMethod.GET, "/", "/index.html", "/assets/**", "/favicon.svg").permitAll()
				// The cardholder's 3-D Secure page: the customer has no merchant credentials; the 128-bit token in the
				// URL is their credential.
				.requestMatchers(HttpMethod.GET, "/api/v1/3ds/*").permitAll()
				.requestMatchers(HttpMethod.POST, "/api/v1/3ds/*/complete").permitAll()
				// You cannot be asked for a token in order to get your first token.
				.requestMatchers(HttpMethod.POST, "/api/v1/auth/signup", "/api/v1/auth/login",
						"/api/v1/auth/refresh", "/api/v1/auth/logout").permitAll()
				// Managing API keys needs a person logged in to the dashboard. hasRole("DASHBOARD")
				// looks for the authority "ROLE_DASHBOARD", which only a JWT login receives.
				.requestMatchers("/api/v1/api-keys", "/api/v1/api-keys/**").hasRole("DASHBOARD")
				// Deny by default: a new endpoint is private unless someone opens it above.
				.anyRequest().authenticated())
			// 401 = "you did not prove who you are"; 403 = "I know who you are and it's a no".
			// Both are written as ProblemDetail JSON by the same class as every other error.
			.exceptionHandling(ex -> ex.authenticationEntryPoint(problemHandlers).accessDeniedHandler(problemHandlers))
			// Our filter has to run before the authorization check. This Spring filter is just
			// a well-known landmark in the chain to place it by.
			.addFilterBefore(authentication, UsernamePasswordAuthenticationFilter.class)
			// Right after we know WHO is calling, before any work is done for them.
			.addFilterAfter(rateLimit.create(), MerchantAuthenticationFilter.class)
			.build();
	}

	/**
	 * BCrypt: deliberately slow, and each hash embeds its own random salt, so two
	 * merchants with the same password get different hashes and a precomputed table of
	 * hashes is useless. The work factor is configurable (low in tests).
	 */
	@Bean
	PasswordEncoder passwordEncoder(SecurityProperties properties) {
		return new BCryptPasswordEncoder(properties.bcryptStrength());
	}

	/**
	 * CORS is the BROWSER's rule: JavaScript loaded from origin A may call origin B only
	 * if B says so. It does not protect the API from curl or from a server (they ignore
	 * it); it protects a logged-in user from scripts on other websites. We list exactly
	 * the dashboard's origin. "*" would let any site's script call us.
	 */
	@Bean
	CorsConfigurationSource corsConfigurationSource(SecurityProperties properties) {
		CorsConfiguration cors = new CorsConfiguration();
		cors.setAllowedOrigins(properties.allowedOrigins());
		cors.setAllowedMethods(List.of("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS"));
		cors.setAllowedHeaders(List.of(HttpHeaders.AUTHORIZATION, HttpHeaders.CONTENT_TYPE, "Idempotency-Key"));
		// Response headers the browser may show to JavaScript (most are hidden by default).
		cors.setExposedHeaders(List.of(HttpHeaders.RETRY_AFTER, HttpHeaders.LOCATION, "RateLimit-Limit", "RateLimit-Remaining",
				"RateLimit-Reset", "Idempotent-Replayed"));
		// We use no cookies, so the browser never needs to send "credentials" in the CORS sense.
		cors.setAllowCredentials(false);
		// The browser may cache the preflight answer for an hour instead of asking before every call.
		cors.setMaxAge(Duration.ofHours(1));

		UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
		source.registerCorsConfiguration("/api/**", cors);
		return source;
	}

	/**
	 * Without any {@code UserDetailsService} bean, Spring Boot creates an in-memory user
	 * called "user" and prints a random password in the log. We do not want a surprise
	 * account. Logins here go through AuthService, not through Spring's username/password
	 * machinery, so this one knows no users at all.
	 */
	@Bean
	UserDetailsService userDetailsService() {
		return username -> {
			throw new UsernameNotFoundException("Not used: see AuthService");
		};
	}

}
