package com.payforge.live;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import com.payforge.acquirer.TestCard;
import com.payforge.outbox.OutboxRelay;
import com.payforge.support.IntegrationTest;
import com.payforge.support.TestApi;
import com.payforge.support.TestApi.Session;

/** The same stream through the real Kafka transport (the default): event -> topic -> this instance's own consumer group -> browser. */
@IntegrationTest
class LiveKafkaTests {

	@Autowired
	MockMvc mockMvc;

	@Autowired
	TestApi api;

	@Autowired
	OutboxRelay relay;

	@Test
	void aPaymentEventTravelsThroughKafkaToTheOpenStream() throws Exception {
		Session s = api.signup();
		MvcResult stream = mockMvc.perform(get("/api/v1/live").header(HttpHeaders.AUTHORIZATION, s.bearer())
			.accept("text/event-stream")
			.with(r -> {
				r.setRemoteAddr("10.9.0.7");
				return r;
			})).andReturn();

		// The listener starts reading only NEW events (auto.offset.reset=latest) once Kafka has assigned it partitions,
		// which can take a moment after the application starts: keep producing until one arrives.
		UUID last = null;
		String body = "";
		long deadline = System.currentTimeMillis() + 30_000;
		while (System.currentTimeMillis() < deadline && !body.contains("event:payment")) {
			last = api.capturedPayment(s, TestCard.APPROVED.number(), 10_000);
			relay.publishAll();
			Thread.sleep(500);
			body = stream.getResponse().getContentAsString();
		}

		assertThat(body).contains("event:payment");
		assertThat(last).isNotNull();
	}

}
