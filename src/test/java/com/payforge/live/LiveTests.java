package com.payforge.live;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.http.HttpHeaders;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import com.payforge.acquirer.TestCard;
import com.payforge.outbox.OutboxRelay;
import com.payforge.support.IntegrationTest;
import com.payforge.support.TestApi;
import com.payforge.support.TestApi.Session;

/**
 * The live stream, with the in-process transport so that everything happens inside relay.publishAll() and there is
 * nothing to wait for.
 */
@IntegrationTest
@TestPropertySource(properties = "payforge.outbox.transport=inprocess")
class LiveTests {

	@Autowired
	MockMvc mockMvc;

	@Autowired
	TestApi api;

	@Autowired
	OutboxRelay relay;

	@Autowired
	LiveHub hub;

	@Autowired
	LiveEventHandler handler;

	@Autowired
	ApplicationContext context;

	private MvcResult open(Session s) throws Exception {
		MvcResult result = mockMvc.perform(get("/api/v1/live").header(HttpHeaders.AUTHORIZATION, s.bearer())
			.accept("text/event-stream")
			.with(r -> {
				r.setRemoteAddr("10.0." + (int) (Math.random() * 250) + "." + (int) (Math.random() * 250));
				return r;
			})).andReturn();
		assertThat(result.getRequest().isAsyncStarted()).as("the connection stays open").isTrue();
		return result;
	}

	private static String content(MvcResult result) throws Exception {
		return result.getResponse().getContentAsString();
	}

	@Test
	void theStreamNeedsALogin() throws Exception {
		assertThat(mockMvc.perform(get("/api/v1/live").accept("text/event-stream")).andReturn().getResponse().getStatus())
			.isEqualTo(401);
	}

	@Test
	void anOpenStreamIsToldAboutItsOwnPaymentsAndNobodyElses() throws Exception {
		Session mine = api.signup();
		Session other = api.signup();
		MvcResult myStream = open(mine);
		MvcResult otherStream = open(other);
		assertThat(content(myStream)).contains("event:ready");

		UUID payment = api.capturedPayment(mine, TestCard.APPROVED.number(), 25_000);
		relay.publishAll();

		String mine1 = content(myStream);
		assertThat(mine1).contains("event:payment").contains(payment.toString()).contains("payment.captured")
			.contains("\"status\":\"CAPTURED\"");
		assertThat(content(otherStream)).as("another merchant's stream never sees it").doesNotContain(payment.toString())
			.doesNotContain("event:payment");
	}

	@Test
	void theMessageCarriesNothingButTypeIdAndStatus() throws Exception {
		Session s = api.signup();
		MvcResult stream = open(s);

		api.capturedPayment(s, TestCard.APPROVED.number(), 25_000);
		relay.publishAll();

		String body = content(stream);
		assertThat(body).doesNotContain("4111").doesNotContain("last4").doesNotContain("amountPaise").doesNotContain(s.email());
	}

	@Test
	void aBrokenEventNeverThrowsBecauseItWouldBlockThePipeline() {
		handler.handle("this is not json");
		handler.handle("{\"type\":\"x\"}");
		handler.handle("{\"type\":\"payment.captured\",\"merchantId\":\"not-a-uuid\",\"data\":{\"payment\":{\"id\":\"1\"}}}");
	}

	@Test
	void aMerchantKeepsAtMostFiveConnectionsAndTheOldestIsClosed() throws Exception {
		Session s = api.signup();
		for (int i = 0; i < LiveHub.MAX_PER_MERCHANT + 3; i++) {
			open(s);
		}

		assertThat(hub.connections(s.merchantId())).isEqualTo(LiveHub.MAX_PER_MERCHANT);
	}

	@Test
	void aHeartbeatIsACommentTheStreamIgnores() throws Exception {
		Session s = api.signup();
		MvcResult stream = open(s);

		hub.heartbeat();

		assertThat(content(stream)).contains(":keepalive");
	}

	@Test
	void thereIsNoLiveKafkaListenerWithTheInProcessTransport() {
		assertThat(context.containsBean("liveKafkaListener")).isFalse();
	}

}
