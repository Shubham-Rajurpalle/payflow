package com.payforge.outbox;

/**
 * How a published outbox event reaches its consumers. Two implementations:
 * <ul>
 * <li>{@code kafka} (default): a Kafka topic, consumers in their own consumer groups.</li>
 * <li>{@code inprocess}: the relay calls the consumers directly, inside the same JVM. For small deployments
 * (a free-tier demo) that cannot run a Kafka broker. Same outbox table, same retries, same idempotent
 * consumers; only the pipe differs.</li>
 * </ul>
 * Chosen with {@code payforge.outbox.transport}.
 */
public interface EventTransport {

	/**
	 * Delivers one event and returns only when it was accepted (Kafka: acknowledged by the broker; in-process:
	 * every consumer handled it). Throwing means "not delivered": the relay retries later.
	 *
	 * @param key the payment id; same key = same partition = same order
	 */
	void send(String key, String eventId, String eventType, String message) throws Exception;

}
