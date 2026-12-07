package com.payforge.auth;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.HttpStatusEntryPoint;

/**
 * Phase 0 security: everything is locked except a short public allow-list.
 * Phase 2 adds the JWT and API-key filters to this same chain.
 */
@Configuration
public class SecurityConfig {

	@Bean
	SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
		return http
			// CSRF attacks ride on cookies the browser attaches automatically. This API
			// never authenticates with cookies (it will use Authorization headers, which a
			// browser does not attach by itself), so there is nothing for CSRF to abuse.
			.csrf(AbstractHttpConfigurer::disable)
			// No HttpSession: every request must carry its own credentials. This is what
			// lets us run several instances behind a load balancer with no shared session store.
			.sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
			.httpBasic(AbstractHttpConfigurer::disable)
			.formLogin(AbstractHttpConfigurer::disable)
			.authorizeHttpRequests(auth -> auth
				// Rules are checked top to bottom; the first match wins.
				.requestMatchers("/actuator/health", "/actuator/health/**", "/actuator/info").permitAll()
				.requestMatchers(HttpMethod.GET, "/api/v1/meta", "/api/v1/payment-states").permitAll()
				.requestMatchers("/swagger-ui", "/swagger-ui/**", "/v3/api-docs", "/v3/api-docs/**").permitAll()
				// Deny by default: a new endpoint is private unless someone opens it above.
				.anyRequest().authenticated())
			// Without this an anonymous request gets 403. 401 is the correct answer for
			// "you did not prove who you are"; 403 means "I know who you are and it's a no".
			.exceptionHandling(ex -> ex.authenticationEntryPoint(new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED)))
			.build();
	}

	/**
	 * Without any {@code UserDetailsService} bean, Spring Boot creates an in-memory
	 * user called "user" and prints a random password in the log. We do not want a
	 * surprise account, so this placeholder knows no users at all. Phase 2 replaces
	 * it with real merchant logins.
	 */
	@Bean
	UserDetailsService userDetailsService() {
		return username -> {
			throw new UsernameNotFoundException("Password login is not available yet");
		};
	}

}
