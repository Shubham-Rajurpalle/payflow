package com.payforge.outbox;

/**
 * A consumer of payment events (activity feed, webhook dispatcher). Its logic is transport-independent: Kafka
 * listeners and the in-process transport both just call {@link #handle(String)}.
 *
 * Handlers MUST be idempotent (use {@link ProcessedEvents} in their own transaction): every transport may
 * deliver an event more than once.
 */
public interface EventHandler {

	void handle(String message);

}
