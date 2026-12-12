package com.payforge.audit;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks a method whose every call must leave a line in the audit log: who did it, what, to which resource, from
 * where, and whether it worked. Add it to a method and {@link AuditAspect} does the rest.
 *
 * {@code @Retention(RUNTIME)}: the aspect reads the annotation while the program runs; with the default (CLASS) the
 * compiler would keep it in the .class file but the JVM would not show it to the aspect.
 * {@code @Target(METHOD)}: it makes sense on a method only.
 *
 * The expressions are Spring Expression Language (SpEL). Method parameters are available by name
 * ({@code #paymentId}, {@code #request.amountPaise()}) and the returned value as {@code #result} (only for
 * calls that succeeded). They must NEVER reveal secrets (card numbers, keys, passwords).
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface Auditable {

	/** What happened, in the audit log's vocabulary: {@code PAYMENT_CAPTURE}, {@code API_KEY_REVOKE}, ... */
	String value();

	/** The kind of thing acted on: {@code payment}, {@code api_key}, ... Empty when there is none. */
	String resource() default "";

	/** SpEL that gives the id of the thing acted on, e.g. {@code #paymentId} or {@code #result.id()}. Optional. */
	String resourceId() default "";

	/** SpEL for one short, safe line of context, e.g. {@code #request.amountPaise() + ' paise'}. Optional. */
	String details() default "";

}
