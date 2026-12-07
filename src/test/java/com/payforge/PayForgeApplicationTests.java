package com.payforge;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.assertj.MockMvcTester;

import com.payforge.support.IntegrationTest;

/**
 * Phase 0 acceptance: the application starts against real Postgres, Redis and
 * Kafka, reports healthy, and the migration tool has run.
 */
@IntegrationTest
class PayForgeApplicationTests {

	// Field injection is fine in tests: JUnit creates the instance, not our code.
	@Autowired
	MockMvcTester mvc;

	@Autowired
	JdbcTemplate jdbc;

	@Test
	void contextLoads() {
		// Passing means every bean was created and wired, Liquibase ran, and Hibernate
		// found every entity field in the tables it created (ddl-auto=validate). A
		// mapping that does not match the schema fails here first.
	}

	@Test
	void healthIsUp() {
		// The health endpoint aggregates the db and redis indicators, so UP proves
		// the app really reached both containers.
		assertThat(mvc.get().uri("/actuator/health")).hasStatusOk()
			.bodyJson()
			.extractingPath("$.status")
			.isEqualTo("UP");
	}

	@Test
	void healthHidesComponentDetailsOutsideDev() {
		assertThat(mvc.get().uri("/actuator/health")).bodyJson().doesNotHavePath("$.components");
	}

	@Test
	void liquibaseAppliedTheChangeSetsInOrder() {
		// Liquibase records every changeSet it ran. orderexecuted is the real order.
		List<String> applied = jdbc.queryForList("select id from databasechangelog order by orderexecuted",
				String.class);

		assertThat(applied).startsWith("001-create-merchants", "002-create-api-keys", "003-create-payments",
				"003-payments-check-constraints", "004-create-payment-status-history");
	}

}
