package com.payforge.payment;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.assertj.MvcTestResult;

import com.payforge.acquirer.TestCard;
import com.payforge.support.IntegrationTest;
import com.payforge.support.TestApi;
import com.payforge.support.TestApi.Session;

import tools.jackson.databind.JsonNode;

/** GET /api/v1/payments: cursor pagination, the status filter, and its limits. */
@IntegrationTest
class PaymentListTests {

	static final String OK_CARD = TestCard.APPROVED.number();

	@Autowired
	TestApi api;

	@Test
	void pagesWalkThroughEveryPaymentNewestFirstWithoutGapsOrRepeats() {
		Session session = api.signup();
		List<String> created = new ArrayList<>();
		for (int i = 1; i <= 5; i++) {
			created.add(api.authorizedPayment(session, OK_CARD, 1_000L * i).toString());
		}

		List<String> seen = new ArrayList<>();
		String cursor = null;
		int pages = 0;
		do {
			JsonNode page = api.body(api.get("/api/v1/payments?limit=2" + (cursor == null ? "" : "&cursor=" + cursor),
					session.bearer()));
			page.get("items").forEach(item -> seen.add(item.get("id").asString()));
			cursor = page.get("nextCursor").isNull() ? null : page.get("nextCursor").asString();
			assertThat(page.get("hasMore").asBoolean()).isEqualTo(cursor != null);
			pages++;
		}
		while (cursor != null);

		// 5 payments in pages of 2 -> 2 + 2 + 1.
		assertThat(pages).isEqualTo(3);
		// Newest first = exactly the reverse of the order they were created in.
		assertThat(seen).containsExactlyElementsOf(created.reversed());
	}

	@Test
	void aPaymentCreatedBetweenTwoPageRequestsDoesNotShiftThePages() {
		Session session = api.signup();
		for (int i = 0; i < 4; i++) {
			api.authorizedPayment(session, OK_CARD, 1_000L);
		}
		JsonNode first = api.body(api.get("/api/v1/payments?limit=2", session.bearer()));
		List<String> firstIds = ids(first);

		// A new payment arrives. With OFFSET paging, page 2 would now repeat a row of page 1.
		api.authorizedPayment(session, OK_CARD, 1_000L);
		JsonNode second = api
			.body(api.get("/api/v1/payments?limit=2&cursor=" + first.get("nextCursor").asString(), session.bearer()));

		assertThat(ids(second)).hasSize(2).doesNotContainAnyElementsOf(firstIds);
	}

	@Test
	void theListShowsOnlyTheCallersPayments() {
		Session owner = api.signup();
		Session other = api.signup();
		UUID mine = api.authorizedPayment(owner, OK_CARD, 1_000L);
		api.authorizedPayment(other, OK_CARD, 1_000L);

		JsonNode page = api.body(api.get("/api/v1/payments", owner.bearer()));

		assertThat(ids(page)).containsExactly(mine.toString());
		assertThat(page.get("hasMore").asBoolean()).isFalse();
		assertThat(page.get("nextCursor").isNull()).isTrue();
	}

	@Test
	void theStatusFilterReturnsOnlyThatStatus() {
		Session session = api.signup();
		api.authorizedPayment(session, OK_CARD, 1_000L);
		UUID captured = api.capturedPayment(session, OK_CARD, 2_000L);
		api.createPayment(session, TestCard.DECLINED.number(), 3_000L);

		assertThat(ids(api.body(api.get("/api/v1/payments?status=CAPTURED", session.bearer()))))
			.containsExactly(captured.toString());
		assertThat(ids(api.body(api.get("/api/v1/payments?status=FAILED", session.bearer())))).hasSize(1);
		assertThat(ids(api.body(api.get("/api/v1/payments?status=SETTLED", session.bearer())))).isEmpty();
		assertThat(ids(api.body(api.get("/api/v1/payments", session.bearer())))).hasSize(3);
	}

	@Test
	void anEmptyAccountGetsAnEmptyPageNotAnError() {
		Session session = api.signup();

		MvcTestResult result = api.get("/api/v1/payments", session.bearer());

		assertThat(result).hasStatusOk();
		assertThat(result).bodyJson().extractingPath("$.items").asArray().isEmpty();
		assertThat(result).bodyJson().extractingPath("$.hasMore").isEqualTo(false);
	}

	@Test
	void badQueryParametersAre400() {
		Session session = api.signup();

		MvcTestResult badCursor = api.get("/api/v1/payments?cursor=not-a-cursor", session.bearer());
		assertThat(badCursor).hasStatus(400);
		assertThat(badCursor).bodyJson().extractingPath("$.code").isEqualTo("invalid_cursor");

		assertThat(api.get("/api/v1/payments?limit=0", session.bearer())).hasStatus(400);
		assertThat(api.get("/api/v1/payments?limit=101", session.bearer())).hasStatus(400);
		assertThat(api.get("/api/v1/payments?limit=abc", session.bearer())).hasStatus(400);
		assertThat(api.get("/api/v1/payments?status=NOT_A_STATUS", session.bearer())).hasStatus(400);
		assertThat(api.get("/api/v1/payments?limit=100", session.bearer())).hasStatusOk();
	}

	@Test
	void theResponseIsOurOwnStableShapeNotSpringsPage() {
		Session session = api.signup();
		api.authorizedPayment(session, OK_CARD, 1_000L);

		MvcTestResult result = api.get("/api/v1/payments", session.bearer());

		assertThat(result).bodyJson().hasPath("$.items").hasPath("$.nextCursor").hasPath("$.hasMore");
		assertThat(result).bodyJson().doesNotHavePath("$.content");
		assertThat(result).bodyJson().doesNotHavePath("$.pageable");
		assertThat(result).bodyJson().doesNotHavePath("$.totalElements");
	}

	private static List<String> ids(JsonNode page) {
		List<String> ids = new ArrayList<>();
		page.get("items").forEach(item -> ids.add(item.get("id").asString()));
		return ids;
	}

}
