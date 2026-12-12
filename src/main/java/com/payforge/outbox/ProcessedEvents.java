package com.payforge.outbox;

import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import lombok.RequiredArgsConstructor;

/**
 * The consumer side of "at least once": remembers which events a consumer already handled.
 *
 * Call {@link #firstTime} at the start of the consumer's own transaction. The marker row and the
 * consumer's effect then commit together (or roll back together), so a crash can never leave
 * "handled but no effect" or "effect but not marked".
 */
@Component
@RequiredArgsConstructor
public class ProcessedEvents {

	private final JdbcTemplate jdbc;

	/** @return true the first time this consumer sees this event, false for every repeat */
	@Transactional(propagation = Propagation.MANDATORY)
	public boolean firstTime(String consumer, UUID eventId) {
		return jdbc.update("""
				INSERT INTO processed_events (consumer, event_id) VALUES (?, ?)
				ON CONFLICT (consumer, event_id) DO NOTHING
				""", consumer, eventId) == 1;
	}

}
