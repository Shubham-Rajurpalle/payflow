package com.payforge.common.config;

import java.time.Clock;
import java.util.Optional;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.auditing.DateTimeProvider;
import org.springframework.data.jpa.repository.config.EnableJpaAuditing;

/**
 * Switches on Spring Data's auditing: fields marked {@code @CreatedDate} and
 * {@code @LastModifiedDate} are filled in automatically just before an entity is
 * inserted or updated.
 */
@Configuration
@EnableJpaAuditing(dateTimeProviderRef = "auditingDateTimeProvider")
public class JpaAuditingConfig {

	/**
	 * By default auditing reads the system clock. Pointing it at our {@link Clock}
	 * bean means "now" comes from one place in the whole application, and a test
	 * that replaces the clock also controls created_at / updated_at.
	 */
	@Bean
	DateTimeProvider auditingDateTimeProvider(Clock clock) {
		return () -> Optional.of(clock.instant());
	}

}
