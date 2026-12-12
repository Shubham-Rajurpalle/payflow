package com.payforge.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import com.payforge.common.error.UpstreamUnavailableException;
import com.payforge.ratelimit.RateLimitProperties.FailMode;
import com.payforge.ratelimit.RateLimiter.Decision;
import com.payforge.support.IntegrationTest;

/** The token bucket itself, against a real Redis (Testcontainers). */
@IntegrationTest
class RateLimiterTests {

	@Autowired
	RateLimiter limiter;

	@Autowired
	StringRedisTemplate redis;

	private static String key() {
		return "rl:test:" + UUID.randomUUID();
	}

	@Test
	void aBurstUpToCapacityIsAllowedAndTheNextRequestIsRefused() {
		String key = key();
		for (int i = 1; i <= 3; i++) {
			Decision d = limiter.check(key, 3, 0.0001, FailMode.CLOSED);
			assertThat(d.allowed()).isTrue();
			assertThat(d.remaining()).isEqualTo(3 - i);
			assertThat(d.limit()).isEqualTo(3);
		}
		Decision refused = limiter.check(key, 3, 0.0001, FailMode.CLOSED);
		assertThat(refused.allowed()).isFalse();
		assertThat(refused.remaining()).isZero();
		assertThat(refused.retryAfterSeconds()).isGreaterThanOrEqualTo(1);
	}

	@Test
	void tokensComeBackAtTheRefillRate() throws Exception {
		String key = key();
		for (int i = 0; i < 4; i++) {
			limiter.check(key, 4, 5.0, FailMode.CLOSED); // 5 tokens per second
		}
		Decision empty = limiter.check(key, 4, 5.0, FailMode.CLOSED);
		assertThat(empty.allowed()).isFalse();
		// One token needs 200 ms; the script says so (a little less if time passed already).
		assertThat(empty.retryAfterMillis()).isBetween(1L, 200L);

		TimeUnit.MILLISECONDS.sleep(450); // about 2 tokens
		assertThat(limiter.check(key, 4, 5.0, FailMode.CLOSED).allowed()).isTrue();
		assertThat(limiter.check(key, 4, 5.0, FailMode.CLOSED).allowed()).isTrue();
		assertThat(limiter.check(key, 4, 5.0, FailMode.CLOSED).allowed()).isFalse();
	}

	@Test
	void theBucketNeverHoldsMoreThanItsCapacity() throws Exception {
		String key = key();
		limiter.check(key, 5, 100.0, FailMode.CLOSED);
		TimeUnit.MILLISECONDS.sleep(300); // 30 tokens of refill, but capacity is 5
		int allowed = 0;
		for (int i = 0; i < 10; i++) {
			if (limiter.check(key, 5, 100.0, FailMode.CLOSED).allowed()) {
				allowed++;
			}
		}
		assertThat(allowed).isBetween(5, 6); // 5, plus at most one refilled during the loop
	}

	@Test
	void keysAreIndependent() {
		String a = key();
		String b = key();
		limiter.check(a, 1, 0.0001, FailMode.CLOSED);
		assertThat(limiter.check(a, 1, 0.0001, FailMode.CLOSED).allowed()).isFalse();
		assertThat(limiter.check(b, 1, 0.0001, FailMode.CLOSED).allowed()).isTrue();
	}

	@Test
	void twoHundredParallelRequestsNeverExceedTheCapacity() throws Exception {
		String key = key();
		int threads = 16;
		int requests = 200;
		ExecutorService pool = Executors.newFixedThreadPool(threads);
		CountDownLatch go = new CountDownLatch(1);
		try {
			List<Future<Boolean>> results = new ArrayList<>();
			for (int i = 0; i < requests; i++) {
				results.add(pool.submit(() -> {
					go.await();
					return limiter.check(key, 50, 0.0001, FailMode.CLOSED).allowed();
				}));
			}
			go.countDown();
			int allowed = 0;
			for (Future<Boolean> result : results) {
				if (result.get()) {
					allowed++;
				}
			}
			// Atomic script: exactly the capacity, never one more (a GET-then-SET version would let several extra through).
			assertThat(allowed).isEqualTo(50);
		}
		finally {
			pool.shutdownNow();
		}
	}

	@Test
	void anIdleBucketIsForgottenByRedis() {
		String key = key();
		limiter.check(key, 10, 10.0, FailMode.CLOSED);
		Long ttl = redis.getExpire(key, TimeUnit.MILLISECONDS);
		// Full again after about 1 s, plus 1 s of slack: it must have an expiry, and a short one.
		assertThat(ttl).isNotNull().isBetween(1L, 3_000L);
	}

	// ---------- Redis down: the documented policy ----------

	private static RateLimiter limiterWithDeadRedis() {
		StringRedisTemplate dead = new StringRedisTemplate() {
			@Override
			public <T> T execute(RedisScript<T> script, List<String> keys, Object... args) {
				throw new RedisConnectionFailureException("simulated outage");
			}
		};
		return new RateLimiter(dead);
	}

	@Test
	void whenRedisIsDownTheMerchantApiFailsOpen() {
		Decision d = limiterWithDeadRedis().check("rl:x", 20, 5, FailMode.OPEN);
		assertThat(d.allowed()).isTrue();
		assertThat(d.degraded()).isTrue();
	}

	@Test
	void whenRedisIsDownTheCredentialEndpointsFailClosed() {
		assertThatThrownBy(() -> limiterWithDeadRedis().check("rl:x", 20, 5, FailMode.CLOSED))
			.isInstanceOfSatisfying(UpstreamUnavailableException.class,
					ex -> assertThat(ex.getCode()).isEqualTo("rate_limiter_unavailable"));
	}

}
