package com.payforge;

import java.time.ZoneOffset;
import java.util.TimeZone;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

/**
 * Entry point. {@code @SpringBootApplication} is three annotations in one:
 * {@code @SpringBootConfiguration} (this class can declare beans),
 * {@code @EnableAutoConfiguration} (configure whatever is on the classpath) and
 * {@code @ComponentScan} (find our beans in this package and below, which is
 * why this class sits in the root package {@code com.payforge}).
 */
@SpringBootApplication
// Finds every @ConfigurationProperties record (SecurityProperties, ...) and turns it into a bean.
@ConfigurationPropertiesScan
public class PayForgeApplication {

	public static void main(String[] args) {
		// Run the JVM in UTC, wherever the server (or laptop) is. Two reasons:
		// 1. Timestamps in logs and in the database mean the same thing on every machine.
		// 2. The Postgres driver sends the JVM's zone name when it connects. Windows in
		//    India reports the old name "Asia/Calcutta", which current Postgres images no
		//    longer ship, so the connection is refused before a single query runs.
		TimeZone.setDefault(TimeZone.getTimeZone(ZoneOffset.UTC));
		SpringApplication.run(PayForgeApplication.class, args);
	}

}
