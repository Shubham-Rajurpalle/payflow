package com.payforge.webhook;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;

import com.payforge.acquirer.TestCard;
import com.payforge.outbox.EventTransport;
import com.payforge.outbox.OutboxRelay;
import com.payforge.support.IntegrationTest;
import com.payforge.support.TestApi;
import com.payforge.support.TestApi.Session;

import tools.jackson.databind.JsonNode;

/**
 * The same pipeline with no Kafka at all (payforge.outbox.transport=inprocess), as the free-tier demo runs it.
 * Everything happens inside relay.publishAll(), so there is nothing to wait for.
 */
@IntegrationTest
@TestPropertySource(properties = "payforge.outbox.transport=inprocess")
class InProcessTransportTests {

	@Autowired
	TestApi api;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	OutboxRelay relay;

	@Autowired
	WebhookDispatcher dispatcher;

	@Autowired
	ApplicationContext context;

	@Test
	void thereIsNoKafkaListenerAndTheTransportIsTheInProcessOne() {
		assertThat(context.getBean(EventTransport.class).getClass().getSimpleName()).isEqualTo("InProcessEventTransport");
		assertThat(context.getBeanNamesForType(ActivityKafkaListenerMarker.class)).isEmpty();
		assertThat(context.containsBean("activityKafkaListener")).isFalse();
		assertThat(context.containsBean("webhookKafkaListener")).isFalse();
	}

	@Test
	void eventsReachTheActivityFeedAndTheWebhookDeliveriesWithoutKafka() throws IOException {
		WebhookFlowTests.Receiver receiver = new WebhookFlowTests.Receiver().start();
		try {
			Session s = api.signup();
			JsonNode endpoint = api.body(api.post("/api/v1/webhook-endpoints", s.bearer(), java.util.Map.of("url", receiver.url())));
			UUID endpointId = UUID.fromString(endpoint.get("id").asString());
			UUID paymentId = api.capturedPayment(s, TestCard.APPROVED.number(), 25_000);

			relay.publishAll();

			// No waiting: the consumers ran inside the relay.
			assertThat(jdbc.queryForObject("SELECT count(*) FROM merchant_activity WHERE merchant_id = ?", Integer.class,
					s.merchantId())).isEqualTo(2);
			assertThat(jdbc.queryForObject("SELECT count(*) FROM webhook_deliveries WHERE endpoint_id = ?", Integer.class,
					endpointId)).isEqualTo(2);
			dispatcher.dispatchDue();
			assertThat(receiver.hits).hasSize(2);
			assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox_events WHERE aggregate_id = ? AND status = 'PUBLISHED'",
					Integer.class, paymentId)).isEqualTo(2);

			// A crash before "mark published": the events are delivered again, and nothing is duplicated.
			jdbc.update("UPDATE outbox_events SET status = 'PENDING', published_at = NULL WHERE aggregate_id = ?", paymentId);
			relay.publishAll();
			assertThat(jdbc.queryForObject("SELECT count(*) FROM merchant_activity WHERE merchant_id = ?", Integer.class,
					s.merchantId())).isEqualTo(2);
			assertThat(jdbc.queryForObject("SELECT count(*) FROM webhook_deliveries WHERE endpoint_id = ?", Integer.class,
					endpointId)).isEqualTo(2);
		}
		finally {
			receiver.stop();
		}
	}

	/** Only used to look up beans by type; no such bean may exist. */
	interface ActivityKafkaListenerMarker {

	}

}
