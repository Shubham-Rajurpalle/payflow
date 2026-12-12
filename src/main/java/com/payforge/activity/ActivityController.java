package com.payforge.activity;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.payforge.auth.MerchantPrincipal;

import lombok.RequiredArgsConstructor;

/** The merchant's latest events, built from Kafka by {@link ActivityConsumer}. */
@RestController
@RequestMapping("/api/v1/activity")
@RequiredArgsConstructor
class ActivityController {

	record ActivityItem(UUID id, UUID paymentId, String type, String summary, Instant createdAt) {
	}

	private final JdbcTemplate jdbc;

	@GetMapping
	List<ActivityItem> latest(@AuthenticationPrincipal MerchantPrincipal principal,
			@RequestParam(defaultValue = "20") int limit) {
		int capped = Math.max(1, Math.min(limit, 100));
		return jdbc.query("""
				SELECT id, payment_id, event_type, summary, created_at FROM merchant_activity
				WHERE merchant_id = ? ORDER BY created_at DESC, id DESC LIMIT ?
				""", (rs, n) -> new ActivityItem(rs.getObject("id", UUID.class), rs.getObject("payment_id", UUID.class),
				rs.getString("event_type"), rs.getString("summary"), rs.getTimestamp("created_at").toInstant()),
				principal.merchantId(), capped);
	}

}
