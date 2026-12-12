package com.payforge.fraud;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;

import com.payforge.support.IntegrationTest;

@IntegrationTest
class VelocityCounterTests {

	@Autowired
	VelocityCounter counter;

	@Autowired
	StringRedisTemplate redis;

	@Test
	void countsUpAndTheWindowExpires() throws Exception {
		String key = "fraud:test:" + UUID.randomUUID();

		assertThat(counter.hit(key, Duration.ofMillis(400))).isEqualTo(1);
		assertThat(counter.hit(key, Duration.ofMillis(400))).isEqualTo(2);
		assertThat(redis.getExpire(key, java.util.concurrent.TimeUnit.MILLISECONDS)).isPositive().isLessThanOrEqualTo(400);

		Thread.sleep(600);

		assertThat(counter.hit(key, Duration.ofMillis(400))).as("a new window starts from 1").isEqualTo(1);
	}

	@Test
	void everyCounterHasAnExpiryEvenWhenManyThreadsHitItAtOnce() throws Exception {
		String key = "fraud:test:" + UUID.randomUUID();
		int threads = 16;
		ExecutorService pool = Executors.newFixedThreadPool(threads);
		CountDownLatch go = new CountDownLatch(1);
		try {
			List<Future<Long>> results = new ArrayList<>();
			for (int i = 0; i < threads; i++) {
				results.add(pool.submit(() -> {
					go.await();
					return counter.hit(key, Duration.ofSeconds(30));
				}));
			}
			go.countDown();
			Set<Long> seen = new TreeSet<>();
			for (Future<Long> f : results) {
				seen.add(f.get());
			}
			// Atomic increments: every thread got a DIFFERENT number, 1 to 16, with no gaps or repeats.
			assertThat(seen).hasSize(threads).first().isEqualTo(1L);
			assertThat(seen).last().isEqualTo((long) threads);
			assertThat(redis.getExpire(key)).as("the counter can never be left without an expiry").isPositive();
		}
		finally {
			pool.shutdownNow();
			redis.delete(key);
		}
	}

}
