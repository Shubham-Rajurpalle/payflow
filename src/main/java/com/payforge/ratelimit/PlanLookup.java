package com.payforge.ratelimit;

import java.time.Clock;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;

/**
 * The plan of a merchant, read from the database at most once per cache period. Without the
 * cache every API request would run a query just to find out how many requests it may make.
 * The price: a plan change takes up to payforge.ratelimit.plan-cache-ttl (30 s) to apply.
 */
@Component
@RequiredArgsConstructor
class PlanLookup {

	private record Cached(Plan plan, Instant expires) {
	}

	private final JdbcTemplate jdbc;

	private final RateLimitProperties properties;

	private final Clock clock;

	private final ConcurrentHashMap<UUID, Cached> cache = new ConcurrentHashMap<>();

	Plan planOf(UUID merchantId) {
		Instant now = clock.instant();
		Cached cached = cache.get(merchantId);
		if (cached != null && cached.expires().isAfter(now)) {
			return cached.plan();
		}
		Plan plan = jdbc.query("SELECT plan FROM merchants WHERE id = ?", (rs, n) -> Plan.valueOf(rs.getString(1)),
				merchantId).stream().findFirst().orElse(Plan.STARTER);
		cache.put(merchantId, new Cached(plan, now.plus(properties.planCacheTtl())));
		return plan;
	}

	/** For tests that change a plan and need it to apply at once. */
	void forget(UUID merchantId) {
		cache.remove(merchantId);
	}

}
