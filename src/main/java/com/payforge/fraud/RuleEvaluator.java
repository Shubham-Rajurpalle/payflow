package com.payforge.fraud;

import java.util.ArrayList;
import java.util.List;

/**
 * The decision logic with no database and no Redis in it, so every combination can be tested in microseconds.
 *
 * <pre>
 * rule fires?  ->  add its score  ->  total >= blockScore ? BLOCK : total >= reviewScore ? REVIEW : ALLOW
 * </pre>
 */
final class RuleEvaluator {

	/** What we know about the payment. {@code velocityCount} is the count INCLUDING this payment. */
	record Facts(long amountPaise, String cardNumber) {
	}

	private RuleEvaluator() {
	}

	/** @param velocityCount how many events the counter shows for this rule's subject (ignored by other types) */
	static boolean fires(FraudRule rule, Facts facts, long velocityCount) {
		return switch (rule.type()) {
			case AMOUNT_OVER -> facts.amountPaise() > rule.threshold();
			case BIN_BLOCKLIST -> facts.cardNumber().startsWith(rule.binPrefix());
			case CARD_VELOCITY, MERCHANT_VELOCITY -> velocityCount > rule.threshold();
		};
	}

	static Decision decide(int score, FraudProperties properties) {
		if (score >= properties.blockScore()) {
			return Decision.BLOCK;
		}
		return score >= properties.reviewScore() ? Decision.REVIEW : Decision.ALLOW;
	}

	static RiskAssessment assessment(List<FraudRule> fired, FraudProperties properties) {
		int score = 0;
		List<String> reasons = new ArrayList<>();
		for (FraudRule rule : fired) {
			score += rule.score();
			reasons.add(rule.description() + " (+" + rule.score() + ")");
		}
		return new RiskAssessment(score, decide(score, properties), List.copyOf(reasons));
	}

}
