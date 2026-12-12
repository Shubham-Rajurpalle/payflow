package com.payforge.fraud;

public enum RuleType {

	/** The payment amount is above {@code threshold} paise. */
	AMOUNT_OVER,
	/** The same card was used more than {@code threshold} times in {@code windowSeconds}, at this merchant. */
	CARD_VELOCITY,
	/** This merchant created more than {@code threshold} payments in {@code windowSeconds}. */
	MERCHANT_VELOCITY,
	/** The card number starts with {@code binPrefix} (the BIN identifies the issuing bank and card programme). */
	BIN_BLOCKLIST

}
