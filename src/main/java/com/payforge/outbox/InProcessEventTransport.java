package com.payforge.outbox;

import java.util.List;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Hands each event straight to every {@link EventHandler} in this JVM. Each handler runs in its OWN transaction
 * (REQUIRES_NEW): the relay is in the middle of a transaction of its own, and a handler failing must roll back
 * only that handler's work, not the relay's bookkeeping. A failure propagates, the relay records it and retries
 * later; handlers that already succeeded see the event again and skip it (processed_events).
 */
@Component
@ConditionalOnProperty(name = "payforge.outbox.transport", havingValue = "inprocess")
class InProcessEventTransport implements EventTransport {

	private final List<EventHandler> handlers;

	private final TransactionTemplate independent;

	InProcessEventTransport(List<EventHandler> handlers, PlatformTransactionManager transactionManager) {
		this.handlers = handlers;
		this.independent = new TransactionTemplate(transactionManager);
		this.independent.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
	}

	@Override
	public void send(String key, String eventId, String eventType, String message) {
		for (EventHandler handler : handlers) {
			independent.executeWithoutResult(status -> handler.handle(message));
		}
	}

}
