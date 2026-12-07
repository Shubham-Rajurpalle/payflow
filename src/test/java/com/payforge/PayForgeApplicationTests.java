package com.payforge;

import static org.assertj.core.api.Assertions.assertThat;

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
		// Passing means every bean was created and wired, Hibernate validated the
		// (empty) schema and Liquibase ran. A broken config fails here first.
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
	void liquibaseHasRun() {
		// Liquibase creates its bookkeeping table on first run even with zero changeSets.
		Integer applied = jdbc.queryForObject("select count(*) from databasechangelog", Integer.class);
		assertThat(applied).isZero();
	}

}
