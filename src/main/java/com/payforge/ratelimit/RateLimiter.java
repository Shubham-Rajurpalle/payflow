package com.payforge.ratelimit;

import java.util.List;

import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import com.payforge.common.error.UpstreamUnavailableException;
import com.payforge.ratelimit.RateLimitProperties.FailMode;

import lombok.extern.slf4j.Slf4j;

/**
 * A token bucket per key, kept in Redis and updated by one Lua script (known issue 6).
 *
 * Why Redis and not a map in memory? With two application instances an in-memory counter
 * lets each instance allow the full limit: double the rate. Redis is the one shared place.
 * Why a script and not GET then SET? Two requests could read the same value at the same
 * moment and both be allowed. The script is one atomic step.
 */
@Service
@Slf4j
public class RateLimiter {

	/** The answer for one request. {@code degraded} means Redis was unreachable and we guessed. */
	public record Decision(boolean allowed, int limit, int remaining, long retryAfterMillis, long resetMillis,
			boolean degraded) {

		public long retryAfterSeconds() {
			return Math.max(1, (retryAfterMillis + 999) / 1000);
		}

		public long resetSeconds() {
			return Math.max(0, (resetMillis + 999) / 1000);
		}

	}

	private static final DefaultRedisScript<List> SCRIPT = new DefaultRedisScript<>();

	static {
		SCRIPT.setLocation(new ClassPathResource("redis/token_bucket.lua"));
		SCRIPT.setResultType(List.class);
	}

	private final StringRedisTemplate redis;

	public RateLimiter(StringRedisTemplate redis) {
		this.redis = redis;
	}

	/**
	 * @param key the bucket, e.g. "rl:key:&lt;apiKeyId&gt;"
	 * @param capacity burst size
	 * @param refillPerSecond sustained rate
	 * @param onRedisError OPEN lets the request through when Redis fails; CLOSED answers 503
	 */
	public Decision check(String key, int capacity, double refillPerSecond, FailMode onRedisError) {
		try {
			@SuppressWarnings("unchecked")
			List<Long> result = redis.execute(SCRIPT, List.of(key), Integer.toString(capacity),
					Double.toString(refillPerSecond), "1");
			if (result == null || result.size() < 4) {
				throw new IllegalStateException("Unexpected answer from the rate-limit script: " + result);
			}
			return new Decision(result.get(0) == 1L, capacity, result.get(1).intValue(), result.get(2), result.get(3),
					false);
		}
		catch (DataAccessException | IllegalStateException ex) {
			// Never log the key: it contains an API key or merchant id; the exception type says enough.
			log.warn("Rate limiter cannot reach Redis ({}), mode {}", ex.getClass().getSimpleName(), onRedisError);
			if (onRedisError == FailMode.CLOSED) {
				throw new UpstreamUnavailableException("rate_limiter_unavailable",
						"The service is temporarily unable to check request limits. Please retry shortly.");
			}
			return new Decision(true, capacity, capacity, 0, 0, true);
		}
	}

}
