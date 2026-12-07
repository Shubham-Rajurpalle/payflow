package com.payforge.support;

import java.time.ZoneOffset;
import java.util.TimeZone;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * Real infrastructure for tests. Each bean is a Docker container that Spring
 * starts with the test context and stops afterwards.
 *
 * {@code @ServiceConnection} is the important part: Spring Boot asks the running
 * container for its host and random port and uses that instead of any
 * {@code spring.datasource.*} / {@code spring.data.redis.*} / {@code spring.kafka.*}
 * property. No URLs to keep in sync, and no port clashes.
 *
 * Image versions match compose.yaml so tests run against what dev runs against.
 */
// proxyBeanMethods = false: the @Bean methods never call each other, so Spring can
// skip generating a CGLIB subclass of this class. Slightly faster startup.
@TestConfiguration(proxyBeanMethods = false)
public class TestcontainersConfiguration {

	// Tests do not go through PayForgeApplication.main(), so they set UTC here. A
	// static block runs when this class is first loaded, which is before Spring
	// creates the containers below and therefore before the first DB connection.
	static {
		TimeZone.setDefault(TimeZone.getTimeZone(ZoneOffset.UTC));
	}

	@Bean
	@ServiceConnection
	PostgreSQLContainer postgresContainer() {
		return new PostgreSQLContainer(DockerImageName.parse("postgres:18"));
	}

	// A plain GenericContainer does not say what it is, so the name tells Spring Boot
	// to treat it as a Redis connection.
	@Bean
	@ServiceConnection(name = "redis")
	GenericContainer<?> redisContainer() {
		return new GenericContainer<>(DockerImageName.parse("redis:8.8-alpine")).withExposedPorts(6379);
	}

	// kafka-native is the same broker compiled ahead-of-time with GraalVM: it starts
	// in about a second, which suits tests. compose.yaml uses the normal JVM image.
	@Bean
	@ServiceConnection
	KafkaContainer kafkaContainer() {
		return new KafkaContainer(DockerImageName.parse("apache/kafka-native:4.4.0"));
	}

}
