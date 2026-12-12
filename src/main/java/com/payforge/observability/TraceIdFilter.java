package com.payforge.observability;

import java.io.IOException;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;

/**
 * Tells the caller which trace its request belongs to ({@code X-Trace-Id}). The same id is in every log line the
 * request produces (the log pattern and the JSON logs read it from the MDC), so "my payment failed at 14:03, trace
 * 4bf9..." takes a support engineer straight to the lines. A caller that sends a W3C {@code traceparent} header
 * keeps its own trace id: the id flows across services.
 *
 * Runs just after Spring's observation filter (HIGHEST_PRECEDENCE + 1), which is what opens the span.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
@RequiredArgsConstructor
class TraceIdFilter extends OncePerRequestFilter {

	static final String HEADER = "X-Trace-Id";

	private final Tracer tracer;

	@Override
	protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
			throws ServletException, IOException {
		Span span = tracer.currentSpan();
		if (span != null) {
			response.setHeader(HEADER, span.context().traceId());
		}
		chain.doFilter(request, response);
	}

}
