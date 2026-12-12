package com.payforge.acquirer;

/**
 * The card as the customer typed it. This object exists only in memory, for the
 * length of one request, on its way to the bank. It is never saved and never logged:
 * storing card numbers would put the whole system under the card industry's PCI DSS
 * rules. A real gateway goes further and has the browser send the card straight to a
 * separate "vault" service, so the merchant-facing API only ever sees a token.
 */
public record CardDetails(String number, int expMonth, int expYear, String cvv) {

	/** The card network, worked out from the first digits. Good enough for a receipt line. */
	public String brand() {
		if (number.startsWith("4")) {
			return "visa";
		}
		if (number.matches("^(5[1-5]|2[2-7]).*")) {
			return "mastercard";
		}
		if (number.matches("^3[47].*")) {
			return "amex";
		}
		if (number.matches("^(60|65|81|82|508).*")) {
			return "rupay";
		}
		return "unknown";
	}

	public String last4() {
		return number.substring(number.length() - 4);
	}

	// A record's generated toString() would print the full number and the CVV.
	@Override
	public String toString() {
		return "CardDetails[" + brand() + " ****" + last4() + "]";
	}

}
