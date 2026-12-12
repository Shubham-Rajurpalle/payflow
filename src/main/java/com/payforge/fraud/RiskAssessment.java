package com.payforge.fraud;

import java.util.List;

/**
 * The outcome of checking one payment.
 *
 * @param score the sum of the scores of every rule that fired
 * @param reasons one human-readable line per rule that fired (never contains card data)
 */
public record RiskAssessment(int score, Decision decision, List<String> reasons) {

	public static final RiskAssessment CLEAN = new RiskAssessment(0, Decision.ALLOW, List.of());

	/** True when at least one rule fired: worth remembering and showing. */
	public boolean hasSignal() {
		return score > 0 || decision != Decision.ALLOW;
	}

}
