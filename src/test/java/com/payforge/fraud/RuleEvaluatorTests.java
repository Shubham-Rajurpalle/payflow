package com.payforge.fraud;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import com.payforge.fraud.RuleEvaluator.Facts;

/**
 * The rule matrix (Phase 10 acceptance). The expected decision of every row is written out by hand, not
 * computed, so a wrong score or threshold in the code cannot hide behind the same mistake in the test.
 *
 * Rules used (scores as in the platform defaults): amount over 50,000 rupees = 60; card used more than 5 times
 * in a window = 60; BIN 411111 blocked = 100. Review from 50, block from 100.
 */
class RuleEvaluatorTests {

	private static final FraudProperties PROPS = new FraudProperties(true, 50, 100, "secret");

	private static final long BIG = 5_000_001L; // one paise over the 50,000 rupee line

	private static final long SMALL = 5_000_000L; // exactly on the line: NOT over it

	private static final String OK_CARD = "4242424242424242";

	private static final String BLOCKED_BIN_CARD = "4111111111111111";

	private static FraudRule amount() {
		return rule(RuleType.AMOUNT_OVER, 5_000_000L, null, null, 60);
	}

	private static FraudRule cardVelocity() {
		return rule(RuleType.CARD_VELOCITY, 5L, 600, null, 60);
	}

	private static FraudRule bin() {
		return rule(RuleType.BIN_BLOCKLIST, null, null, "411111", 100);
	}

	private static FraudRule rule(RuleType type, Long threshold, Integer window, String binPrefix, int score) {
		return new FraudRule(UUID.randomUUID(), null, type, threshold, window, binPrefix, score, true, type.name(),
				Instant.now());
	}

	/** Runs the three rules against one payment, the way FraudService does, and returns the assessment. */
	private static RiskAssessment assess(long amount, String card, long cardCountIncludingThis) {
		Facts facts = new Facts(amount, card);
		List<FraudRule> fired = new ArrayList<>();
		for (FraudRule rule : List.of(amount(), cardVelocity(), bin())) {
			if (RuleEvaluator.fires(rule, facts, cardCountIncludingThis)) {
				fired.add(rule);
			}
		}
		return RuleEvaluator.assessment(fired, PROPS);
	}

	static Stream<Arguments> matrix() {
		return Stream.of(
				//        amount, card,             count, score, decision
				Arguments.of(SMALL, OK_CARD, 5L, 0, Decision.ALLOW), // on every line, over none
				Arguments.of(BIG, OK_CARD, 5L, 60, Decision.REVIEW), // amount only
				Arguments.of(SMALL, OK_CARD, 6L, 60, Decision.REVIEW), // velocity only (6th use)
				Arguments.of(BIG, OK_CARD, 6L, 120, Decision.BLOCK), // two rules add up past 100
				Arguments.of(SMALL, BLOCKED_BIN_CARD, 5L, 100, Decision.BLOCK), // blocked BIN alone is enough
				Arguments.of(BIG, BLOCKED_BIN_CARD, 5L, 160, Decision.BLOCK),
				Arguments.of(SMALL, BLOCKED_BIN_CARD, 6L, 160, Decision.BLOCK),
				Arguments.of(BIG, BLOCKED_BIN_CARD, 6L, 220, Decision.BLOCK),
				Arguments.of(1L, OK_CARD, 1L, 0, Decision.ALLOW), // an ordinary payment
				Arguments.of(SMALL, "5555555555554444", 1L, 0, Decision.ALLOW)); // a different BIN is fine
	}

	@ParameterizedTest(name = "amount {0}, card {1}, count {2} -> score {3} {4}")
	@MethodSource("matrix")
	void everyCombinationGivesTheDecisionWrittenInTheTable(long amount, String card, long count, int score,
			Decision decision) {
		RiskAssessment result = assess(amount, card, count);

		assertThat(result.score()).isEqualTo(score);
		assertThat(result.decision()).isEqualTo(decision);
		assertThat(result.hasSignal()).isEqualTo(score > 0);
	}

	@Test
	void theLinesAreStrictAndTheThresholdsInclusive() {
		// "over" means strictly greater: exactly the threshold does not fire.
		assertThat(RuleEvaluator.fires(amount(), new Facts(5_000_000L, OK_CARD), 0)).isFalse();
		assertThat(RuleEvaluator.fires(amount(), new Facts(5_000_001L, OK_CARD), 0)).isTrue();
		assertThat(RuleEvaluator.fires(cardVelocity(), new Facts(1, OK_CARD), 5)).isFalse();
		assertThat(RuleEvaluator.fires(cardVelocity(), new Facts(1, OK_CARD), 6)).isTrue();
		// The score lines include the score itself.
		assertThat(RuleEvaluator.decide(49, PROPS)).isEqualTo(Decision.ALLOW);
		assertThat(RuleEvaluator.decide(50, PROPS)).isEqualTo(Decision.REVIEW);
		assertThat(RuleEvaluator.decide(99, PROPS)).isEqualTo(Decision.REVIEW);
		assertThat(RuleEvaluator.decide(100, PROPS)).isEqualTo(Decision.BLOCK);
	}

	@Test
	void theReasonsNameEachFiredRuleWithItsScoreAndNeverTheCardNumber() {
		RiskAssessment result = assess(BIG, BLOCKED_BIN_CARD, 6);

		assertThat(result.reasons()).hasSize(3).allSatisfy(reason -> {
			assertThat(reason).contains("(+");
			assertThat(reason).doesNotContain(BLOCKED_BIN_CARD).doesNotContain("411111111");
		});
	}

	@Test
	void aBinRuleMatchesOnThePrefixOnly() {
		FraudRule bin = bin();
		assertThat(RuleEvaluator.fires(bin, new Facts(1, "4111119999999999"), 0)).isTrue();
		assertThat(RuleEvaluator.fires(bin, new Facts(1, "4111109999999999"), 0)).isFalse();
		assertThat(RuleEvaluator.fires(bin, new Facts(1, "5411111111111111"), 0)).isFalse(); // contains it, does not start with it
	}

}
