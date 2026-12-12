package com.payforge.acquirer;

/**
 * The card numbers the fake bank reacts to, the same idea as Stripe's test cards:
 * the number decides what happens, so every scenario (decline, timeout, refused
 * refund...) can be reproduced on demand from a test, from curl or from the dashboard.
 *
 * Any other valid card number behaves like {@link #APPROVED}.
 */
public enum TestCard {

	APPROVED("4111111111111111", "Everything succeeds"),
	DECLINED("4000000000000002", "Authorization declined: card_declined"),
	INSUFFICIENT_FUNDS("4000000000009995", "Authorization declined: insufficient_funds"),
	EXPIRED("4000000000000069", "Authorization declined: expired_card"),
	AUTHORIZE_TIMEOUT_APPROVED("4000000000000119", "Authorization times out; the bank DID approve it"),
	AUTHORIZE_TIMEOUT_LOST("4000000000000127", "Authorization times out; the bank never received it"),
	BANK_UNAVAILABLE("4000000000000044", "The bank cannot be reached when authorizing"),
	CAPTURE_TIMEOUT("4000000000000341", "Authorized; the capture times out (the bank DID capture)"),
	CAPTURE_DECLINED("4000000000000101", "Authorized; the bank refuses the capture"),
	VOID_TIMEOUT("4000000000000036", "Authorized; the void times out (the bank DID void)"),
	REFUND_DECLINED("4000000000005126", "Captured; the bank refuses every refund"),
	REFUND_TIMEOUT("4000000000000259", "Captured; a refund times out (the bank DID refund)");

	private final String number;

	private final String behaviour;

	TestCard(String number, String behaviour) {
		this.number = number;
		this.behaviour = behaviour;
	}

	public String number() {
		return number;
	}

	public String behaviour() {
		return behaviour;
	}

	static TestCard of(String cardNumber) {
		for (TestCard card : values()) {
			if (card.number.equals(cardNumber)) {
				return card;
			}
		}
		return APPROVED;
	}

}
