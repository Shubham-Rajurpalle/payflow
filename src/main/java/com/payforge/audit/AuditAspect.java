package com.payforge.audit;

import java.lang.reflect.Method;
import java.util.UUID;

import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.aspectj.lang.reflect.MethodSignature;
import org.springframework.aop.support.AopUtils;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.core.annotation.Order;
import org.springframework.expression.EvaluationContext;
import org.springframework.expression.ExpressionParser;
import org.springframework.expression.spel.standard.SpelExpressionParser;
import org.springframework.expression.spel.support.StandardEvaluationContext;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import com.payforge.auth.MerchantPrincipal;
import com.payforge.common.error.DomainException;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Wraps every {@link Auditable} method ("around advice") and records the call, whether it succeeded or threw.
 *
 * An aspect is code that runs around other code without that code knowing: here, around a method, before and after.
 * Spring does it by wrapping the bean in a proxy, so it only applies to calls that come in from OTHER beans.
 *
 * {@code @Order(HIGHEST_PRECEDENCE)}: this aspect is the OUTERMOST layer, outside the {@code @Transactional} proxy.
 * It therefore sees the final outcome, including a failure at COMMIT time (a constraint violation, a lock timeout),
 * which an inner aspect would have missed.
 *
 * Auditing must never break the business operation it describes: if writing the audit row fails, that is logged as
 * an ALERT and the operation's own result (or exception) still goes back to the caller unchanged.
 */
@Aspect
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
@RequiredArgsConstructor
@Slf4j
public class AuditAspect {

	private static final int MAX_DETAILS = 500;

	private final AuditWriter writer;

	private final ExpressionParser parser = new SpelExpressionParser();

	// The annotation is looked up from the method instead of being bound as an advice parameter: a bound parameter
	// makes Spring evaluate the pointcut per call and, with class proxies, it failed to bind ("JoinPointMatch was NOT
	// bound"). Looking it up is simpler and has no such moving part.
	@Around("@annotation(com.payforge.audit.Auditable)")
	public Object audit(ProceedingJoinPoint call) throws Throwable {
		Auditable auditable = auditableOf(call);
		if (auditable == null) {
			return call.proceed();
		}
		Object result;
		try {
			result = call.proceed();
		}
		catch (Throwable failure) {
			record(call, auditable, "FAILURE", null, failure);
			throw failure;
		}
		record(call, auditable, "SUCCESS", result, null);
		return result;
	}

	private static Auditable auditableOf(ProceedingJoinPoint call) {
		Method method = ((MethodSignature) call.getSignature()).getMethod();
		// The signature can name the interface or the proxy's view of the method: find the one on the real class.
		Method specific = AopUtils.getMostSpecificMethod(method, AopUtils.getTargetClass(call.getTarget()));
		return AnnotatedElementUtils.findMergedAnnotation(specific, Auditable.class);
	}

	private void record(ProceedingJoinPoint call, Auditable auditable, String outcome, Object result, Throwable failure) {
		try {
			Actor actor = actor();
			EvaluationContext context = context(call, result);
			String errorCode = failure == null ? null
					: failure instanceof DomainException domain ? domain.getCode() : failure.getClass().getSimpleName();
			String details = text(auditable.details(), context);
			if (failure != null && details == null) {
				details = failure instanceof DomainException ? failure.getMessage() : null; // never a raw exception message
			}
			writer.write(new AuditEntry(null, null, actor.merchantId(), actor.type(), actor.id(), auditable.value(),
					auditable.resource().isBlank() ? null : auditable.resource(), text(auditable.resourceId(), context),
					outcome, errorCode, clientIp(), truncate(details)));
		}
		catch (RuntimeException ex) {
			log.error("ALERT: could not write the audit entry for {}: {}", auditable.value(), ex.toString());
		}
	}

	private EvaluationContext context(ProceedingJoinPoint call, Object result) {
		StandardEvaluationContext context = new StandardEvaluationContext();
		String[] names = ((MethodSignature) call.getSignature()).getParameterNames();
		Object[] args = call.getArgs();
		if (names != null) {
			for (int i = 0; i < names.length; i++) {
				context.setVariable(names[i], args[i]);
			}
		}
		context.setVariable("result", result);
		return context;
	}

	/** Evaluates an expression; an expression that does not apply (no result on failure, say) gives null, not an error. */
	private String text(String expression, EvaluationContext context) {
		if (expression.isBlank()) {
			return null;
		}
		try {
			Object value = parser.parseExpression(expression).getValue(context);
			return value == null ? null : value.toString();
		}
		catch (RuntimeException ex) {
			return null;
		}
	}

	private record Actor(String type, UUID id, UUID merchantId) {
	}

	private static Actor actor() {
		Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
		if (authentication != null && authentication.getPrincipal() instanceof MerchantPrincipal principal) {
			return switch (principal.method()) {
				case API_KEY -> new Actor("API_KEY", principal.apiKeyId(), principal.merchantId());
				case DASHBOARD_SESSION -> new Actor("DASHBOARD", principal.merchantId(), principal.merchantId());
			};
		}
		return new Actor("ANONYMOUS", null, null);
	}

	private static String clientIp() {
		if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes) {
			return attributes.getRequest().getRemoteAddr();
		}
		return null;
	}

	private static String truncate(String text) {
		return text == null || text.length() <= MAX_DETAILS ? text : text.substring(0, MAX_DETAILS);
	}

}
