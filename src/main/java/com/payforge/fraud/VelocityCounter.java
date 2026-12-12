package com.payforge.fraud;

import java.time.Duration;
import java.util.List;

import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import lombok.extern.slf4j.Slf4j;

/**
 * "How many times has this happened in the last N seconds?" kept in Redis (a counter with an expiry).
 *
 * If Redis is unreachable the answer is 0 (the velocity rules stay quiet) and a warning is logged: a Redis
 * outage must not stop every merchant from taking payments. The rules that need no Redis (amount, BIN) still work.
 */
@Component
@Slf4j
class VelocityCounter {

	private static final DefaultRedisScript<Long> SCRIPT = new DefaultRedisScript<>();

	static {
		SCRIPT.setLocation(new ClassPathResource("redis/velocity.lua"));
		SCRIPT.setResultType(Long.class);
	}

	private final StringRedisTemplate redis;

	VelocityCounter(StringRedisTemplate redis) {
		this.redis = redis;
	}

	/** Counts one event and returns the total in the current window, or 0 when Redis cannot be reached. */
	long hit(String key, Duration window) {
		try {
			Long count = redis.execute(SCRIPT, List.of(key), Long.toString(window.toMillis()));
			return count == null ? 0 : count;
		}
		catch (DataAccessException ex) {
			log.warn("Velocity counter cannot reach Redis ({}): velocity rules are skipped", ex.getClass().getSimpleName());
			return 0;
		}
	}

}
