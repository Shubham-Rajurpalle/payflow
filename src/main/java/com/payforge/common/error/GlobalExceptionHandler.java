package com.payforge.common.error;

import java.net.URI;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.InsufficientAuthenticationException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

import lombok.extern.slf4j.Slf4j;

/**
 * The one place that turns exceptions into HTTP responses. Every error leaves the
 * API in the same shape, RFC 9457 "problem details":
 *
 * <pre>
 * { "type": "urn:payforge:problem:not_found", "title": "Not Found", "status": 404,
 *   "detail": "Payment not found", "code": "not_found" }
 * </pre>
 *
 * Clients branch on {@code code} (stable); {@code detail} is for humans and may change.
 *
 * Extending {@link ResponseEntityExceptionHandler} gives the same shape to the errors
 * Spring MVC raises itself (malformed JSON, wrong HTTP method, bad path variable...).
 */
@RestControllerAdvice
@Slf4j
public class GlobalExceptionHandler extends ResponseEntityExceptionHandler {

	private static final String TYPE_PREFIX = "urn:payforge:problem:";

	/** Every error we raise on purpose. The mapping exception -> status lives only here. */
	@ExceptionHandler(DomainException.class)
	ResponseEntity<ProblemDetail> handleDomain(DomainException ex) {
		// A pattern-matching switch (Java 21): each case tests the type of the exception.
		HttpStatus status = switch (ex) {
			case NotFoundException e -> HttpStatus.NOT_FOUND;
			case IllegalTransitionException e -> HttpStatus.CONFLICT;
			case ConflictException e -> HttpStatus.CONFLICT;
			case InvalidCredentialsException e -> HttpStatus.UNAUTHORIZED;
			case ValidationException e -> HttpStatus.BAD_REQUEST;
			case AcquirerDeclinedException e -> HttpStatus.UNPROCESSABLE_ENTITY;
			case IdempotencyConflictException e -> HttpStatus.UNPROCESSABLE_ENTITY;
			case IdempotencyInProgressException e -> HttpStatus.CONFLICT;
			case RateLimitedException e -> HttpStatus.TOO_MANY_REQUESTS;
			case UpstreamUnavailableException e -> HttpStatus.SERVICE_UNAVAILABLE;
			default -> {
				// A new DomainException subclass that nobody mapped: a bug in this class.
				log.error("Unmapped domain exception {}", ex.getClass().getName(), ex);
				yield HttpStatus.INTERNAL_SERVER_ERROR;
			}
		};
		if (ex instanceof RateLimitedException limited) {
			return ResponseEntity.status(status)
				.header(HttpHeaders.RETRY_AFTER, String.valueOf(limited.getRetryAfterSeconds()))
				.body(problem(status, limited.getCode(), limited.getMessage()));
		}
		return respond(status, ex.getCode(), ex.getMessage());
	}

	/**
	 * "You did not prove who you are". Reached two ways: thrown inside a controller, or
	 * handed over by the security filter chain (see ProblemDetailSecurityHandlers), so a
	 * 401 looks the same wherever it comes from.
	 */
	@ExceptionHandler(AuthenticationException.class)
	ResponseEntity<ProblemDetail> handleUnauthenticated(AuthenticationException ex) {
		// Never echo the exception message: it can describe why a token failed.
		String detail = ex instanceof InsufficientAuthenticationException ? "Authentication is required"
				: "The credentials are invalid or expired";
		return respond(HttpStatus.UNAUTHORIZED, "unauthenticated", detail);
	}

	/** "I know who you are, and you may not do this" (an API key trying to create API keys). */
	@ExceptionHandler(AccessDeniedException.class)
	ResponseEntity<ProblemDetail> handleForbidden(AccessDeniedException ex) {
		return respond(HttpStatus.FORBIDDEN, "forbidden", "These credentials are not allowed to do this");
	}

	/**
	 * Two requests changed the same row at the same time and this one lost (the @Version
	 * check failed at commit). Nothing of this request was saved; the client can read the
	 * current state and decide again. 409, because it conflicts with the resource's state.
	 */
	@ExceptionHandler(ObjectOptimisticLockingFailureException.class)
	ResponseEntity<ProblemDetail> handleConcurrentUpdate(ObjectOptimisticLockingFailureException ex) {
		return respond(HttpStatus.CONFLICT, "concurrent_update",
				"The resource was changed by another request at the same time. Fetch it again and retry.");
	}

	/**
	 * Another request holds this payment's row lock and did not release it within
	 * payforge.payment.lock-timeout. The payment is busy right now; the client can retry.
	 */
	@ExceptionHandler(PessimisticLockingFailureException.class)
	ResponseEntity<ProblemDetail> handleLockTimeout(PessimisticLockingFailureException ex) {
		return respond(HttpStatus.CONFLICT, "payment_busy",
				"The payment is being changed by another request. Please retry in a moment.");
	}

	/** Anything unexpected is a bug. Log it in full, tell the client nothing about the inside. */
	@ExceptionHandler(Exception.class)
	ResponseEntity<ProblemDetail> handleUnexpected(Exception ex) {
		log.error("Unhandled exception", ex);
		return respond(HttpStatus.INTERNAL_SERVER_ERROR, "internal_error", "Something went wrong on our side");
	}

	/** @Valid failed on a request body: list every broken field, not just the first. */
	@Override
	protected ResponseEntity<Object> handleMethodArgumentNotValid(MethodArgumentNotValidException ex,
			HttpHeaders headers, HttpStatusCode status, WebRequest request) {
		List<Map<String, String>> errors = ex.getBindingResult().getFieldErrors().stream()
			.map(error -> Map.of("field", error.getField(), "message",
					error.getDefaultMessage() == null ? "is invalid" : error.getDefaultMessage()))
			.sorted(Comparator.comparing((Map<String, String> error) -> error.get("field"))
				.thenComparing(error -> error.get("message")))
			.toList();
		ProblemDetail body = problem(HttpStatus.BAD_REQUEST, "validation_failed", "The request body is not valid");
		body.setProperty("errors", errors);
		return handleExceptionInternal(ex, body, headers, HttpStatus.BAD_REQUEST, request);
	}

	/**
	 * Every Spring MVC error handled by the parent class passes through here. The parent
	 * already builds a ProblemDetail; we only add our {@code type} and {@code code} so
	 * framework errors and our own look alike.
	 */
	@Override
	protected ResponseEntity<Object> handleExceptionInternal(Exception ex, Object body, HttpHeaders headers,
			HttpStatusCode statusCode, WebRequest request) {
		ResponseEntity<Object> response = super.handleExceptionInternal(ex, body, headers, statusCode, request);
		if (response != null && response.getBody() instanceof ProblemDetail problem
				&& (problem.getProperties() == null || !problem.getProperties().containsKey("code"))) {
			HttpStatus status = HttpStatus.resolve(statusCode.value());
			// 405 -> "method_not_allowed", 415 -> "unsupported_media_type", ...
			String code = status == null ? "error" : status.name().toLowerCase(Locale.ROOT);
			problem.setType(URI.create(TYPE_PREFIX + code));
			problem.setProperty("code", code);
		}
		return response;
	}

	private static ResponseEntity<ProblemDetail> respond(HttpStatus status, String code, String detail) {
		ResponseEntity.BodyBuilder response = ResponseEntity.status(status);
		if (status == HttpStatus.UNAUTHORIZED) {
			// RFC 9110: a 401 must say which authentication scheme to use.
			response.header(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
		}
		if (status == HttpStatus.SERVICE_UNAVAILABLE) {
			// Seconds to wait before trying again.
			response.header(HttpHeaders.RETRY_AFTER, "5");
		}
		if ("idempotency_in_progress".equals(code)) {
			response.header(HttpHeaders.RETRY_AFTER, "1");
		}
		return response.body(problem(status, code, detail));
	}

	private static ProblemDetail problem(HttpStatus status, String code, String detail) {
		ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, detail);
		problem.setType(URI.create(TYPE_PREFIX + code));
		problem.setProperty("code", code);
		return problem;
	}

}
