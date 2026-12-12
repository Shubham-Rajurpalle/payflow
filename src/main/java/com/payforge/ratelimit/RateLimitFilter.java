package com.payforge.ratelimit;

import java.io.IOException;

import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.HandlerExceptionResolver;

import com.payforge.auth.MerchantPrincipal;
import com.payforge.common.error.DomainException;
import com.payforge.common.error.RateLimitedException;
import com.payforge.ratelimit.RateLimitProperties.Limit;
import com.payforge.ratelimit.RateLimiter.Decision;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * Applies the limits, right after the caller has been identified.
 *
 * <ul>
 * <li><b>/api/v1/auth/**:</b> nobody is logged in yet, so the only identity is the client's IP address.
 * One small bucket per IP stops password guessing and signup floods.</li>
 * <li><b>every other /api/v1 call:</b> one bucket per API key (or per merchant for a dashboard login), sized by the merchant's plan.</li>
 * <li>Health, docs and static paths are not limited.</li>
 * </ul>
 *
 * Every limited response carries the standard-draft headers: RateLimit-Limit, RateLimit-Remaining,
 * RateLimit-Reset (seconds until the bucket is full); a 429 adds Retry-After.
 *
 * Not a Spring @Component: SecurityConfig puts it at an exact place in the security chain, and a
 * @Component filter would also be registered a second time by the servlet container.
 */
public class RateLimitFilter extends OncePerRequestFilter {

	private final RateLimiter limiter;

	private final RateLimitProperties properties;

	private final PlanLookup plans;

	private final HandlerExceptionResolver resolver;

	public RateLimitFilter(RateLimiter limiter, RateLimitProperties properties, PlanLookup plans,
			HandlerExceptionResolver resolver) {
		this.limiter = limiter;
		this.properties = properties;
		this.plans = plans;
		this.resolver = resolver;
	}

	@Override
	protected boolean shouldNotFilter(HttpServletRequest request) {
		String path = request.getRequestURI();
		return !path.startsWith("/api/v1/") || "OPTIONS".equals(request.getMethod());
	}

	@Override
	protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
			throws ServletException, IOException {
		String path = request.getRequestURI();
		Decision decision;
		try {
			if (path.startsWith("/api/v1/auth/")) {
				Limit limit = properties.authPerIp();
				decision = limiter.check("rl:ip:auth:" + request.getRemoteAddr(), limit.capacity(),
						limit.refillPerSecond(), properties.authOnRedisError());
			}
			else {
				Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
				if (authentication == null || !(authentication.getPrincipal() instanceof MerchantPrincipal principal)) {
					// Not identified: the authorization rules will answer 401 (or the path is public).
					chain.doFilter(request, response);
					return;
				}
				Limit limit = properties.plans().get(plans.planOf(principal.merchantId()));
				String key = principal.apiKeyId() != null ? "rl:key:" + principal.apiKeyId()
						: "rl:merchant:" + principal.merchantId();
				decision = limiter.check(key, limit.capacity(), limit.refillPerSecond(), properties.apiOnRedisError());
			}
		}
		catch (DomainException ex) {
			resolver.resolveException(request, response, null, ex);
			return;
		}
		if (!decision.degraded()) {
			response.setHeader("RateLimit-Limit", String.valueOf(decision.limit()));
			response.setHeader("RateLimit-Remaining", String.valueOf(decision.remaining()));
			response.setHeader("RateLimit-Reset", String.valueOf(decision.resetSeconds()));
		}
		if (!decision.allowed()) {
			response.setHeader("Retry-After", String.valueOf(decision.retryAfterSeconds()));
			resolver.resolveException(request, response, null, new RateLimitedException(decision.retryAfterSeconds()));
			return;
		}
		chain.doFilter(request, response);
	}

}
