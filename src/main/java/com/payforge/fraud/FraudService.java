package com.payforge.fraud;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.payforge.fraud.FraudRuleStore.StoredAssessment;
import com.payforge.fraud.RuleEvaluator.Facts;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * The fraud module's public API: "how risky is this payment?".
 *
 * Called by the payment module BEFORE the payment is created. The card number is only used inside this call (to
 * test the BIN and to compute a fingerprint); it is never stored or logged here.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class FraudService {

	private final FraudRuleStore rules;

	private final VelocityCounter velocity;

	private final CardFingerprint fingerprints;

	private final FraudProperties properties;

	/**
	 * Applies every rule and counts this attempt for the velocity rules.
	 * Not transactional on purpose: it reads a few rows and talks to Redis; nothing here must be rolled back.
	 */
	public RiskAssessment assess(UUID merchantId, long amountPaise, String cardNumber) {
		if (!properties.enabled()) {
			return RiskAssessment.CLEAN;
		}
		Facts facts = new Facts(amountPaise, cardNumber);
		String cardId = null;
		List<FraudRule> fired = new ArrayList<>();
		for (FraudRule rule : rules.activeFor(merchantId)) {
			long count = 0;
			switch (rule.type()) {
				case CARD_VELOCITY -> {
					if (cardId == null) {
						cardId = fingerprints.of(cardNumber);
					}
					count = velocity.hit("fraud:v:" + rule.id() + ":" + merchantId + ":" + cardId,
							Duration.ofSeconds(rule.windowSeconds()));
				}
				case MERCHANT_VELOCITY -> count = velocity.hit("fraud:v:" + rule.id() + ":" + merchantId,
						Duration.ofSeconds(rule.windowSeconds()));
				default -> {
				}
			}
			if (RuleEvaluator.fires(rule, facts, count)) {
				fired.add(rule);
			}
		}
		RiskAssessment assessment = RuleEvaluator.assessment(fired, properties);
		if (assessment.decision() != Decision.ALLOW) {
			// Merchant id and numbers only: no card data in the log.
			log.info("Fraud check for merchant {}: score {} -> {}", merchantId, assessment.score(), assessment.decision());
		}
		return assessment;
	}

	/**
	 * Remembers why a payment got its decision. MANDATORY: it must run inside the transaction that creates the
	 * payment, so the explanation and the payment exist together or not at all. Clean results are not stored (one
	 * write saved on the typical payment); no row means "no risk signals".
	 */
	@Transactional(propagation = Propagation.MANDATORY)
	public void record(UUID paymentId, UUID merchantId, RiskAssessment assessment) {
		if (assessment.hasSignal()) {
			rules.saveAssessment(paymentId, merchantId, assessment);
		}
	}

	@Transactional(readOnly = true)
	public Optional<StoredAssessment> assessmentOf(UUID merchantId, UUID paymentId) {
		return rules.findAssessment(merchantId, paymentId);
	}

}
