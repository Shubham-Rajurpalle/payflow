package com.payforge.common.web;

import java.time.Clock;
import java.time.Instant;
import java.util.List;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.info.BuildProperties;
import org.springframework.core.env.Environment;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * A tiny public endpoint the dashboard's status page calls. It proves the whole
 * path works: browser, security filter chain, controller, JSON.
 */
@RestController
@RequestMapping("/api/v1/meta")
public class MetaController {

	private final String name;
	private final String version;
	private final Environment environment;
	private final Clock clock;

	// Constructor injection: the dependencies are final and visible, and a test can
	// build this class with `new` and no Spring at all.
	public MetaController(@Value("${spring.application.name}") String name,
			// BuildProperties exists only when the build wrote META-INF/build-info.properties
			// (Maven does; "Run" in an IDE may not). ObjectProvider lets us cope with both.
			ObjectProvider<BuildProperties> buildProperties, Environment environment, Clock clock) {
		this.name = name;
		BuildProperties build = buildProperties.getIfAvailable();
		this.version = (build != null) ? build.getVersion() : "dev";
		this.environment = environment;
		this.clock = clock;
	}

	@GetMapping
	public MetaResponse meta() {
		// When nobody sets SPRING_PROFILES_ACTIVE, Spring falls back to the *default*
		// profiles (dev) and the "active" list is empty, so report whichever is in effect.
		String[] active = environment.getActiveProfiles();
		String[] inEffect = (active.length > 0) ? active : environment.getDefaultProfiles();
		return new MetaResponse(name, version, List.of(inEffect), Instant.now(clock));
	}

}
