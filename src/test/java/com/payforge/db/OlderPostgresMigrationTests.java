package com.payforge.db;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import liquibase.Liquibase;
import liquibase.database.Database;
import liquibase.database.DatabaseFactory;
import liquibase.database.jvm.JdbcConnection;
import liquibase.resource.ClassLoaderResourceAccessor;

/**
 * Free managed databases often run PostgreSQL 16 or 17, which has no built-in uuidv7(). Migration 013 creates a
 * look-alike only when it is missing. This runs EVERY migration on PostgreSQL 16 and checks the look-alike
 * really produces version-7 UUIDs that sort by creation time.
 */
@Testcontainers
class OlderPostgresMigrationTests {

	@Test
	void allMigrationsRunOnPostgres16AndUuidv7LooksAlikeTheRealOne() throws Exception {
		try (PostgreSQLContainer pg = new PostgreSQLContainer(DockerImageName.parse("postgres:16-alpine"))) {
			pg.start();
			// Liquibase closes the connection it is given, so it gets its own.
			try (Connection forLiquibase = DriverManager.getConnection(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword())) {
				Database db = DatabaseFactory.getInstance().findCorrectDatabaseImplementation(new JdbcConnection(forLiquibase));
				try (Liquibase liquibase = new Liquibase("db/changelog/db.changelog-master.yaml",
						new ClassLoaderResourceAccessor(), db)) {
					liquibase.update();
				}
			}
			try (Connection c = DriverManager.getConnection(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword())) {

				try (Statement st = c.createStatement()) {
					ResultSet version = st.executeQuery("SHOW server_version_num");
					version.next();
					assertThat(version.getInt(1)).isLessThan(170000);

					UUID previous = null;
					for (int i = 0; i < 50; i++) {
						ResultSet rs = st.executeQuery("SELECT uuidv7()");
						rs.next();
						UUID id = rs.getObject(1, UUID.class);
						assertThat(id.version()).isEqualTo(7);
						assertThat(id.variant()).isEqualTo(2); // RFC 4122/9562 variant bits 10
						if (previous != null) {
							// The first 48 bits are a millisecond clock, so ids never go backwards in time order.
							assertThat(id.getMostSignificantBits() >>> 16).isGreaterThanOrEqualTo(previous.getMostSignificantBits() >>> 16);
						}
						previous = id;
					}

				}
			}
		}
	}

}
