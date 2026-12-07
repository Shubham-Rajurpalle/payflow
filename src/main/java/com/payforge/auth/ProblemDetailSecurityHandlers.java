package com.payforge.auth;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerExceptionResolver;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * Makes security errors look like every other error.
 *
 * Spring Security runs in servlet FILTERS, before the request reaches Spring MVC, so
 * a 401 or 403 raised there never passes through our @RestControllerAdvice and would
 * go out with an empty body. This class is the bridge: it hands the exception to
 * Spring MVC's exception resolver, which calls GlobalExceptionHandler as if a
 * controller had thrown it.
 */
@Component
class ProblemDetailSecurityHandlers implements AuthenticationEntryPoint, AccessDeniedHandler {

	private final HandlerExceptionResolver resolver;

	// Several HandlerExceptionResolver beans exist; this name is the one that knows about @ExceptionHandler methods.
	ProblemDetailSecurityHandlers(@Qualifier("handlerExceptionResolver") HandlerExceptionResolver resolver) {
		this.resolver = resolver;
	}

	/** No credentials, or bad ones: 401. */
	@Override
	public void commence(HttpServletRequest request, HttpServletResponse response,
			AuthenticationException authException) {
		resolver.resolveException(request, response, null, authException);
	}

	/** Valid credentials that are not allowed to do this: 403. */
	@Override
	public void handle(HttpServletRequest request, HttpServletResponse response,
			AccessDeniedException accessDeniedException) {
		resolver.resolveException(request, response, null, accessDeniedException);
	}

}
