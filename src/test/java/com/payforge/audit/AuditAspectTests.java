package com.payforge.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;

import com.payforge.common.error.NotFoundException;

/**
 * Unit tests of the aspect alone: no Spring context, no database. {@link AspectJProxyFactory} wraps a plain object
 * in the same kind of proxy Spring builds for beans, so the advice runs exactly as in the application.
 */
class AuditAspectTests {

	public static class Target {

		@Auditable(value = "THING_DO", resource = "thing", resourceId = "#id", details = "'n=' + #n")
		public String work(UUID id, int n) {
			return "done";
		}

		@Auditable(value = "THING_FAIL", resource = "thing", resourceId = "#id")
		public void fail(UUID id) {
			throw new NotFoundException("Thing");
		}

		@Auditable(value = "THING_CRASH")
		public void crash() {
			throw new IllegalStateException("secret internal detail: card 4111111111111111");
		}

		@Auditable(value = "THING_BAD_EXPRESSION", resourceId = "#nothing.missing()")
		public String badExpression() {
			return "still works";
		}

		public String notAudited() {
			return "plain";
		}

	}

	private final List<AuditEntry> written = new ArrayList<>();

	private Target proxy(AuditWriter writer) {
		AspectJProxyFactory factory = new AspectJProxyFactory(new Target());
		factory.setProxyTargetClass(true);
		factory.addAspect(new AuditAspect(writer));
		return factory.getProxy();
	}

	private Target proxy() {
		return proxy(new AuditWriter(null) {
			@Override
			public void write(AuditEntry entry) {
				written.add(entry);
			}
		});
	}

	@Test
	void aSuccessfulCallIsRecordedWithItsResourceAndDetails() {
		UUID id = UUID.randomUUID();

		String result = proxy().work(id, 7);

		assertThat(result).isEqualTo("done");
		assertThat(written).singleElement().satisfies(entry -> {
			assertThat(entry.action()).isEqualTo("THING_DO");
			assertThat(entry.outcome()).isEqualTo("SUCCESS");
			assertThat(entry.resourceType()).isEqualTo("thing");
			assertThat(entry.resourceId()).isEqualTo(id.toString());
			assertThat(entry.details()).isEqualTo("n=7");
			assertThat(entry.errorCode()).isNull();
			assertThat(entry.actorType()).isEqualTo("ANONYMOUS"); // no logged-in merchant in a unit test
		});
	}

	@Test
	void aFailedCallIsRecordedWithItsErrorCodeAndTheSameExceptionReachesTheCaller() {
		UUID id = UUID.randomUUID();

		assertThatThrownBy(() -> proxy().fail(id)).isInstanceOf(NotFoundException.class);

		assertThat(written).singleElement().satisfies(entry -> {
			assertThat(entry.outcome()).isEqualTo("FAILURE");
			assertThat(entry.errorCode()).isEqualTo("not_found");
			assertThat(entry.resourceId()).isEqualTo(id.toString());
		});
	}

	@Test
	void anUnexpectedExceptionIsRecordedByClassNameNeverByItsMessage() {
		assertThatThrownBy(() -> proxy().crash()).isInstanceOf(IllegalStateException.class);

		AuditEntry entry = written.get(0);
		assertThat(entry.errorCode()).isEqualTo("IllegalStateException");
		assertThat(entry.details()).as("raw exception messages can hold secrets").isNull();
	}

	@Test
	void aBrokenAuditWriterNeverBreaksTheBusinessCall() {
		Target broken = proxy(new AuditWriter(null) {
			@Override
			public void write(AuditEntry entry) {
				throw new IllegalStateException("audit database is down");
			}
		});

		assertThat(broken.work(UUID.randomUUID(), 1)).isEqualTo("done");
		// ... and a business failure still reaches the caller as itself, not as the audit failure.
		assertThatThrownBy(() -> broken.fail(UUID.randomUUID())).isInstanceOf(NotFoundException.class);
	}

	@Test
	void anExpressionThatDoesNotApplyGivesNullNotAnError() {
		assertThat(proxy().badExpression()).isEqualTo("still works");

		assertThat(written).singleElement().satisfies(entry -> {
			assertThat(entry.resourceId()).isNull();
			assertThat(entry.outcome()).isEqualTo("SUCCESS");
		});
	}

	@Test
	void methodsWithoutTheAnnotationAreNotAudited() {
		assertThat(proxy().notAudited()).isEqualTo("plain");

		assertThat(written).isEmpty();
	}

}
