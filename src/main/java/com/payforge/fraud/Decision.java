package com.payforge.fraud;

/** What to do with a payment, from least to most severe. */
public enum Decision {

	/** Go ahead. */
	ALLOW,
	/** Suspicious: the cardholder must pass a 3-D Secure challenge first. */
	REVIEW,
	/** Refuse it. */
	BLOCK

}
