package com.payforge.live;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import lombok.extern.slf4j.Slf4j;

/**
 * Holds the open server-sent-event connections, grouped by merchant, and pushes events to the right ones.
 *
 * In memory and per instance: each instance receives every event (its own Kafka consumer group, or the in-process
 * transport) and tells only the browsers connected to it. Nothing is stored: a browser that was offline simply reloads.
 */
@Component
@Slf4j
class LiveHub {

	/** A merchant with more tabs than this loses the oldest connection: one merchant cannot exhaust the server. */
	static final int MAX_PER_MERCHANT = 5;

	private static final long TIMEOUT_MILLIS = Duration.ofMinutes(10).toMillis();

	private final Map<UUID, List<SseEmitter>> connections = new ConcurrentHashMap<>();

	SseEmitter register(UUID merchantId) {
		SseEmitter emitter = new SseEmitter(TIMEOUT_MILLIS);
		List<SseEmitter> mine = connections.computeIfAbsent(merchantId, id -> new CopyOnWriteArrayList<>());
		mine.add(emitter);
		Runnable remove = () -> mine.remove(emitter);
		emitter.onCompletion(remove);
		emitter.onTimeout(remove);
		emitter.onError(ex -> remove.run());
		while (mine.size() > MAX_PER_MERCHANT) {
			SseEmitter oldest = mine.remove(0);
			oldest.complete();
		}
		// Sent at once so the browser knows the stream is open (and the response headers are on the wire).
		send(mine, emitter, SseEmitter.event().name("ready").data("ok"));
		return emitter;
	}

	/** Pushes one event to every connection of this merchant, and only theirs. */
	void publish(UUID merchantId, String json) {
		List<SseEmitter> mine = connections.get(merchantId);
		if (mine == null) {
			return;
		}
		for (SseEmitter emitter : mine) {
			send(mine, emitter, SseEmitter.event().name("payment").data(json));
		}
	}

	/** An SSE comment line: invisible to the page, keeps proxies from closing a quiet connection and finds dead ones. */
	void heartbeat() {
		connections.forEach((merchantId, mine) -> {
			for (SseEmitter emitter : mine) {
				send(mine, emitter, SseEmitter.event().comment("keepalive"));
			}
			if (mine.isEmpty()) {
				connections.remove(merchantId, mine);
			}
		});
	}

	int connections(UUID merchantId) {
		List<SseEmitter> mine = connections.get(merchantId);
		return mine == null ? 0 : mine.size();
	}

	private void send(List<SseEmitter> mine, SseEmitter emitter, SseEmitter.SseEventBuilder event) {
		try {
			emitter.send(event);
		}
		catch (IOException | IllegalStateException ex) {
			// The browser went away (or the stream already ended): forget it. Not an error worth a log line.
			mine.remove(emitter);
		}
	}

}
