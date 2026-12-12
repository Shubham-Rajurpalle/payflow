package com.payforge.acquirer;

import java.util.Arrays;
import java.util.List;

import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Lists the test card numbers, so the dashboard can offer them in a drop-down.
 * It exists only where the fake bank exists: with a real bank there are no test cards.
 */
@RestController
@Profile({ "dev", "test", "demo" })
class TestCardController {

	record TestCardResponse(String name, String number, String behaviour) {
	}

	@GetMapping("/api/v1/test-cards")
	List<TestCardResponse> testCards() {
		return Arrays.stream(TestCard.values())
			.map(card -> new TestCardResponse(card.name(), card.number(), card.behaviour()))
			.toList();
	}

}
